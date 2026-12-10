package com.hermes.android.domain.avatar

import android.net.Uri
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Active animated companion spritesheet delivered by the Hermes gateway (`pet.info`).
 */
data class PetSpriteSheet(
    val slug: String,
    val displayName: String,
    val revision: String,
    val spritesheetBytes: ByteArray,
    val frameW: Int,
    val frameH: Int,
    val framesPerState: Int,
    val framesByState: Map<String, Int>,
    val framesByRow: Map<String, Int>,
    val loopMs: Int,
    val stateRows: List<String>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PetSpriteSheet) return false
        return slug == other.slug &&
            revision == other.revision &&
            frameW == other.frameW &&
            frameH == other.frameH &&
            framesPerState == other.framesPerState &&
            loopMs == other.loopMs &&
            stateRows == other.stateRows
    }

    override fun hashCode(): Int = 31 * slug.hashCode() + revision.hashCode()
}

data class PetGalleryEntry(
    val slug: String,
    val displayName: String,
    val installed: Boolean,
    val spritesheetUrl: String,
    val curated: Boolean,
    val generated: Boolean,
)

data class PetGallerySnapshot(
    val enabled: Boolean,
    val activeSlug: String,
    val pets: List<PetGalleryEntry>,
)

data class PetGenProvider(
    val name: String,
    val label: String,
    val isDefault: Boolean,
)

data class PetGenStatus(
    val available: Boolean,
    val providers: List<PetGenProvider>,
)

data class PetDraft(
    val index: Int,
    val imageBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PetDraft) return false
        return index == other.index && imageBytes.contentEquals(other.imageBytes)
    }

    override fun hashCode(): Int = 31 * index + imageBytes.contentHashCode()
}

data class PetHatchOutcome(
    val slug: String,
    val displayName: String,
    val warnings: List<String>,
    val sheet: PetSpriteSheet?,
)

sealed class PetStreamEvent {
    data class DraftArrived(
        val token: String,
        val count: Int,
        val index: Int?,
        val imageBytes: ByteArray?,
    ) : PetStreamEvent()

    data class HatchProgress(
        val event: String,
        val detail: String?,
        val state: String?,
        val done: Int?,
        val total: Int?,
    ) : PetStreamEvent()
}

/**
 * Pure row & frame-count resolution mirroring Hermes Desktop's `pet-sprite.tsx`
 * so the Android avatar disc draws the exact same frames without blank-padding flicker.
 */
object PetSpriteLayout {
    const val DEFAULT_FRAME_W = 192
    const val DEFAULT_FRAME_H = 208
    const val DEFAULT_FRAMES = 6
    const val DEFAULT_LOOP_MS = 1100

    val DEFAULT_STATE_ROWS: List<String> = listOf(
        "idle",
        "running-right",
        "running-left",
        "waving",
        "jumping",
        "failed",
        "waiting",
        "running",
        "review",
    )

    private val STATE_ALIASES: Map<String, List<String>> = mapOf(
        "idle" to listOf("idle"),
        "wave" to listOf("wave", "waving"),
        "jump" to listOf("jump", "jumping"),
        "run" to listOf("run", "running", "running-right", "running-left"),
        "failed" to listOf("failed"),
        "review" to listOf("review"),
        "waiting" to listOf("waiting"),
    )

    fun stateKeyFor(mood: AgentMood): String = when (mood) {
        AgentMood.IDLE, AgentMood.WAKING, AgentMood.CONNECTING -> "idle"
        AgentMood.WORKING, AgentMood.MAKING -> "run"
        AgentMood.WAITING -> "waiting"
        AgentMood.HAPPY -> "wave"
        AgentMood.ERROR -> "failed"
    }

    /** Returns `(rowIndex, frameCount)` for [mood], falling back to `idle` if the row is empty. */
    fun resolveRowAndFrames(
        mood: AgentMood,
        stateRows: List<String>,
        framesPerState: Int,
        framesByState: Map<String, Int>,
        framesByRow: Map<String, Int>,
    ): Pair<Int, Int> {
        val rows = stateRows.ifEmpty { DEFAULT_STATE_ROWS }
        val fallbackFrames = framesPerState.coerceAtLeast(1)
        val stateKey = stateKeyFor(mood)

        fun rowFor(key: String): Int {
            val aliases = STATE_ALIASES[key] ?: listOf(key)
            for (alias in aliases) {
                val idx = rows.indexOf(alias)
                if (idx >= 0) return idx
            }
            return 0
        }

        val targetRowIdx = rowFor(stateKey)
        val rowName = rows.getOrNull(targetRowIdx)
        val count = (rowName?.let { framesByRow[it] } ?: framesByState[stateKey] ?: fallbackFrames)
        if (count > 0) {
            return targetRowIdx to count
        }
        val idleRow = rowFor("idle")
        val idleCount = (framesByState["idle"] ?: fallbackFrames).coerceAtLeast(1)
        return idleRow to idleCount
    }
}

/**
 * Bridge to the Hermes gateway's native animated companion RPC surface (`pet.*`).
 */
interface HermesPets {
    /** Active spritesheet for the current profile, or null when disabled/unavailable. */
    val activeSprite: StateFlow<PetSpriteSheet?>

    /** Real-time progress events for `pet.generate` and `pet.hatch`. */
    val events: SharedFlow<PetStreamEvent>

    /** Refresh `pet.info` for the active profile; skips base64 transfer when revision matches. */
    suspend fun refreshActive(force: Boolean = false): PetSpriteSheet?

    /** Load the gallery of installed and curated companions (`pet.gallery`). */
    suspend fun gallery(localOnly: Boolean = false): Result<PetGallerySnapshot>

    /** Fetch or return cached idle-frame PNG bytes for gallery item [slug] (`pet.thumb`). */
    suspend fun thumb(slug: String, url: String = ""): ByteArray?

    /** Activate a companion on the active Hermes profile (`pet.select`). */
    suspend fun select(slug: String): Result<Unit>

    /** Disable the Hermes companion on the active profile (`pet.disable`). */
    suspend fun disable(): Result<Unit>

    /** Uninstall a companion from the Hermes server (`pet.remove`). */
    suspend fun remove(slug: String): Result<Unit>

    /** Check whether a reference-capable image backend is configured on Hermes (`pet.generate.status`). */
    suspend fun generateStatus(): PetGenStatus

    /**
     * Generate up to 4 candidate looks from [prompt] and/or a user-picked [referenceImageUri]
     * (`pet.generate`). Drafts also stream live over [events].
     */
    suspend fun generateDrafts(
        prompt: String,
        referenceImageUri: Uri? = null,
        count: Int = 4,
        style: String = "auto",
        provider: String? = null,
    ): Result<Pair<String, List<PetDraft>>>

    /**
     * Turn a chosen draft (`token` + `index`) into a full multi-state animated spritesheet
     * (`pet.hatch`). Progress streams live over [events].
     */
    suspend fun hatch(
        token: String,
        index: Int,
        name: String,
        prompt: String = "",
        style: String = "auto",
        provider: String? = null,
        cancelToken: String? = null,
    ): Result<PetHatchOutcome>

    /** Cancel an in-flight `pet.generate` or `pet.hatch` run (`pet.cancel`). */
    suspend fun cancel(token: String)
}
