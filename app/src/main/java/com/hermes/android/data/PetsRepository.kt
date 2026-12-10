package com.hermes.android.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.hermes.android.domain.avatar.HermesPets
import com.hermes.android.domain.avatar.PetDraft
import com.hermes.android.domain.avatar.PetGalleryEntry
import com.hermes.android.domain.avatar.PetGallerySnapshot
import com.hermes.android.domain.avatar.PetGenProvider
import com.hermes.android.domain.avatar.PetGenStatus
import com.hermes.android.domain.avatar.PetHatchOutcome
import com.hermes.android.domain.avatar.PetSpriteLayout
import com.hermes.android.domain.avatar.PetSpriteSheet
import com.hermes.android.domain.avatar.PetStreamEvent
import com.hermes.android.domain.profiles.HermesProfiles
import com.hermes.android.gateway.ConnectionState
import com.hermes.android.gateway.GatewayClient
import com.hermes.android.gateway.GatewayEvent
import com.hermes.android.gateway.GatewayMethods
import android.util.Base64 as AndroidBase64
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Gateway-backed implementation of [HermesPets].
 *
 * Runtime coverage (Remote, Termux, Built-in Linux):
 * - Calls the JSON-RPC `pet.*` handlers in `tui_gateway/methods_session.py` directly over the
 *   active [GatewayClient] (WebSocket for Remote/Termux, stdio for Built-in Linux).
 * - Profile scoping is applied automatically by `ProfileScope` on every `pet.*` method.
 * - Older servers that predate `pet.*` fail open (`activeSprite = null`, `available = false`).
 */
