package com.hermes.android.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Wire adapter for Hermes Agent v1.0.0+ canonical session authority (`/api/ws`).
 *
 * Activates only when `gateway.ready` advertises `session_authority: true` (`tui_gateway/ws.py`).
 * Legacy gateways (built-in Linux stdio, Hermes <= v0.23.5, or `dashboard.sessions: legacy`)
 * leave [isCanonical] false so every RPC passes through untouched.
 */
internal class CanonicalGatewayProtocol(
    private val uuidProvider: () -> String = { UUID.randomUUID().toString() },
) {
    private data class OwnerKey(val profile: String, val sessionId: String)
    private data class PromptKey(val profile: String, val promptId: String)
    private data class ModelConfirmKey(val owner: OwnerKey, val model: String, val provider: String)

    internal data class CanonicalPrompt(
        val promptId: String,
        val sessionId: String,
        val profile: String,
        val executionGeneration: Long,
        val kind: String,
    )

    @Volatile
    var isCanonical: Boolean = false
        private set

    private val revisions = ConcurrentHashMap<OwnerKey, Long>()
    private val generations = ConcurrentHashMap<OwnerKey, Long>()
    private val subscriptions = ConcurrentHashMap<OwnerKey, String>()
    private val prompts = ConcurrentHashMap<PromptKey, CanonicalPrompt>()
    private val modelConfirmations = ConcurrentHashMap<ModelConfirmKey, String>()

    fun reset() {
        isCanonical = false
        revisions.clear()
        generations.clear()
        subscriptions.clear()
        prompts.clear()
        modelConfirmations.clear()
    }

    /** Called on every `gateway.ready` frame. */
    fun onGatewayReady(payload: JsonObject) {
        isCanonical = (payload["session_authority"] as? JsonPrimitive)?.booleanOrNull == true
    }

    fun findPrompt(promptId: String, profile: String? = null): CanonicalPrompt? {
        if (promptId.isBlank()) return null
        if (profile != null) {
            prompts[PromptKey(canonicalProfile(profile), promptId)]?.let { return it }
        }
        return prompts.values.firstOrNull { it.promptId == promptId }
    }

    fun removePrompt(promptId: String, profile: String? = null) {
        if (profile != null) {
            prompts.remove(PromptKey(canonicalProfile(profile), promptId))
        } else {
            prompts.entries.removeIf { it.value.promptId == promptId }
        }
    }

    /** Tracks monotonic revision, execution_generation, model confirm tokens, and open prompts. */
    fun observeEvent(
        eventType: String,
        sid: String?,
        outerParams: JsonObject,
        payload: JsonObject,
    ) {
        if (!isCanonical || sid == null) return
        val profile = canonicalProfile(outerParams["profile"].asText())
        val owner = OwnerKey(profile, sid)

        val generation = outerParams.asLongOrNull("execution_generation")
            ?: payload.asLongOrNull("execution_generation")
        if (generation != null) {
            val current = generations[owner] ?: -1L
            if (generation < current) return
            generations[owner] = generation
        }

        val revision = payload.asLongOrNull("revision")
        if (revision != null) {
            if (eventType == "session.info") {
                revisions[owner] = revision
            } else if (eventType == "session.updated") {
                val targetSid = payload["session_id"].sessionIdOrNull() ?: sid
                if (targetSid == sid && revision > (revisions[owner] ?: -1L)) {
                    revisions[owner] = revision
                }
            }
        }

        if (eventType == "session.updated" &&
            payload["operation"].asText() == "model" &&
            payload["status"].asText() == "confirmation_required"
        ) {
            val token = payload["confirm"].asText()?.takeIf { it.isNotBlank() }
            val inner = payload["payload"] as? JsonObject
            val model = inner?.get("model").asText()?.takeIf { it.isNotBlank() }
            val provider = inner?.get("provider").asText().orEmpty()
            if (token != null && model != null) {
                modelConfirmations[ModelConfirmKey(owner, model, provider)] = token
            }
        }

        val promptId = payload["prompt_id"].asText()
        if (!promptId.isNullOrBlank()) {
            when (eventType) {
                "approval.request", "clarify.request" -> {
                    val promptGen = generation ?: generations[owner] ?: 0L
                    prompts[PromptKey(profile, promptId)] = CanonicalPrompt(
                        promptId = promptId,
                        sessionId = sid,
                        profile = profile,
                        executionGeneration = promptGen,
                        kind = eventType.substringBefore('.'),
                    )
                }
                "approval.settled", "clarify.settled" -> {
                    prompts.remove(PromptKey(profile, promptId))
                }
            }
        }
    }

    /** Executes [method] against a canonical v1.0.0 gateway using [rawSend]. */
    suspend fun execute(
        method: String,
        params: Map<String, JsonElement>,
        currentSessionId: String?,
        rawSend: suspend (wireMethod: String, wireParams: Map<String, JsonElement>, track: Boolean) -> JsonElement,
    ): JsonElement {
        val profile = params["profile"].asText()
        return when (method) {
            GatewayMethods.SESSION_LIST -> executeSessionList(params, profile, rawSend)
            GatewayMethods.SESSION_CREATE -> executeCreate(params, rawSend)
            GatewayMethods.SESSION_ACTIVATE -> executeActivate(params, profile, rawSend)
            GatewayMethods.SESSION_RESUME -> executeResume(params, rawSend)
            GatewayMethods.PROMPT_SUBMIT -> executePromptSubmit(params, profile, rawSend)
            GatewayMethods.SESSION_INTERRUPT,
            GatewayMethods.SESSION_STEER,
            -> executeExecutionControl(method, params, profile, rawSend)
            GatewayMethods.SESSION_CLOSE -> executeClose(params, profile, rawSend)
            GatewayMethods.SESSION_DELETE -> executeDelete(params, profile, rawSend)
            GatewayMethods.SESSION_ARCHIVE -> executeArchive(params, profile, rawSend)
            GatewayMethods.SESSION_TITLE -> executeRename(params, profile, rawSend)
            GatewayMethods.SESSION_BRANCH -> executeBranch(params, profile, rawSend)
            GatewayMethods.SESSION_COMPRESS -> executeCompress(params, profile, rawSend)
            GatewayMethods.SESSION_WORKSPACE_MOVE -> executeWorkspaceMove(params, profile, rawSend)
            GatewayMethods.SESSION_USAGE -> executeUsage(params, profile, rawSend)
            GatewayMethods.SESSION_UNDO -> executeUndo(params, profile, rawSend)
            GatewayMethods.APPROVAL_RESPOND -> executeApprovalRespond(params, profile, rawSend)
            GatewayMethods.CONFIG_GET -> executeConfigGet(params, rawSend)
            GatewayMethods.CONFIG_SET -> executeConfigSet(params, profile, currentSessionId, rawSend)
            GatewayMethods.SLASH_EXEC -> executeSlashExec(params, profile, rawSend)
            GatewayMethods.AGENTS_LIST -> JsonObject(mapOf("processes" to JsonArray(emptyList())))
            GatewayMethods.SHELL_EXEC,
            GatewayMethods.RELOAD_ENV,
            GatewayMethods.SKILLS_RELOAD,
            GatewayMethods.PROCESS_STOP,
            -> executeSessionBound(method, params, currentSessionId, rawSend)
            GatewayMethods.GROUPS_RETRY -> executeGroupsRetry(params, rawSend)
            else -> rawSend(method, params, true).let { observeResult(method, params, it) }
        }
    }

    /** Builds canonical `clarify.respond` params for an answer to a canonical `clarify.request`. */
    fun buildClarifyRespondParams(prompt: CanonicalPrompt, result: JsonObject): Map<String, JsonElement> {
        val answer = result["answer"] ?: result["answers"]?.toString()?.let(::JsonPrimitive) ?: JsonPrimitive("")
        return buildMap {
            put("session_id", JsonPrimitive(prompt.sessionId))
            put("execution_generation", JsonPrimitive(prompt.executionGeneration))
            put("prompt_id", JsonPrimitive(prompt.promptId))
            put("answer", answer)
            if (prompt.profile != DEFAULT_PROFILE) {
                put("profile", JsonPrimitive(prompt.profile))
            }
        }
    }

    // ── session.list (parallel live + stored page 1, picker only on stored) ─

    private suspend fun executeSessionList(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        if ("title" in params || "scope" in params) {
            val cleaned = buildMap {
                params.forEach { (k, v) ->
                    if (k == "limit") {
                        val clamped = (v.asLongOrNull()?.toInt() ?: MAX_LIST_PAGE).coerceIn(1, MAX_LIST_PAGE)
                        put(k, JsonPrimitive(clamped))
                    } else if (k in CANONICAL_LIST_KEYS) {
                        put(k, v)
                    }
                }
            }
            return rawSend(GatewayMethods.SESSION_LIST, cleaned, false)
        }

        val maxTotal = (params["limit"].asLongOrNull()?.toInt() ?: MAX_LIST_PAGE).coerceAtLeast(1)
        val includeHidden = (params["include_hidden"] as? JsonPrimitive)?.booleanOrNull == true
        val shared = buildMap<String, JsonElement> {
            if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
            if (includeHidden) put("include_hidden", JsonPrimitive(true))
        }

        var liveError: Exception? = null
        var storedError: Exception? = null

        val (liveRows, firstStoredRes) = coroutineScope {
            // `live` skips `picker=true` to avoid redundant SQLite picker queries; stored provides picker fields.
            val liveDeferred = async {
                try {
                    val res = rawSend(
                        GatewayMethods.SESSION_LIST,
                        shared + mapOf(
                            "scope" to JsonPrimitive("live"),
                            "limit" to JsonPrimitive(minOf(maxTotal, MAX_LIST_PAGE)),
                        ),
                        false,
                    )
                    extractSessions(res)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "[Canonical] session.list(scope=live) failed")
                    liveError = e
                    emptyList()
                }
            }
            val storedDeferred = async {
                try {
                    rawSend(
                        GatewayMethods.SESSION_LIST,
                        shared + mapOf(
                            "scope" to JsonPrimitive("stored"),
                            "picker" to JsonPrimitive(true),
                            "limit" to JsonPrimitive(minOf(maxTotal, MAX_LIST_PAGE)),
                        ),
                        false,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "[Canonical] session.list(scope=stored) failed")
                    storedError = e
                    null
                }
            }
            liveDeferred.await() to storedDeferred.await()
        }

        val storedRows = mutableListOf<JsonObject>()
        if (firstStoredRes != null) {
            val firstPage = extractSessions(firstStoredRes)
            storedRows += firstPage
            var cursor = (firstStoredRes as? JsonObject)?.get("next_cursor").asText()?.takeIf { it.isNotBlank() }
            var pages = 1
            try {
                while (firstPage.isNotEmpty() && storedRows.size < maxTotal && pages < MAX_LIST_PAGES) {
                    val activeCursor = cursor ?: break
                    val pageParams = buildMap<String, JsonElement> {
                        putAll(shared)
                        put("scope", JsonPrimitive("stored"))
                        put("picker", JsonPrimitive(true))
                        put("limit", JsonPrimitive(minOf(maxTotal - storedRows.size, MAX_LIST_PAGE)))
                        put("cursor", JsonPrimitive(activeCursor))
                    }
                    val res = rawSend(GatewayMethods.SESSION_LIST, pageParams, false)
                    val page = extractSessions(res)
                    storedRows += page
                    pages++
                    cursor = if (page.isEmpty()) {
                        null
                    } else {
                        (res as? JsonObject)?.get("next_cursor").asText()?.takeIf { it.isNotBlank() }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "[Canonical] session.list(scope=stored) failed on page ${pages + 1}")
                if (storedRows.isEmpty()) storedError = e
            }
        }

        val storedErr = storedError
        if (liveError != null && storedErr != null && storedRows.isEmpty()) {
            throw storedErr
        }

        val storedById = HashMap<String, JsonObject>(storedRows.size)
        for (row in storedRows) {
            val id = row.rowId() ?: continue
            storedById.putIfAbsent(id, row)
        }

        val seen = HashSet<String>(liveRows.size + storedRows.size)
        val merged = mutableListOf<JsonObject>()
        for (row in liveRows) {
            val id = row.rowId() ?: continue
            if (seen.add(id)) {
                val base = storedById[id]
                merged += if (base != null) JsonObject(base + row) else row
            }
        }
        for (row in storedRows) {
            val id = row.rowId() ?: continue
            if (seen.add(id)) merged += row
        }
        merged.sortByDescending { (it["started_at"] as? JsonPrimitive)?.doubleOrNull ?: 0.0 }
        val capped = if (merged.size > maxTotal) merged.subList(0, maxTotal) else merged
        return JsonObject(mapOf("sessions" to JsonArray(capped)))
    }

    // ── session.create / activate / resume ─────────────────────────────────

    private suspend fun executeCreate(
        params: Map<String, JsonElement>,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
        track: Boolean = true,
    ): JsonElement {
        val wire = buildMap<String, JsonElement> {
            for ((k, v) in params) {
                if (k in CANONICAL_CREATE_KEYS && k != "source") put(k, v)
            }
            val rawSource = params["source"].asText()
            val mappedSource = if (rawSource != null && rawSource in CANONICAL_CREATE_SOURCES) rawSource else "gui"
            put("source", JsonPrimitive(mappedSource))

            if ("reasoning" !in this) {
                params["reasoning_effort"].asText()?.takeIf { it.isNotBlank() }
                    ?.let { put("reasoning", JsonPrimitive(it)) }
            }
            if ("service_tier" !in this) {
                (params["fast"] as? JsonPrimitive)?.booleanOrNull?.let { fast ->
                    put("service_tier", JsonPrimitive(if (fast) "priority" else "normal"))
                }
            }
            if ((params["room_plumbing"] as? JsonPrimitive)?.booleanOrNull == true && "follow_profile_config" !in this) {
                put("follow_profile_config", JsonPrimitive(true))
            }
            if ("request_id" !in this) {
                val idemp = params["idempotency_key"].asText()?.takeIf { it.isNotBlank() }
                put("request_id", JsonPrimitive(idemp ?: uuidProvider()))
            }
        }
        return observeResult(GatewayMethods.SESSION_CREATE, wire, rawSend(GatewayMethods.SESSION_CREATE, wire, track))
    }

    private suspend fun executeActivate(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull()
            ?: return rawSend(GatewayMethods.SESSION_RESUME, params, true)
        val wire = buildMap<String, JsonElement> {
            put("session_id", JsonPrimitive(sid))
            put("source", params["source"] ?: JsonPrimitive(SessionSource.CHAT))
            (params["omit_messages"] as? JsonPrimitive)?.booleanOrNull?.let { put("omit_messages", JsonPrimitive(it)) }
            if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
        }
        return observeResult(GatewayMethods.SESSION_RESUME, wire, rawSend(GatewayMethods.SESSION_RESUME, wire, true))
    }

    private suspend fun executeResume(
        params: Map<String, JsonElement>,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val wire = buildMap<String, JsonElement> {
            for ((k, v) in params) {
                if (k in CANONICAL_RESUME_KEYS) put(k, v)
            }
            if ("lazy" in params && "omit_messages" !in this) {
                put("omit_messages", JsonPrimitive(false))
            }
        }
        return observeResult(GatewayMethods.SESSION_RESUME, wire, rawSend(GatewayMethods.SESSION_RESUME, wire, true))
    }

    // ── prompt.submit / interrupt / steer / detach ─────────────────────────

    private suspend fun executePromptSubmit(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull()
        val truncateRow = params["truncate_before_row_id"].asLongOrNull()
        if (sid != null && truncateRow != null && truncateRow > 0L) {
            mutate(
                sessionId = sid,
                profile = profile,
                operation = "rewind",
                payload = mapOf("target_message_id" to JsonPrimitive(truncateRow)),
                withGeneration = true,
                rawSend = rawSend,
            )
        }
        val wire = buildMap<String, JsonElement> {
            for ((k, v) in params) {
                if (k in CANONICAL_SUBMIT_KEYS) put(k, v)
            }
            val hasId = params["submission_id"].asText()?.isNotBlank() == true ||
                params["input_id"].asText()?.isNotBlank() == true
            if (!hasId) put("submission_id", JsonPrimitive(uuidProvider()))
        }
        val res = rawSend(GatewayMethods.PROMPT_SUBMIT, wire, true)
        val obj = res as? JsonObject ?: return res
        if ("session_id" in obj) return obj
        val refSid = (obj["ref"] as? JsonObject)?.get("session_id").sessionIdOrNull() ?: sid
        return if (refSid != null) JsonObject(obj + ("session_id" to JsonPrimitive(refSid))) else obj
    }

    private suspend fun executeExecutionControl(
        method: String,
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull() ?: return rawSend(method, params, false)
        val owner = OwnerKey(canonicalProfile(profile), sid)
        var generation = params["execution_generation"].asLongOrNull() ?: generations[owner]
        if (generation == null) {
            primeFences(sid, profile, rawSend)
            generation = generations[owner] ?: 0L
        }
        val allowed = if (method == GatewayMethods.SESSION_INTERRUPT) CANONICAL_INTERRUPT_KEYS else CANONICAL_STEER_KEYS
        fun buildWire(gen: Long): Map<String, JsonElement> = buildMap {
            for ((k, v) in params) {
                if (k in allowed) put(k, v)
            }
            put("session_id", JsonPrimitive(sid))
            put("execution_generation", JsonPrimitive(gen))
        }
        val firstWire = buildWire(generation)
        return try {
            observeResult(method, firstWire, rawSend(method, firstWire, false))
        } catch (e: GatewayException) {
            if (!isFenceConflict(e)) throw e
            if (!adoptErrorFences(sid, profile, e)) primeFences(sid, profile, rawSend)
            val freshGen = generations[owner] ?: throw e
            if (freshGen == generation) throw e
            val retryWire = buildWire(freshGen)
            observeResult(method, retryWire, rawSend(method, retryWire, false))
        }
    }

    private suspend fun executeClose(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull()
            ?: return JsonObject(mapOf("detached" to JsonPrimitive(false)))
        val owner = OwnerKey(canonicalProfile(profile), sid)
        val subId = subscriptions[owner]
            ?: return JsonObject(mapOf("detached" to JsonPrimitive(false)))
        val wire = buildMap<String, JsonElement> {
            put("session_id", JsonPrimitive(sid))
            put("subscription_id", JsonPrimitive(subId))
            put("end_reason", JsonPrimitive("closed"))
            if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
        }
        val res = rawSend(GatewayMethods.SESSION_DETACH, wire, false)
        subscriptions.remove(owner)
        return res
    }

    // ── session.mutate translations & usage / undo / approval ──────────────

    private suspend fun executeDelete(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull() ?: return rawSend(GatewayMethods.SESSION_DELETE, params, false)
        // Skip priming cold sessions: rev=0/gen=0 returns fresh fences in error.data for one-shot retry.
        val res = mutate(sid, profile, "delete", emptyMap(), withGeneration = true, primeIfMissing = false, rawSend = rawSend)
        val owner = OwnerKey(canonicalProfile(profile), sid)
        revisions.remove(owner)
        generations.remove(owner)
        subscriptions.remove(owner)
        return res
    }

    private suspend fun executeArchive(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull() ?: return rawSend(GatewayMethods.SESSION_ARCHIVE, params, false)
        val archived = (params["archived"] as? JsonPrimitive)?.booleanOrNull ?: true
        return mutate(sid, profile, "archive", mapOf("archived" to JsonPrimitive(archived)), withGeneration = false, rawSend = rawSend)
    }

    private suspend fun executeRename(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull() ?: return rawSend(GatewayMethods.SESSION_TITLE, params, false)
        val title = params["title"].asText().orEmpty()
        return mutate(sid, profile, "rename", mapOf("title" to JsonPrimitive(title)), withGeneration = false, rawSend = rawSend)
    }

    private suspend fun executeBranch(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull() ?: return rawSend(GatewayMethods.SESSION_BRANCH, params, true)
        val payload = buildMap<String, JsonElement> {
            params["title"].asText()?.takeIf { it.isNotBlank() }?.let { put("title", JsonPrimitive(it)) }
            params["through_message_id"].asLongOrNull()?.takeIf { it > 0L }?.let { put("through_message_id", JsonPrimitive(it)) }
        }
        val res = mutate(sid, profile, "branch", payload, withGeneration = true, rawSend = rawSend)
        val obj = res as? JsonObject ?: return res
        val childId = obj["branched_session_id"].sessionIdOrNull() ?: return obj
        return JsonObject(
            obj + mapOf(
                "session_id" to JsonPrimitive(childId),
                "stored_session_id" to JsonPrimitive(childId),
                "parent_session_id" to JsonPrimitive(sid),
                "message_count" to (obj["copied_messages"] ?: JsonPrimitive(0)),
            ),
        )
    }

    private suspend fun executeCompress(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull() ?: return rawSend(GatewayMethods.SESSION_COMPRESS, params, false)
        val focus = (params["focus"] ?: params["focus_topic"]).asText()?.trim()?.takeIf { it.isNotEmpty() }
        val payload = if (focus != null) mapOf("focus" to JsonPrimitive(focus)) else emptyMap()
        val res = mutate(sid, profile, "compress", payload, withGeneration = true, rawSend = rawSend)
        val obj = res as? JsonObject ?: return res
        val extras = mutableMapOf<String, JsonElement>()
        if ("status" !in obj) extras["status"] = JsonPrimitive("compressed")
        if ("message" !in obj) obj["summary"].asText()?.let { extras["message"] = JsonPrimitive(it) }
        return if (extras.isEmpty()) obj else JsonObject(obj + extras)
    }

    private suspend fun executeWorkspaceMove(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = (params["session_key"] ?: params["session_id"]).sessionIdOrNull()
            ?: return rawSend(GatewayMethods.SESSION_WORKSPACE_MOVE, params, false)
        val cwd = params["cwd"].asText().orEmpty()
        return mutate(sid, profile, "workspace", mapOf("cwd" to JsonPrimitive(cwd)), withGeneration = true, rawSend = rawSend)
    }

    private suspend fun executeUsage(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull() ?: return rawSend(GatewayMethods.SESSION_STATS, params, false)
        val wire = buildMap<String, JsonElement> {
            put("session_id", JsonPrimitive(sid))
            if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
        }
        val res = rawSend(GatewayMethods.SESSION_STATS, wire, false)
        val obj = res as? JsonObject ?: return res
        return JsonObject(
            obj + mapOf(
                "calls" to (obj["calls"] ?: obj["api_calls"] ?: JsonPrimitive(0)),
                "input" to (obj["input"] ?: obj["input_tokens"] ?: JsonPrimitive(0)),
                "output" to (obj["output"] ?: obj["output_tokens"] ?: JsonPrimitive(0)),
                "total" to (obj["total"] ?: obj["total_tokens"] ?: JsonPrimitive(0)),
            ),
        )
    }

    private suspend fun executeUndo(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull() ?: return JsonObject(mapOf("removed" to JsonPrimitive(0)))
        val histParams = buildMap<String, JsonElement> {
            put("session_id", JsonPrimitive(sid))
            if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
        }
        val hist = rawSend(GatewayMethods.SESSION_HISTORY, histParams, false) as? JsonObject
        val messages = (hist?.get("messages") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val lastUserRowId = messages.lastOrNull { msg ->
            msg["role"].asText() == "user" && (msg["row_id"] ?: msg["_row_id"]).asLongOrNull()?.let { it > 0L } == true
        }?.let { (it["row_id"] ?: it["_row_id"]).asLongOrNull() }
            ?: return JsonObject(mapOf("removed" to JsonPrimitive(0)))

        val obj = mutate(
            sessionId = sid,
            profile = profile,
            operation = "rewind",
            payload = mapOf("target_message_id" to JsonPrimitive(lastUserRowId)),
            withGeneration = true,
            rawSend = rawSend,
        ) as? JsonObject ?: return JsonObject(mapOf("removed" to JsonPrimitive(1)))
        return JsonObject(obj + ("removed" to (obj["rewound_count"] ?: JsonPrimitive(1))))
    }

    private suspend fun executeApprovalRespond(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val promptId = (params["prompt_id"] ?: params["request_id"]).asText().orEmpty()
        val tracked = findPrompt(promptId, profile)
        val sid = params["session_id"].sessionIdOrNull() ?: tracked?.sessionId
            ?: return rawSend(GatewayMethods.APPROVAL_RESPOND, params, false)
        val effProfile = profile ?: tracked?.profile?.takeIf { it != DEFAULT_PROFILE }
        val owner = OwnerKey(canonicalProfile(effProfile), sid)
        val generation = params["execution_generation"].asLongOrNull()
            ?: tracked?.executionGeneration
            ?: generations[owner]
            ?: 0L
        val wire = buildMap<String, JsonElement> {
            put("session_id", JsonPrimitive(sid))
            put("execution_generation", JsonPrimitive(generation))
            put("prompt_id", JsonPrimitive(promptId))
            put("choice", JsonPrimitive(params["choice"].asText().orEmpty()))
            if (!effProfile.isNullOrBlank()) put("profile", JsonPrimitive(effProfile))
        }
        val res = rawSend(GatewayMethods.APPROVAL_RESPOND, wire, false)
        removePrompt(promptId, effProfile)
        return res
    }

    // ── config.get / config.set / slash.exec ───────────────────────────────

    private suspend fun executeConfigGet(
        params: Map<String, JsonElement>,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        if (params["key"].asText() == "personality") {
            val fullParams = buildMap {
                params["profile"]?.let { put("profile", it) }
                params["session_id"]?.let { put("session_id", it) }
                put("key", JsonPrimitive("full"))
            }
            val res = rawSend(GatewayMethods.CONFIG_GET, fullParams, false)
            val display = ((res as? JsonObject)?.get("config") as? JsonObject)?.get("display") as? JsonObject
            val value = display?.get("personality").asText()?.trim()?.takeIf { it.isNotEmpty() } ?: "none"
            return JsonObject(mapOf("key" to JsonPrimitive("personality"), "value" to JsonPrimitive(value)))
        }
        return observeResult(GatewayMethods.CONFIG_GET, params, rawSend(GatewayMethods.CONFIG_GET, params, false))
    }

    private suspend fun executeConfigSet(
        params: Map<String, JsonElement>,
        profile: String?,
        currentSessionId: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        when (params["key"].asText()) {
            "model" -> {
                val sid = params["session_id"].sessionIdOrNull()
                val pick = parseModelMutationPayload(params["value"].asText().orEmpty())
                if (sid != null && pick != null) {
                    val confirmed = (params["confirm_expensive_model"] as? JsonPrimitive)?.booleanOrNull == true
                    return executeModelMutation(sid, profile, pick.first, pick.second, confirmed, forSlash = false, rawSend)
                }
            }
            "reasoning" -> {
                val sid = params["session_id"].sessionIdOrNull()
                val scope = params["scope"].asText()
                if (sid != null) {
                    val effort = params["value"].asText()?.trim()?.lowercase()
                    if (scope != "global" && effort != null && effort in CANONICAL_REASONING_EFFORTS) {
                        val res = mutate(sid, profile, "reasoning", mapOf("effort" to JsonPrimitive(effort)), withGeneration = true, rawSend = rawSend)
                        val obj = res as? JsonObject ?: return res
                        return JsonObject(obj + mapOf("ok" to JsonPrimitive(true), "value" to (obj["effort"] ?: JsonPrimitive(effort))))
                    }
                } else {
                    return withLiveSession(profile, currentSessionId, rawSend) { targetSid ->
                        val wire = params + mapOf("session_id" to JsonPrimitive(targetSid), "scope" to JsonPrimitive("global"))
                        observeResult(GatewayMethods.CONFIG_SET, wire, rawSend(GatewayMethods.CONFIG_SET, wire, false))
                    }
                }
            }
            "approvals.mode", "approval_mode" -> {
                if (params["session_id"].sessionIdOrNull() == null) {
                    return withLiveSession(profile, currentSessionId, rawSend) { targetSid ->
                        val wire = params + ("session_id" to JsonPrimitive(targetSid))
                        observeResult(GatewayMethods.CONFIG_SET, wire, rawSend(GatewayMethods.CONFIG_SET, wire, false))
                    }
                }
            }
        }
        return observeResult(GatewayMethods.CONFIG_SET, params, rawSend(GatewayMethods.CONFIG_SET, params, true))
    }

    private suspend fun executeSlashExec(
        params: Map<String, JsonElement>,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val sid = params["session_id"].sessionIdOrNull()
        val raw = params["command"].asText().orEmpty().trim().removePrefix("/").trim()
        if (sid != null && raw.isNotEmpty()) {
            val parts = raw.split(Regex("\\s+"), limit = 2)
            val verb = parts[0].lowercase()
            val arg = parts.getOrNull(1)?.trim().orEmpty()
            when {
                verb == "model" && arg.isNotEmpty() -> {
                    parseModelMutationPayload(arg)?.let { (model, provider) ->
                        val confirmed = (params["confirm_expensive_model"] as? JsonPrimitive)?.booleanOrNull == true
                        return executeModelMutation(sid, profile, model, provider, confirmed, forSlash = true, rawSend)
                    }
                }
                verb == "branch" -> {
                    val branchParams = buildMap<String, JsonElement> {
                        put("session_id", JsonPrimitive(sid))
                        if (arg.isNotEmpty()) put("title", JsonPrimitive(arg))
                        if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
                    }
                    val res = executeBranch(branchParams, profile, rawSend)
                    val obj = res as? JsonObject ?: return res
                    val child = obj["branched_session_id"].sessionIdOrNull() ?: obj["session_id"].sessionIdOrNull().orEmpty()
                    return JsonObject(obj + mapOf("type" to JsonPrimitive("exec"), "output" to JsonPrimitive(if (child.isNotEmpty()) "branch: $child" else "branch: ok")))
                }
                verb == "compress" -> {
                    val compressParams = buildMap<String, JsonElement> {
                        put("session_id", JsonPrimitive(sid))
                        if (arg.isNotEmpty()) put("focus", JsonPrimitive(arg))
                        if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
                    }
                    val res = executeCompress(compressParams, profile, rawSend)
                    val obj = res as? JsonObject ?: return res
                    val out = if (obj["status"].asText() == "preview") {
                        (obj["lines"] as? JsonArray)?.mapNotNull { it.asText() }?.joinToString("\n").orEmpty()
                    } else {
                        val target = (obj["target_session_id"] ?: obj["session_id"]).sessionIdOrNull() ?: sid
                        "compress: $target"
                    }
                    return JsonObject(obj + mapOf("type" to JsonPrimitive("exec"), "output" to JsonPrimitive(out.ifBlank { "compress: ok" })))
                }
            }
        }
        return observeResult(GatewayMethods.SLASH_EXEC, params, rawSend(GatewayMethods.SLASH_EXEC, params, true))
    }

    private suspend fun executeModelMutation(
        sessionId: String,
        profile: String?,
        model: String,
        provider: String,
        confirmed: Boolean,
        forSlash: Boolean,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val owner = OwnerKey(canonicalProfile(profile), sessionId)
        val confirmKey = ModelConfirmKey(owner, model, provider)
        val token = if (confirmed) modelConfirmations[confirmKey] else null
        val payload = buildMap<String, JsonElement> {
            put("model", JsonPrimitive(model))
            if (provider.isNotBlank()) put("provider", JsonPrimitive(provider))
            if (!token.isNullOrBlank()) put("confirm", JsonPrimitive(token))
        }
        val res = try {
            mutate(sessionId, profile, "model", payload, withGeneration = true, rawSend = rawSend)
        } catch (e: GatewayException) {
            if (token != null && e.code != null) modelConfirmations.remove(confirmKey, token)
            throw e
        }
        if (token != null) modelConfirmations.remove(confirmKey, token)

        val obj = res as? JsonObject ?: return res
        val status = obj["status"].asText()
        val extras = buildMap<String, JsonElement> {
            when (status) {
                "confirmation_required" -> {
                    obj["confirm"].asText()?.takeIf { it.isNotBlank() }?.let { modelConfirmations[confirmKey] = it }
                    put("confirm_required", JsonPrimitive(true))
                    if (forSlash) {
                        put("type", JsonPrimitive("exec"))
                        put("output", obj["confirm_message"] ?: JsonPrimitive("Confirmation required."))
                    }
                }
                "deferred" -> {
                    put("ok", JsonPrimitive(true))
                    put("deferred", JsonPrimitive(true))
                    if (forSlash) {
                        put("type", JsonPrimitive("exec"))
                        put("output", JsonPrimitive("model: $model (applies on your next message)"))
                    }
                }
                else -> {
                    put("ok", JsonPrimitive(true))
                    if (forSlash) {
                        val outModel = obj["model"].asText()?.takeIf { it.isNotBlank() } ?: model
                        val outProvider = obj["provider"].asText()?.takeIf { it.isNotBlank() } ?: provider.takeIf { it.isNotBlank() }
                        val summary = obj["note"].asText() ?: if (outProvider != null) "model: $outModel ($outProvider)" else "model: $outModel"
                        put("type", JsonPrimitive("exec"))
                        put("output", JsonPrimitive(summary))
                    }
                }
            }
        }
        return JsonObject(obj + extras)
    }

    private fun parseModelMutationPayload(raw: String): Pair<String, String>? {
        val tokens = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        val filtered = tokens.filterIndexed { i, tok ->
            !(tok == "--session" && tokens.getOrNull(i - 1) != "--provider")
        }
        val model = filtered.firstOrNull() ?: return null
        if (model.startsWith("-")) return null
        val flags = filtered.drop(1)
        return when {
            flags.isEmpty() -> model to ""
            flags.size == 2 && flags[0] == "--provider" && !flags[1].startsWith("-") -> model to flags[1]
            else -> null
        }
    }

    // ── session-bound utilities & groups.retry ─────────────────────────────

    private suspend fun executeSessionBound(
        method: String,
        params: Map<String, JsonElement>,
        currentSessionId: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        if (!params["session_id"].sessionIdOrNull().isNullOrBlank()) {
            return rawSend(method, params, false)
        }
        return withLiveSession(params["profile"].asText(), currentSessionId, rawSend) { targetSid ->
            rawSend(method, params + ("session_id" to JsonPrimitive(targetSid)), false)
        }
    }

    private suspend fun executeGroupsRetry(
        params: Map<String, JsonElement>,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        if ("member_id" in params && "execution_generation" in params) {
            return rawSend(GatewayMethods.GROUPS_RETRY, params, false)
        }
        val roomId = params["room_id"].asText()?.takeIf { it.isNotBlank() }
            ?: return rawSend(GatewayMethods.GROUPS_RETRY, params, false)
        val taskId = params["task_id"].asText()?.takeIf { it.isNotBlank() }
            ?: return rawSend(GatewayMethods.GROUPS_RETRY, params, false)
        val state = runCatching {
            rawSend(GatewayMethods.GROUPS_STATE, mapOf("room_id" to JsonPrimitive(roomId)), false) as? JsonObject
        }.getOrNull()
        val actions = ((state?.get("driver_status") as? JsonObject)?.get("pending_actions") as? JsonArray)
            .orEmpty().mapNotNull { it as? JsonObject }
        val match = actions.firstOrNull { it["kind"].asText() == "retry" && it["task_id"].asText() == taskId }
            ?: actions.firstOrNull { it["task_id"].asText() == taskId }
        val memberId = params["member_id"].asText() ?: match?.get("member_id").asText()
        val gen = params["execution_generation"].asLongOrNull() ?: match?.asLongOrNull("execution_generation")
        if (memberId.isNullOrBlank() || gen == null) {
            return rawSend(GatewayMethods.GROUPS_RETRY, params, false)
        }
        return rawSend(
            GatewayMethods.GROUPS_RETRY,
            mapOf(
                "room_id" to JsonPrimitive(roomId),
                "member_id" to JsonPrimitive(memberId),
                "task_id" to JsonPrimitive(taskId),
                "execution_generation" to JsonPrimitive(gen),
            ),
            false,
        )
    }

    private suspend fun withLiveSession(
        profile: String?,
        currentSessionId: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
        action: suspend (sessionId: String) -> JsonElement,
    ): JsonElement {
        val profKey = canonicalProfile(profile)
        val candidate = subscriptions.keys.firstOrNull { it.profile == profKey }?.sessionId
            ?: currentSessionId?.takeIf { it.isNotBlank() && profKey == DEFAULT_PROFILE }
            ?: runCatching {
                val listParams = buildMap<String, JsonElement> {
                    put("scope", JsonPrimitive("live"))
                    put("limit", JsonPrimitive(1))
                    if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
                }
                extractSessions(rawSend(GatewayMethods.SESSION_LIST, listParams, false))
                    .firstOrNull()?.rowId()
            }.getOrNull()

        if (!candidate.isNullOrBlank()) {
            try {
                return action(candidate)
            } catch (e: GatewayException) {
                val reason = e.errorData?.get("reason").asText() ?: e.rpcMessage
                if (reason != "not_found" && reason != "profile_mismatch" && reason != "permission_denied") throw e
                subscriptions.remove(OwnerKey(profKey, candidate))
            }
        }

        val createParams = buildMap<String, JsonElement> {
            put("hidden", JsonPrimitive(true))
            if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
        }
        val created = executeCreate(createParams, rawSend, track = false) as? JsonObject
        val scratchSid = created?.get("session_id").sessionIdOrNull()
            ?: throw GatewayException("Canonical scratch session.create returned no session_id")
        return try {
            action(scratchSid)
        } finally {
            val owner = OwnerKey(profKey, scratchSid)
            runCatching {
                executeClose(
                    buildMap {
                        put("session_id", JsonPrimitive(scratchSid))
                        if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
                    },
                    profile,
                    rawSend,
                )
            }
            revisions.remove(owner)
            generations.remove(owner)
            subscriptions.remove(owner)
        }
    }

    // ── shared mutation + fence handling ───────────────────────────────────

    private suspend fun mutate(
        sessionId: String,
        profile: String?,
        operation: String,
        payload: Map<String, JsonElement>,
        withGeneration: Boolean,
        primeIfMissing: Boolean = true,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ): JsonElement {
        val owner = OwnerKey(canonicalProfile(profile), sessionId)
        if (withGeneration && primeIfMissing && (revisions[owner] == null || generations[owner] == null)) {
            primeFences(sessionId, profile, rawSend)
        }

        fun buildWire(): Map<String, JsonElement> = buildMap {
            put("session_id", JsonPrimitive(sessionId))
            put("request_id", JsonPrimitive(uuidProvider()))
            put("expected_revision", JsonPrimitive(revisions[owner] ?: 0L))
            if (withGeneration) put("expected_generation", JsonPrimitive(generations[owner] ?: 0L))
            put("operation", JsonPrimitive(operation))
            put("payload", JsonObject(payload))
            if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
        }

        val firstWire = buildWire()
        return try {
            observeResult(GatewayMethods.SESSION_MUTATE, firstWire, rawSend(GatewayMethods.SESSION_MUTATE, firstWire, false))
        } catch (e: GatewayException) {
            if (!isFenceConflict(e)) throw e
            val adopted = adoptErrorFences(sessionId, profile, e)
            if (!adopted && withGeneration) {
                primeFences(sessionId, profile, rawSend)
            } else if (!adopted) {
                throw e
            }
            val retryWire = buildWire()
            observeResult(GatewayMethods.SESSION_MUTATE, retryWire, rawSend(GatewayMethods.SESSION_MUTATE, retryWire, false))
        }
    }

    private suspend fun primeFences(
        sessionId: String,
        profile: String?,
        rawSend: suspend (String, Map<String, JsonElement>, Boolean) -> JsonElement,
    ) {
        val wire = buildMap<String, JsonElement> {
            put("session_id", JsonPrimitive(sessionId))
            put("omit_messages", JsonPrimitive(true))
            if (!profile.isNullOrBlank()) put("profile", JsonPrimitive(profile))
        }
        runCatching {
            observeResult(GatewayMethods.SESSION_RESUME, wire, rawSend(GatewayMethods.SESSION_RESUME, wire, false))
        }.onFailure { Timber.w(it, "[Canonical] Failed to prime fences for $sessionId") }
    }

    private fun isFenceConflict(e: GatewayException): Boolean {
        val reason = e.errorData?.get("reason").asText() ?: e.rpcMessage
        return reason == "revision_conflict" || reason == "stale_generation"
    }

    private fun adoptErrorFences(sessionId: String, profile: String?, e: GatewayException): Boolean {
        val data = e.errorData ?: return false
        val owner = OwnerKey(canonicalProfile(profile), sessionId)
        var updated = false
        data.asLongOrNull("revision")?.let { rev ->
            if (rev > (revisions[owner] ?: -1L)) {
                revisions[owner] = rev
                updated = true
            }
        }
        data.asLongOrNull("execution_generation")?.let { gen ->
            if (gen > (generations[owner] ?: -1L)) {
                generations[owner] = gen
                updated = true
            }
        }
        return updated
    }

    private fun observeResult(
        wireMethod: String,
        requestParams: Map<String, JsonElement>,
        result: JsonElement,
    ): JsonElement {
        val obj = result as? JsonObject ?: return result
        val profile = canonicalProfile(requestParams["profile"].asText())
        val sid = obj["session_id"].sessionIdOrNull() ?: requestParams["session_id"].sessionIdOrNull()
        val isMutation = wireMethod == GatewayMethods.SESSION_MUTATE
        if (sid != null) {
            val owner = OwnerKey(profile, sid)
            obj.asLongOrNull("revision")?.let { rev ->
                if (!isMutation || rev >= (revisions[owner] ?: -1L)) revisions[owner] = rev
            }
            obj.asLongOrNull("execution_generation")?.let { gen ->
                if (gen > (generations[owner] ?: -1L)) generations[owner] = gen
            }
            obj["subscription_id"].asText()?.takeIf { it.isNotBlank() }?.let { subscriptions[owner] = it }
        }
        if (wireMethod == GatewayMethods.SESSION_CREATE || wireMethod == GatewayMethods.SESSION_RESUME) {
            return normalizeSnapshot(obj, sid, profile)
        }
        if (wireMethod == "session.events.since") {
            val profileObj = if (profile != DEFAULT_PROFILE) JsonObject(mapOf("profile" to JsonPrimitive(profile))) else JsonObject(emptyMap())
            for (ev in (obj["events"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }) {
                val type = (ev["event"] ?: ev["type"]).asText() ?: continue
                val evSid = (ev["sid"] ?: ev["session_id"]).sessionIdOrNull() ?: sid
                val evPayload = ev["payload"] as? JsonObject ?: JsonObject(emptyMap())
                observeEvent(type, evSid, JsonObject(profileObj + ev), evPayload)
            }
        }
        return obj
    }

    private fun normalizeSnapshot(obj: JsonObject, sid: String?, profile: String): JsonObject {
        val promptsArr = (obj["prompts"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        if (promptsArr.isEmpty() || sid == null) return obj
        val gen = obj.asLongOrNull("execution_generation") ?: generations[OwnerKey(profile, sid)] ?: 0L
        val existingOpen = (obj["open_requests"] as? JsonArray).orEmpty()
        val projected = buildJsonArray {
            existingOpen.forEach { add(it) }
            for (prompt in promptsArr) {
                val promptId = prompt["prompt_id"].asText()?.takeIf { it.isNotBlank() } ?: continue
                val kind = prompt["kind"].asText()?.takeIf { it.isNotBlank() } ?: continue
                val promptGen = prompt.asLongOrNull("execution_generation") ?: gen
                prompts[PromptKey(profile, promptId)] = CanonicalPrompt(promptId, sid, profile, promptGen, kind)
                add(
                    buildJsonObject {
                        put("id", promptId)
                        put("method", kind)
                        put("params", projectPromptParams(kind, sid, promptId, prompt))
                    },
                )
            }
        }
        return JsonObject(obj + ("open_requests" to projected))
    }

    private fun projectPromptParams(kind: String, sid: String, promptId: String, prompt: JsonObject): JsonObject =
        buildJsonObject {
            put("session_id", sid)
            if (kind == "clarify") {
                prompt["question"]?.let { put("question", it) }
                prompt["choices"]?.let { put("choices", it) }
                prompt["multi_select"]?.let { put("multi_select", it) }
                prompt["questions"]?.let { put("questions", it) }
            } else {
                put("request_id", promptId)
                prompt["command"]?.let { put("command", it) }
                prompt["description"]?.let { put("description", it) }
                prompt["choices"]?.let { put("choices", it) }
                prompt["pattern_keys"]?.let { put("pattern_keys", it) }
            }
        }

    private fun extractSessions(res: JsonElement): List<JsonObject> =
        ((res as? JsonObject)?.get("sessions") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    private fun JsonObject.rowId(): String? = this["id"].sessionIdOrNull() ?: this["session_id"].sessionIdOrNull()
    private fun canonicalProfile(profile: String?): String = profile?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_PROFILE
    private fun JsonObject.asLongOrNull(key: String): Long? = this[key].asLongOrNull()
    private fun JsonElement?.asLongOrNull(): Long? =
        (this as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }

    companion object {
        private const val DEFAULT_PROFILE = "default"
        private const val MAX_LIST_PAGE = 200
        private const val MAX_LIST_PAGES = 20

        private val CANONICAL_LIST_KEYS = setOf(
            "profile", "scope", "limit", "title", "include_hidden", "workspace", "picker", "query", "cursor",
        )
        private val CANONICAL_CREATE_SOURCES = setOf("cli", "tui", "gui", "acp", "tool", "oneshot")
        private val CANONICAL_CREATE_KEYS = setOf(
            "profile", "request_id", "source", "cwd", "row_cwd", "project_id", "model", "provider",
            "base_url", "api_key", "toolsets", "reasoning", "max_turns", "ignore_rules", "yolo",
            "safe_mode", "ignore_user_config", "skills", "checkpoints", "accept_hooks",
            "pass_session_id", "editor", "title", "hidden", "follow_profile_config",
            "service_tier", "cwd_explicit", "run_budget", "verbose", "client_env", "client",
        )
        private val CANONICAL_RESUME_KEYS = setOf(
            "profile", "session_id", "title", "latest", "workspace", "source", "editor",
            "api_key", "defer_history", "omit_messages", "cols", "display_projection",
        )
        private val CANONICAL_SUBMIT_KEYS = setOf(
            "profile", "session_id", "text", "submission_id", "input_id", "queued", "attachments",
            "finite", "unattended", "hermes_launched", "surface", "voice_context", "interrupted",
            "voice_turn", "display_kind", "title_preview", "turn_author", "api_text",
            "model_override", "clarify_batch",
        )
        private val CANONICAL_INTERRUPT_KEYS = setOf("profile", "session_id", "execution_generation", "hold_queue")
        private val CANONICAL_STEER_KEYS = setOf("profile", "session_id", "execution_generation", "text")
        private val CANONICAL_REASONING_EFFORTS = setOf(
            "none", "false", "disabled", "minimal", "low", "medium", "high", "xhigh", "max", "ultra",
        )
    }
}
