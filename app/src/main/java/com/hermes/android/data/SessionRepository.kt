package com.hermes.android.data

import com.hermes.android.domain.session.AgentTasks
import com.hermes.android.domain.session.AttachedSession
import com.hermes.android.domain.session.ChatSessions
import com.hermes.android.domain.session.Checkpoint
import com.hermes.android.domain.session.CheckpointDiff
import com.hermes.android.domain.session.CompressionResult
import com.hermes.android.domain.session.ContextBreakdown
import com.hermes.android.domain.session.ContextCategory
import com.hermes.android.domain.session.DelegationStatus
import com.hermes.android.domain.session.ModelChoice
import com.hermes.android.domain.session.RestoreResult
import com.hermes.android.domain.session.SessionCheckpoints
import com.hermes.android.domain.session.SessionContext
import com.hermes.android.domain.session.SteerResult
import com.hermes.android.domain.session.StoredMessages
import com.hermes.android.domain.session.SubagentRow
import com.hermes.android.domain.session.LiveSubagent
import com.hermes.android.domain.session.SubagentTail
import com.hermes.android.domain.session.TaskHistoryRow
import com.hermes.android.domain.session.TaskRow
import com.hermes.android.domain.session.TranscriptEntry
import com.hermes.android.gateway.GatewayClient
import com.hermes.android.gateway.GatewayException
import com.hermes.android.gateway.GatewayMethods
import com.hermes.android.gateway.SessionSource
import com.hermes.android.gateway.sessionAttachParams
import com.hermes.android.gateway.sessionIdOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.contentOrNull

/**
 * Milestone A — the single home for session-protocol semantics.
 *
 * Every correctness bug found in this codebase so far was a ViewModel
 * re-guessing protocol semantics on its own: a stored db id handed to an RPC
 * that resolves live ids (silent global write), a live id handed to
 * session.resume (4007), the raw active_list dumped as "tasks". This
 * repository owns those semantics exactly once:
 *
 * - **Two id kinds.** A LIVE id (`uuid4().hex[:8]`, key of the gateway's
 *   in-memory `_sessions`) and a STORED db key. They are NEVER equal — even a
 *   freshly created session gets both. `session.resume` resolves STORED ids
 *   (4007s on live ones, before its live fast-path); `session.activate`
 *   attaches to LIVE ids. [attach] hides that entirely.
 * - **Reasoning scope.** `config.set key=reasoning` with a live session id is
 *   session-scoped and never persists; without one it writes the global
 *   default. Both on purpose, together, in [setReasoningLevel].
 * - **Task identity.** Delegated work is distinguishable from other live
 *   sessions only via [TaskRegistry].
 *
 * ViewModels consume this API and never speak JSON-RPC session semantics
 * directly. Contract tests: `SessionRepositoryTest` (JVM, FakeGatewayClient).
 */