@Singleton
class PetsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gatewayClient: GatewayClient,
    private val profiles: HermesProfiles,
) : HermesPets {

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, err ->
            Timber.w(err, "PetsRepository background error")
        }
    )
    private val thumbCache = ConcurrentHashMap<String, ByteArray>()

    private val _activeSprite = MutableStateFlow<PetSpriteSheet?>(null)
    override val activeSprite: StateFlow<PetSpriteSheet?> = _activeSprite.asStateFlow()

    private val _events = MutableSharedFlow<PetStreamEvent>(extraBufferCapacity = 16)
    override val events: SharedFlow<PetStreamEvent> = _events.asSharedFlow()

    init {
        scope.launch {
            gatewayClient.connectionState.collect { state ->
                if (state is ConnectionState.Connected) {
                    refreshActive(force = true)
                }
            }
        }
        scope.launch {
            profiles.active.collect {
                thumbCache.clear()
                _activeSprite.value = null
                if (gatewayClient.connectionState.value is ConnectionState.Connected) {
                    refreshActive(force = true)
                }
            }
        }
        scope.launch {
            gatewayClient.events.collect { ev ->
                when (ev) {
                    is GatewayEvent.PetChanged -> {
                        if (!ev.enabled) {
                            _activeSprite.value = null
                        } else {
                            val current = _activeSprite.value
                            val unchanged = current != null &&
                                current.slug == ev.slug &&
                                !ev.spritesheetRevision.isNullOrBlank() &&
                                current.revision == ev.spritesheetRevision
                            if (!unchanged) {
                                refreshActive(force = false)
                            }
                        }
                    }
                    is GatewayEvent.PetGenerateProgress -> {
                        val bytes = ev.dataUri?.let(::decodeDataUri)
                        _events.tryEmit(
                            PetStreamEvent.DraftArrived(
                                token = ev.token,
                                count = ev.count,
                                index = ev.index,
                                imageBytes = bytes,
                            )
                        )
                    }
                    is GatewayEvent.PetHatchProgress -> {
                        _events.tryEmit(
                            PetStreamEvent.HatchProgress(
                                event = ev.event,
                                detail = ev.detail,
                                state = ev.state,
                                done = ev.done,
                                total = ev.total,
                            )
                        )
                    }
                    else -> Unit
                }
            }
        }
    }

    override suspend fun refreshActive(force: Boolean): PetSpriteSheet? {
        return runCatching {
            val held = if (force) null else _activeSprite.value
            val params = buildMap<String, JsonElement> {
                val rev = held?.revision
                if (!rev.isNullOrBlank()) put("knownRevision", JsonPrimitive(rev))
            }
            val result = gatewayClient.request(
                method = GatewayMethods.PET_INFO,
                params = params,
                timeoutMs = 30_000L,
                trackSession = false,
            ) as? JsonObject ?: return null

            val enabled = result.bool("enabled")
            if (!enabled) {
                _activeSprite.value = null
                return null
            }
            if (result.bool("spritesheetUnchanged") && held != null) {
                return held
            }
            val parsed = parseSpritePayload(result)
            _activeSprite.value = parsed
            parsed
        }.onFailure {
            Timber.d(it, "pet.info refresh skipped")
        }.getOrNull()
    }

    override suspend fun gallery(localOnly: Boolean): Result<PetGallerySnapshot> = runCatching {
        val params = if (localOnly) mapOf("localOnly" to JsonPrimitive(true)) else emptyMap()
        val result = gatewayClient.request(
            method = GatewayMethods.PET_GALLERY,
            params = params,
            timeoutMs = 30_000L,
            trackSession = false,
        ) as? JsonObject ?: throw IllegalStateException("pet.gallery: invalid response")

        val enabled = result.bool("enabled")
        val active = result.str("active")
        val list = (result["pets"] as? JsonArray).orEmpty().mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val slug = obj.str("slug")
            if (slug.isBlank()) return@mapNotNull null
            PetGalleryEntry(
                slug = slug,
                displayName = obj.str("displayName").ifBlank { slug },
                installed = obj.bool("installed"),
                spritesheetUrl = obj.str("spritesheetUrl"),
                curated = obj.bool("curated"),
                generated = obj.bool("generated"),
            )
        }
        PetGallerySnapshot(enabled = enabled, activeSlug = active, pets = list)
    }

    override suspend fun thumb(slug: String, url: String): ByteArray? {
        thumbCache[slug]?.let { return it }
        return runCatching {
            val params = buildMap<String, JsonElement> {
                put("slug", JsonPrimitive(slug))
                if (url.isNotBlank()) put("url", JsonPrimitive(url))
            }
            val result = gatewayClient.request(
                method = GatewayMethods.PET_THUMB,
                params = params,
                timeoutMs = 30_000L,
                trackSession = false,
            ) as? JsonObject ?: return null
            if (!result.bool("ok")) return null
            val bytes = decodeDataUri(result.str("dataUri")) ?: return null
            thumbCache[slug] = bytes
            bytes
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Timber.d(it, "pet.thumb failed for $slug")
        }.getOrNull()
    }

    override suspend fun select(slug: String): Result<Unit> = runCatching {
        val result = gatewayClient.request(
            method = GatewayMethods.PET_SELECT,
            params = mapOf("slug" to JsonPrimitive(slug)),
            timeoutMs = 60_000L,
            trackSession = false,
        ) as? JsonObject ?: throw IllegalStateException("pet.select: invalid response")
        if (!result.bool("ok")) throw IllegalStateException("pet.select failed")
        refreshActive(force = true)
    }

    override suspend fun disable(): Result<Unit> = runCatching {
        gatewayClient.request(
            method = GatewayMethods.PET_DISABLE,
            params = emptyMap(),
            timeoutMs = 30_000L,
            trackSession = false,
        )
        _activeSprite.value = null
    }

    override suspend fun remove(slug: String): Result<Unit> = runCatching {
        val result = gatewayClient.request(
            method = GatewayMethods.PET_REMOVE,
            params = mapOf("slug" to JsonPrimitive(slug)),
            timeoutMs = 30_000L,
            trackSession = false,
        ) as? JsonObject ?: throw IllegalStateException("pet.remove: invalid response")
        if (!result.bool("ok")) throw IllegalStateException("pet.remove failed")
        thumbCache.remove(slug)
        if (_activeSprite.value?.slug == slug) {
            _activeSprite.value = null
        }
    }

    override suspend fun generateStatus(): PetGenStatus {
        return runCatching {
            val result = gatewayClient.request(
                method = GatewayMethods.PET_GENERATE_STATUS,
                params = emptyMap(),
                timeoutMs = 20_000L,
                trackSession = false,
            ) as? JsonObject ?: return PetGenStatus(false, emptyList())
            val available = result.bool("available")
            val providers = (result["providers"] as? JsonArray).orEmpty().mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val name = obj.str("name")
                if (name.isBlank()) return@mapNotNull null
                PetGenProvider(
                    name = name,
                    label = obj.str("label").ifBlank { name },
                    isDefault = obj.bool("default"),
                )
            }
            PetGenStatus(available = available, providers = providers)
        }.onFailure {
            Timber.d(it, "pet.generate.status unavailable")
        }.getOrDefault(PetGenStatus(false, emptyList()))
    }

    override suspend fun generateDrafts(
        prompt: String,
        referenceImageUri: Uri?,
        count: Int,
        style: String,
        provider: String?,
    ): Result<Pair<String, List<PetDraft>>> = runCatching {
        val refDataUrl = referenceImageUri?.let { uri ->
            withContext(Dispatchers.IO) { encodeReferenceDataUrl(uri) }
        }
        val params = buildMap<String, JsonElement> {
            val trimmed = prompt.trim()
            if (trimmed.isNotEmpty()) put("prompt", JsonPrimitive(trimmed))
            if (!refDataUrl.isNullOrBlank()) put("referenceImage", JsonPrimitive(refDataUrl))
            put("count", JsonPrimitive(count.coerceIn(1, 4)))
            if (style.isNotBlank()) put("style", JsonPrimitive(style))
            if (!provider.isNullOrBlank()) put("provider", JsonPrimitive(provider))
        }
        val result = gatewayClient.request(
            method = GatewayMethods.PET_GENERATE,
            params = params,
            timeoutMs = GENERATE_TIMEOUT_MS,
            trackSession = false,
        ) as? JsonObject ?: throw IllegalStateException("pet.generate: invalid response")
        if (!result.bool("ok")) throw IllegalStateException("pet.generate failed")
        val token = result.str("token")
        val drafts = (result["drafts"] as? JsonArray).orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val idx = obj.int("index") ?: return@mapNotNull null
            val bytes = decodeDataUri(obj.str("dataUri")) ?: return@mapNotNull null
            PetDraft(index = idx, imageBytes = bytes)
        }.sortedBy { it.index }
        token to drafts
    }

    override suspend fun hatch(
        token: String,
        index: Int,
        name: String,
        prompt: String,
        style: String,
        provider: String?,
        cancelToken: String?,
    ): Result<PetHatchOutcome> = runCatching {
        val params = buildMap<String, JsonElement> {
            put("token", JsonPrimitive(token))
            put("index", JsonPrimitive(index))
            put("name", JsonPrimitive(name.trim().ifEmpty { "Companion" }))
            if (!cancelToken.isNullOrBlank()) put("cancelToken", JsonPrimitive(cancelToken))
            if (prompt.isNotBlank()) put("prompt", JsonPrimitive(prompt.trim()))
            if (style.isNotBlank()) put("style", JsonPrimitive(style))
            if (!provider.isNullOrBlank()) put("provider", JsonPrimitive(provider))
        }
        val result = gatewayClient.request(
            method = GatewayMethods.PET_HATCH,
            params = params,
            timeoutMs = HATCH_TIMEOUT_MS,
            trackSession = false,
        ) as? JsonObject ?: throw IllegalStateException("pet.hatch: invalid response")
        if (!result.bool("ok")) throw IllegalStateException("pet.hatch failed")
        val slug = result.str("slug")
        val displayName = result.str("displayName").ifBlank { name }
        val warnings = (result["warnings"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val petObj = result["pet"] as? JsonObject
        val sheet = petObj?.let(::parseSpritePayload)
        PetHatchOutcome(slug = slug, displayName = displayName, warnings = warnings, sheet = sheet)
    }

    override suspend fun cancel(token: String) {
        if (token.isBlank()) return
        runCatching {
            gatewayClient.request(
                method = GatewayMethods.PET_CANCEL,
                params = mapOf("token" to JsonPrimitive(token)),
                timeoutMs = 15_000L,
                trackSession = false,
            )
        }.onFailure { Timber.d(it, "pet.cancel ignored") }
    }

    // ── Parsing & encoding helpers ──────────────────────────────────────

    private fun parseSpritePayload(obj: JsonObject): PetSpriteSheet? {
        val b64 = obj.str("spritesheetBase64")
        if (b64.isBlank()) return null
        val bytes = decodeDataUri(b64) ?: return null
        val slug = obj.str("slug")
        val displayName = obj.str("displayName").ifBlank { slug }
        val revision = obj.str("spritesheetRevision")
        val frameW = obj.int("frameW") ?: PetSpriteLayout.DEFAULT_FRAME_W
        val frameH = obj.int("frameH") ?: PetSpriteLayout.DEFAULT_FRAME_H
        val framesPerState = obj.int("framesPerState") ?: PetSpriteLayout.DEFAULT_FRAMES
        val loopMs = obj.int("loopMs") ?: PetSpriteLayout.DEFAULT_LOOP_MS
        val framesByState = parseIntMap(obj["framesByState"] as? JsonObject)
        val framesByRow = parseIntMap(obj["framesByRow"] as? JsonObject)
        val stateRows = (obj["stateRows"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .ifEmpty { PetSpriteLayout.DEFAULT_STATE_ROWS }
        return PetSpriteSheet(
            slug = slug,
            displayName = displayName,
            revision = revision,
            spritesheetBytes = bytes,
            frameW = frameW,
            frameH = frameH,
            framesPerState = framesPerState,
            framesByState = framesByState,
            framesByRow = framesByRow,
            loopMs = loopMs,
            stateRows = stateRows,
        )
    }

    private fun parseIntMap(obj: JsonObject?): Map<String, Int> {
        if (obj == null) return emptyMap()
        return buildMap {
            for ((k, v) in obj) {
                val n = (v as? JsonPrimitive)?.intOrNull
                if (n != null) put(k, n)
            }
        }
    }

    private fun encodeReferenceDataUrl(uri: Uri): String {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > REF_IMAGE_MAX_SIDE) {
                val scale = REF_IMAGE_MAX_SIDE.toFloat() / longest.toFloat()
                decoder.setTargetSize(
                    (info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1),
                )
            }
        }
        try {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) {
                throw IllegalStateException("Could not encode reference image")
            }
            return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(out.toByteArray())
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeDataUri(raw: String): ByteArray? {
        if (raw.isBlank()) return null
        val payload = if ("base64," in raw) raw.substringAfter("base64,") else raw
        if (payload.isBlank()) return null
        return runCatching { AndroidBase64.decode(payload, AndroidBase64.DEFAULT) }
            .recoverCatching { Base64.getMimeDecoder().decode(payload) }
            .getOrNull()
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull ?: ""

    private fun JsonObject.bool(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    companion object {
        private const val REF_IMAGE_MAX_SIDE = 1024
        private const val GENERATE_TIMEOUT_MS = 420_000L
        private const val HATCH_TIMEOUT_MS = 1_800_000L
    }
}