@Singleton
class SessionRepository @Inject constructor(
    private val gatewayClient: GatewayClient,
    private val taskRegistry: TaskRegistry,
) : ChatSessions, AgentTasks, SessionContext, SessionCheckpoints {

    // ── Attach (resume/activate semantics) ────────────────────────────────

    /**
     * Attach to a session given EITHER id kind.
     *
     * Stored ids (session lists, most_recent) go through `session.resume`,
     * which mints/reuses a live id bound to the transcript. Live ids (events,
     * active_list rows, notification extras) 4007 on resume, so we fall back
     * to `session.activate`. Callers that know they hold a live id pass
     * [preferLive] to try activate first and save the doomed round-trip.
     * Callers attaching a chat that is not the one on screen pass
     * [trackSession] false, so a reconnect does not resume that chat instead.
     */
    override suspend fun attach(
        sessionId: String,
        preferLive: Boolean,
        trackSession: Boolean,
    ): AttachedSession {
        val first = if (preferLive) GatewayMethods.SESSION_ACTIVATE else GatewayMethods.SESSION_RESUME
        val second = if (preferLive) GatewayMethods.SESSION_RESUME else GatewayMethods.SESSION_ACTIVATE
        val result = try {
            gatewayClient.request(first, sessionAttachParams(first, sessionId), trackSession = trackSession)
        } catch (firstError: Exception) {
            // Superseded (a newer chat was picked): not a refusal worth a second call.
            if (firstError is kotlinx.coroutines.CancellationException) throw firstError
            Timber.w("[Repo] $first failed (${firstError.message}); trying $second for $sessionId")
            gatewayClient.request(second, sessionAttachParams(second, sessionId), trackSession = trackSession)
        }
        val obj = result as? JsonObject
            ?: throw IllegalStateException("attach($sessionId): non-object payload")
        val liveId = obj.str("session_id").ifBlank { sessionId }
        return AttachedSession(liveId = liveId, raw = obj)
    }

    /**
     * Run a session-scoped RPC on [liveId], re-attaching through [storedId]
     * once when the gateway no longer holds that live id. The gateway only
     * accepts live ids and answers a reclaimed one (orphan reap, idle timeout,
     * LRU evict) with 4001/4007, expecting the client to resume the stored id;
     * this is the one place that does. Those codes mean the request was
     * rejected before it ran, so the retry cannot duplicate it. [onRebound]
     * sees the new attachment before the retry goes out.
     */
    override suspend fun <T> onLiveSession(
        liveId: String,
        storedId: String?,
        onRebound: (AttachedSession) -> Unit,
        call: suspend (liveId: String) -> T,
    ): T {
        try {
            return call(liveId)
        } catch (e: GatewayException) {
            if (storedId == null || !e.isSessionGone()) throw e
            Timber.w("[Repo] live session $liveId is gone (${e.message}); re-attaching $storedId")
            val attached = attach(storedId)
            onRebound(attached)
            return call(attached.liveId)
        }
    }

    private fun GatewayException.isSessionGone(): Boolean {
        val reason = (errorData?.get("reason") as? JsonPrimitive)?.contentOrNull
        if (reason != null) {
            return reason == "not_found" || reason == "permission_denied"
        }
        return message.orEmpty().let { it.startsWith("RPC error 4001:") || it.startsWith("RPC error 4007:") }
    }

    // ── Chats ──────────────────────────────────────────────────────────────

    /**
     * A reply typed somewhere other than the chat screen (a notification). The chat may not
     * be live on this gateway any more (a restart, a reaped session), so it is attached first:
     * session.resume reuses the live session when there is one. Not tracked, so a reconnect
     * keeps resuming the chat that is open in the app.
     */
    override suspend fun replyFromOutside(sessionId: String, text: String) {
        val liveId = attach(sessionId, trackSession = false).liveId
        gatewayClient.request(
            GatewayMethods.PROMPT_SUBMIT,
            buildJsonObject {
                put("text", text)
                put("session_id", liveId)
            }.toElementMap(),
            timeoutMs = 20_000,
            trackSession = false,
        )
        Timber.i("[Repo] reply from outside the chat sent to $liveId")
    }

    /** The STORED id of the chat the server used last, or null when it has none. */
    override suspend fun mostRecentId(): String? =
        (gatewayClient.request(GatewayMethods.SESSION_MOST_RECENT) as? JsonObject)?.get("session_id").sessionIdOrNull()

    /**
     * A new chat, working in [cwd] when given. Filed under [SessionSource.CHAT], so the model
     * knows it can hand over files. Null when the server named no session.
     */
    override suspend fun createChat(cwd: String?): AttachedSession? {
        val params = buildJsonObject {
            cwd?.let { put("cwd", it) }
            put("source", SessionSource.CHAT)
        }.toElementMap()
        val created = gatewayClient.request(GatewayMethods.SESSION_CREATE, params) as? JsonObject ?: return null
        val liveId = created["session_id"].sessionIdOrNull() ?: return null
        return AttachedSession(liveId = liveId, raw = created)
    }

    /**
     * `session.create` with [title], then `session.title` on the new runtime, which saves the
     * row at once (a chat is otherwise stored on its first prompt). A refused title closes the
     * runtime and deletes its row, so no untitled stray is left in the list.
     */
    override suspend fun createTitledChat(title: String, cwd: String?): AttachedSession? {
        val params = buildJsonObject {
            put("title", title)
            cwd?.let { put("cwd", it) }
            put("source", SessionSource.CHAT)
        }.toElementMap()
        // Not the reconnect target yet: it may be discarded below, and opening it adopts it.
        val created = gatewayClient.request(GatewayMethods.SESSION_CREATE, params, trackSession = false) as? JsonObject
            ?: return null
        val liveId = created["session_id"].sessionIdOrNull() ?: return null
        val attached = AttachedSession(liveId = liveId, raw = created)
        try {
            gatewayClient.request(
                GatewayMethods.SESSION_TITLE,
                buildJsonObject {
                    put("session_id", liveId)
                    put("title", title)
                }.toElementMap(),
                trackSession = false,
            )
        } catch (e: Exception) {
            discardNewChat(attached)
            throw e
        }
        return attached
    }

    /** Closes the runtime first: the server refuses to delete a row a live session holds (4023). */
    override suspend fun discardNewChat(created: AttachedSession) {
        runCatching {
            gatewayClient.request(
                GatewayMethods.SESSION_CLOSE,
                buildJsonObject { put("session_id", created.liveId) }.toElementMap(),
                timeoutMs = 5_000,
            )
        }
        created.storedId?.let { stored ->
            runCatching {
                gatewayClient.request(
                    GatewayMethods.SESSION_DELETE,
                    buildJsonObject { put("session_id", stored) }.toElementMap(),
                    trackSession = false,
                )
            }.onFailure { Timber.w(it, "[Sessions] discarding new chat $stored failed") }
        }
    }

    /**
     * Lend [block] a throwaway session, closed after: some writes need a session, and a fresh
     * install has none (a sessionless model set answers 4001).
     */
    override suspend fun <T> withScratchSession(block: suspend (liveId: String) -> T): T {
        val created = gatewayClient.request(GatewayMethods.SESSION_CREATE) as? JsonObject
        val liveId = created?.get("session_id").sessionIdOrNull()
            ?: throw GatewayException("session.create returned no session_id")
        return try {
            block(liveId)
        } finally {
            runCatching {
                gatewayClient.request(
                    GatewayMethods.SESSION_CLOSE,
                    buildJsonObject { put("session_id", liveId) }.toElementMap(),
                    timeoutMs = 5_000,
                )
            }
        }
    }

    /** The server's stored chats, as session.list sends them. */
    override suspend fun storedChats(limit: Int?): JsonElement =
        if (limit == null) gatewayClient.request(GatewayMethods.SESSION_LIST)
        else gatewayClient.request(GatewayMethods.SESSION_LIST, buildJsonObject { put("limit", limit) }.toElementMap())

    /** The transcript of a LIVE session as the server stores it, row ids included. */
    override suspend fun history(liveId: String): JsonElement =
        gatewayClient.request(
            GatewayMethods.SESSION_HISTORY,
            buildJsonObject { put("session_id", liveId) }.toElementMap(),
        )

    /** A new chat that goes on from a copy of [liveId]'s; its id, or null when none came back. */
    override suspend fun branch(liveId: String): String? =
        (gatewayClient.request(
            GatewayMethods.SESSION_BRANCH,
            buildJsonObject { put("session_id", liveId) }.toElementMap(),
        ) as? JsonObject)?.get("session_id").sessionIdOrNull()

    /**
     * Token use of a LIVE session ({calls, input, output, total, credits_lines}); the counters
     * are the live agent's, so a chat resumed just now has none.
     */
    override suspend fun usage(liveId: String): JsonObject? =
        gatewayClient.request(
            GatewayMethods.SESSION_USAGE,
            buildJsonObject { put("session_id", liveId) }.toElementMap(),
            trackSession = false,
        ) as? JsonObject

    /** Hands [text] to the turn running in [liveId]. A live-only method: a stored id answers 4001. */
    override suspend fun steer(liveId: String, text: String): SteerResult {
        val result = gatewayClient.request(
            GatewayMethods.SESSION_STEER,
            buildJsonObject {
                put("session_id", liveId)
                put("text", text)
            }.toElementMap(),
        ) as? JsonObject
        return SteerResult(
            accepted = result?.str("status") != "rejected",
            note = (result?.get("text") as? JsonPrimitive)?.contentOrNull,
        )
    }

    /**
     * Stops the turn running in [liveId], then the background processes it started. Not
     * process.stop: that is the registry's kill_all, and stopping one chat killed the others'
     * work. process.list/process.kill are scoped to the session.
     */
    override suspend fun stopTurn(liveId: String) {
        try {
            gatewayClient.request(
                GatewayMethods.SESSION_INTERRUPT,
                buildJsonObject { put("session_id", liveId) }.toElementMap(),
                timeoutMs = 5_000,
            )
        } catch (e: Exception) {
            Timber.w(e, "[Repo] session.interrupt did not complete quickly")
        }
        try {
            val listed = gatewayClient.request(
                GatewayMethods.PROCESS_LIST,
                buildJsonObject { put("session_id", liveId) }.toElementMap(),
                timeoutMs = 5_000,
            )
            val processes = (listed as? JsonObject)?.get("processes") as? JsonArray ?: JsonArray(emptyList())
            for (entry in processes) {
                val row = entry as? JsonObject ?: continue
                // The registry names a process id "session_id" (a "proc_…" handle), which is
                // not the chat session id.
                val procId = (row["session_id"] as? JsonPrimitive)?.contentOrNull
                if (procId.isNullOrBlank()) continue
                if ((row["status"] as? JsonPrimitive)?.contentOrNull == "exited") continue
                gatewayClient.request(
                    GatewayMethods.PROCESS_KILL,
                    buildJsonObject {
                        put("session_id", liveId)
                        put("process_id", procId)
                    }.toElementMap(),
                    timeoutMs = 5_000,
                )
            }
        } catch (e: Exception) {
            Timber.d(e, "[Repo] session-scoped process cleanup skipped/failed")
        }
    }

    // ── Tasks (delegation) ─────────────────────────────────────────────────

    /**
     * Flat list of available models across authenticated providers, for the
     * per-task model picker. Shape mirrors ConfigViewModel.parseModelOptions
     * (build_models_payload → {providers:[{slug, models:[str]}]}).
     */
    override suspend fun availableModels(): List<ModelChoice> {
        val result = gatewayClient.request(GatewayMethods.MODEL_OPTIONS)
        val providers = ((result as? JsonObject)?.get("providers") as? JsonArray) ?: return emptyList()
        return providers.mapNotNull { it as? JsonObject }.flatMap { p ->
            val slug = p.str("slug")
            (p["models"] as? JsonArray).orEmptyStrings().map { ModelChoice(slug, it) }
        }
    }

    private fun JsonArray?.orEmptyStrings(): List<String> =
        this?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.filter { it.isNotBlank() } ?: emptyList()

    /**
     * Launch delegated work: a titled session + one prompt, registered so the
     * Task Desk can tell it apart from every other live session. The created
     * session is deliberately NOT tracked as the reconnect auto-resume target
     * (that belongs to the user's chat). [reasoningEffort] is a per-session
     * override (none/minimal/low/medium/high/xhigh); blank leaves the default.
     */
    override suspend fun launchTask(
        title: String,
        prompt: String,
        reasoningEffort: String?,
        model: ModelChoice?,
    ): String {
        val createParams = buildJsonObject {
            val cleanTitle = title.trim()
            if (cleanTitle.isNotEmpty()) put("title", cleanTitle)
            put("source", SessionSource.TASK)
            reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }?.let { put("reasoning_effort", it) }
            model?.let {
                put("model", it.modelId)
                if (it.provider.isNotBlank()) put("provider", it.provider)
            }
        }.toElementMap()
        val created = gatewayClient.request(
            GatewayMethods.SESSION_CREATE, createParams, trackSession = false,
        ) as? JsonObject ?: throw IllegalStateException("session.create: non-object payload")

        val liveId = created.str("session_id")
            .ifBlank { throw IllegalStateException("session.create returned no session_id") }
        taskRegistry.register(liveId, created.str("stored_session_id").takeIf { it.isNotBlank() })

        gatewayClient.request(
            GatewayMethods.PROMPT_SUBMIT,
            buildJsonObject {
                put("text", prompt.trim())
                put("session_id", liveId)
            }.toElementMap(),
        )
        Timber.i("[Repo] task '$title' launched as $liveId")
        return liveId
    }

    /** Live sessions that belong to the Task Desk (registry-filtered). */
    override suspend fun activeTasks(): List<TaskRow> {
        val result = gatewayClient.request(GatewayMethods.SESSION_ACTIVE_LIST)
        val rows = ((result as? JsonObject)?.get("sessions") as? JsonArray)
            ?.mapNotNull { it as? JsonObject } ?: return emptyList()
        return rows.mapNotNull { row ->
            val id = row.str("id")
            if (id.isEmpty()) return@mapNotNull null
            val key = row.str("session_key")
            if (!taskRegistry.isTask(id, key)) return@mapNotNull null
            TaskRow(
                id = id,
                sessionKey = key,
                title = row.str("title").ifEmpty { key.ifEmpty { id } },
                status = row.str("status"),
                preview = row.str("preview"),
                model = row.str("model"),
                messageCount = row.str("message_count").toIntOrNull() ?: 0,
                lastActive = row.str("last_active").toDoubleOrNull() ?: 0.0,
            )
        }.sortedByDescending { it.lastActive }
    }

    /**
     * Tasks launched from this app that are no longer live — read from the
     * server's persistent session store (session.list), filtered to our
     * source AND the local registry (a shared server could hold pocket_task
     * rows this device never created). Newest first.
     */
    override suspend fun taskHistory(): List<TaskHistoryRow> {
        val result = gatewayClient.request(GatewayMethods.SESSION_LIST)
        val rows = ((result as? JsonObject)?.get("sessions") as? JsonArray)
            ?.mapNotNull { it as? JsonObject } ?: return emptyList()
        return rows.mapNotNull { row ->
            val id = row.str("id")
            if (id.isEmpty()) return@mapNotNull null
            val src = row.str("source")
            val isOurs = (src == SessionSource.TASK || src == "gui" || src == "local") && taskRegistry.isTask(id, id)
            if (!isOurs) return@mapNotNull null
            TaskHistoryRow(
                id = id,
                title = row.str("title").ifEmpty { id },
                preview = row.str("preview"),
                messageCount = row.str("message_count").toIntOrNull() ?: 0,
            )
        }
    }

    /**
     * Full transcript of a task for the result sheet. Attaches first (server
     * lazily rebuilds a reaped session from its db row), so it works for both
     * live and finished tasks.
     */
    override suspend fun transcript(sessionId: String): List<TranscriptEntry> {
        val messages = storedMessages(sessionId).messages ?: return emptyList()
        return messages.mapNotNull { it as? JsonObject }.mapNotNull { m ->
            val role = m.str("role").ifEmpty { return@mapNotNull null }
            val text = m.str("content").ifEmpty { m.str("text") }
            if (text.isBlank()) null else TranscriptEntry(role, text)
        }
    }

    /**
     * Raw history rows of a chat that is not on screen, by either id kind.
     * `session.history` only takes live ids and list rows carry stored ones,
     * so this attaches first; the resume payload usually carries the
     * messages itself. Not tracked: looking at a chat must not make a
     * reconnect resume it in place of the open one.
     */
    override suspend fun storedMessages(sessionId: String): StoredMessages {
        val attached = attach(sessionId, trackSession = false)
        val messages = attached.raw["messages"] as? JsonArray
            ?: run {
                val hist = gatewayClient.request(
                    GatewayMethods.SESSION_HISTORY,
                    buildJsonObject { put("session_id", attached.liveId) }.toElementMap(),
                    trackSession = false,
                )
                (hist as? JsonObject)?.get("messages") as? JsonArray
            }
        return StoredMessages(attached.liveId, messages)
    }

    /**
     * Rename a chat by either id kind. `session.title` only takes live ids
     * (a stored id answers 4001), and the drawer and Sessions list hold
     * stored ones. Resume reuses the chat's live session when it has one.
     */
    override suspend fun rename(sessionId: String, title: String) {
        val liveId = attach(sessionId, trackSession = false).liveId
        gatewayClient.request(
            GatewayMethods.SESSION_TITLE,
            buildJsonObject {
                put("session_id", liveId)
                put("title", title)
            }.toElementMap(),
            trackSession = false,
        )
    }

    /**
     * Tasks that have finished (a stored transcript with content, not
     * currently streaming) — the completion set the notifier drives from.
     * Cross-references session.list (persistent; survives session reaping)
     * against the live running set so a task mid-turn is never reported done.
     */
    override suspend fun finishedTasks(): List<TaskHistoryRow> {
        // active_list rows are keyed by live id, session.list rows by stored
        // id; a running task has to be recognized under either.
        val running = activeTasks().filter { it.isRunning }
            .flatMap { listOf(it.id, it.sessionKey) }
            .filter { it.isNotEmpty() }
            .toSet()
        return taskHistory().filter { it.id !in running && it.messageCount > 0 }
    }

    override suspend fun interrupt(liveId: String) {
        gatewayClient.request(
            GatewayMethods.SESSION_INTERRUPT,
            buildJsonObject { put("session_id", liveId) }.toElementMap(),
        )
    }

    /** Tears the live worker down; the transcript stays in the server store. */
    override suspend fun closeSession(liveId: String) {
        gatewayClient.request(
            GatewayMethods.SESSION_CLOSE,
            buildJsonObject { put("session_id", liveId) }.toElementMap(),
        )
    }

    // ── Reasoning effort ───────────────────────────────────────────────────

    /**
     * The effort the given live session actually runs at (server prefers the
     * session's live reasoning_config over the global config.yaml default).
     */
    override suspend fun reasoningLevel(liveSessionId: String?): String {
        val params = buildJsonObject {
            put("key", "reasoning")
            liveSessionId?.let { put("session_id", it) }
        }.toElementMap()
        val result = gatewayClient.request(GatewayMethods.CONFIG_GET, params)
        return (result as? JsonObject)?.str("value")?.trim()?.takeIf { it.isNotBlank() } ?: "medium"
    }

    /**
     * Session-scoped write (immediate effect on the live chat) plus, when
     * [persistGlobal], a best-effort global write so the choice survives new
     * chats and app restarts — the session write alone dies with the session.
     */
    override suspend fun setReasoningLevel(
        rawLevel: String,
        liveSessionId: String?,
        persistGlobal: Boolean,
    ): String {
        val level = rawLevel.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        val params = buildJsonObject {
            put("key", "reasoning")
            put("value", level)
            liveSessionId?.let { put("session_id", it) }
        }.toElementMap()
        gatewayClient.request(GatewayMethods.CONFIG_SET, params)
        if (persistGlobal && liveSessionId != null) {
            try {
                gatewayClient.request(
                    GatewayMethods.CONFIG_SET,
                    buildJsonObject {
                        put("key", "reasoning")
                        put("value", level)
                    }.toElementMap(),
                )
            } catch (e: Exception) {
                Timber.w(e, "[Repo] reasoning global persist failed (live change applied)")
            }
        }
        return level
    }

    // ── Delegation control (subagent spawning, process-wide not per-session) ─

    override suspend fun delegationStatus(): DelegationStatus {
        val result = gatewayClient.request(GatewayMethods.DELEGATION_STATUS) as? JsonObject
            ?: return DelegationStatus(emptyList(), false, 0, 0)
        val rows = (result["active"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.map {
                SubagentRow(
                    subagentId = it.str("subagent_id"),
                    goal = it.str("goal"),
                    model = it.str("model"),
                    depth = it.str("depth").toIntOrNull() ?: 0,
                    toolCount = it.str("tool_count").toIntOrNull() ?: 0,
                    status = it.str("status"),
                )
            } ?: emptyList()
        return DelegationStatus(
            active = rows,
            paused = result.bool("paused") ?: false,
            maxSpawnDepth = result.str("max_spawn_depth").toIntOrNull() ?: 0,
            maxConcurrentChildren = result.str("max_concurrent_children").toIntOrNull() ?: 0,
        )
    }

    /** Returns the new paused state. */
    override suspend fun setDelegationPaused(paused: Boolean): Boolean {
        val result = gatewayClient.request(
            GatewayMethods.DELEGATION_PAUSE,
            buildJsonObject { put("paused", paused) }.toElementMap(),
        ) as? JsonObject
        return result?.bool("paused") ?: paused
    }

    // ── One chat's sub-agents (inspect, steer, stop) ───────────────────────

    override suspend fun subagents(sessionId: String): List<LiveSubagent> {
        val result = gatewayClient.request(
            GatewayMethods.SUBAGENT_LIST,
            buildJsonObject { put("session_id", sessionId) }.toElementMap(),
        ) as? JsonObject ?: return emptyList()
        return (result["subagents"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map {
            LiveSubagent(
                subagentId = it.str("subagent_id"),
                goal = it.str("goal"),
                model = it.str("model"),
                status = it.str("status"),
                toolCount = it.str("tool_count").toIntOrNull() ?: 0,
                lastTool = it.str("last_tool"),
                acceptingSteer = it.bool("accepting_steer") ?: false,
                startedAt = it.str("started_at").toDoubleOrNull(),
            )
        }.filter { it.subagentId.isNotEmpty() }
    }

    override suspend fun subagentTail(sessionId: String, subagentId: String): SubagentTail {
        val result = gatewayClient.request(
            GatewayMethods.SUBAGENT_TAIL,
            buildJsonObject {
                put("session_id", sessionId)
                put("subagent_id", subagentId)
            }.toElementMap(),
        ) as? JsonObject ?: return SubagentTail(false, "", false)
        return SubagentTail(
            available = result.bool("available") ?: false,
            text = (result["text"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            truncated = result.bool("truncated") ?: false,
        )
    }

    override suspend fun steerSubagent(sessionId: String, subagentId: String, text: String): Boolean {
        val result = gatewayClient.request(
            GatewayMethods.SUBAGENT_STEER,
            buildJsonObject {
                put("session_id", sessionId)
                put("subagent_id", subagentId)
                put("text", text)
            }.toElementMap(),
        ) as? JsonObject
        return result?.str("status") == "queued"
    }

    override suspend fun interruptSubagent(sessionId: String, subagentId: String): Boolean {
        val result = gatewayClient.request(
            GatewayMethods.SUBAGENT_INTERRUPT,
            buildJsonObject {
                put("session_id", sessionId)
                put("subagent_id", subagentId)
            }.toElementMap(),
        ) as? JsonObject
        return result?.bool("found") ?: false
    }

    // ── Context window (breakdown + manual compression) ────────────────────

    /** What is filling this LIVE session's context window, largest first. */
    override suspend fun contextBreakdown(liveSessionId: String): ContextBreakdown {
        val result = gatewayClient.request(
            GatewayMethods.SESSION_CONTEXT_BREAKDOWN,
            buildJsonObject { put("session_id", liveSessionId) }.toElementMap(),
        ) as? JsonObject ?: return ContextBreakdown(emptyList(), 0, 0, 0, "")
        val categories = (result["categories"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .map { ContextCategory(it.str("id"), it.str("label"), it.int("tokens")) }
            .sortedByDescending { it.tokens }
        return ContextBreakdown(
            categories = categories,
            used = result.int("context_used"),
            max = result.int("context_max"),
            percent = result.int("context_percent"),
            model = result.str("model"),
        )
    }

    /**
     * Compress a LIVE session's history. [focusTopic] tells the summarizer what
     * to preserve. The server refuses with 4009 while a turn is running, so the
     * caller has to interrupt first.
     */
    override suspend fun compressSession(liveSessionId: String, focusTopic: String): CompressionResult {
        val result = gatewayClient.request(
            GatewayMethods.SESSION_COMPRESS,
            buildJsonObject {
                put("session_id", liveSessionId)
                if (focusTopic.isNotBlank()) put("focus_topic", focusTopic.trim())
            }.toElementMap(),
        ) as? JsonObject ?: return CompressionResult("unknown", 0, 0, 0, "")
        // The lock-held shape carries no status field, only compressed=false.
        val status = result.str("status").ifBlank {
            if (result.bool("lock_held") == true) "busy" else "unknown"
        }
        return CompressionResult(
            status = status,
            beforeTokens = result.int("before_tokens"),
            afterTokens = result.int("after_tokens"),
            removedMessages = result.int("removed"),
            message = result.str("message"),
        )
    }

    // ── Rollback / undo (git-checkpoint diff + restore) ────────────────────

    /** Checkpoints for a LIVE session's cwd; empty when rollback tracking is off. */
    override suspend fun checkpoints(liveSessionId: String): List<Checkpoint> {
        val result = gatewayClient.request(
            GatewayMethods.ROLLBACK_LIST,
            buildJsonObject { put("session_id", liveSessionId) }.toElementMap(),
        ) as? JsonObject ?: return emptyList()
        if (result.bool("enabled") != true) return emptyList()
        val rows = result["checkpoints"] as? JsonArray ?: return emptyList()
        return rows.mapNotNull { it as? JsonObject }.map {
            Checkpoint(it.str("hash"), it.str("timestamp"), it.str("message"))
        }
    }

    override suspend fun checkpointDiff(liveSessionId: String, hash: String): CheckpointDiff {
        val result = gatewayClient.request(
            GatewayMethods.ROLLBACK_DIFF,
            buildJsonObject {
                put("session_id", liveSessionId)
                put("hash", hash)
            }.toElementMap(),
        ) as? JsonObject ?: return CheckpointDiff("", "", null)
        return CheckpointDiff(result.str("stat"), result.str("diff"), result.str("rendered").ifBlank { null })
    }

    /** [filePath] null = full-session restore (rejected server-side mid-turn). */
    override suspend fun restoreCheckpoint(liveSessionId: String, hash: String, filePath: String?): RestoreResult {
        val result = gatewayClient.request(
            GatewayMethods.ROLLBACK_RESTORE,
            buildJsonObject {
                put("session_id", liveSessionId)
                put("hash", hash)
                filePath?.let { put("file_path", it) }
            }.toElementMap(),
        ) as? JsonObject ?: return RestoreResult(false, 0)
        return RestoreResult(
            result.bool("success") ?: false,
            result.str("history_removed").toIntOrNull() ?: 0,
        )
    }

    /** Pops the last user+assistant/tool turn from a LIVE session. Returns count removed. */
    override suspend fun undoLastTurn(liveSessionId: String): Int {
        val result = gatewayClient.request(
            GatewayMethods.SESSION_UNDO,
            buildJsonObject { put("session_id", liveSessionId) }.toElementMap(),
        ) as? JsonObject ?: return 0
        return result.str("removed").toIntOrNull() ?: 0
    }

    // ── helpers ────────────────────────────────────────────────────────────

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull ?: ""

    private fun JsonObject.int(key: String): Int =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toInt() ?: 0

    private fun JsonObject.toElementMap(): Map<String, JsonElement> =
        entries.associate { (k, v) -> k to v }
}
