package com.hermes.android.domain.avatar

import android.net.Uri
import kotlinx.coroutines.flow.StateFlow

/**
 * The agent's live mood, driving both the header disc and the studio preview.
 * Supports 7 active states plus error, with smart shared-clip fallback
 * (connecting/waking -> idle; making/waiting -> working) when a state has no
 * dedicated clip of its own.
 */
enum class AgentMood {
    IDLE,
    WAKING,
    CONNECTING,
    WORKING,
    MAKING,
    WAITING,
    HAPPY,
    ERROR;

    /** Shared clip fallback mood when this state has no dedicated custom clip. */
    val sharedClipFallback: AgentMood?
        get() = when (this) {
            WAKING, CONNECTING -> IDLE
            MAKING, WAITING -> WORKING
            else -> null
        }
}

/**
 * Header disc size — Settings -> Appearance -> Avatar size.
 * Kept as a global display preference, separate from each profile's chosen face.
 */
enum class AvatarSize(val id: String, val discDp: Int?) {
    SMALL("s", 44),
    MEDIUM("m", 56),
    LARGE("l", 66),
    EXTRA_LARGE("xl", 76),
    HIDDEN("hidden", null);

    val shown: Boolean get() = discDp != null

    companion object {
        const val DEFAULT_ID = "xl"
        val DEFAULT: AvatarSize = EXTRA_LARGE

        fun byId(id: String?): AvatarSize = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

/** Bundled animated character packs shipped with Hermes Pocket. */
enum class AvatarPreset(val id: String) {
    ROBO("robo"),
    FOXY("foxy"),
    SKY("sky"),
    BLUDRAGON("bludragon");

    companion object {
        val DEFAULT: AvatarPreset = ROBO

        fun byId(id: String?): AvatarPreset? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Which avatar source is actively rendered on the chat header and studio preview.
 * Switching source is explicit so switching between built-in packs, custom clips,
 * a gallery photo, and a Hermes Pet never gets stuck behind another layer.
 */
enum class AvatarSource(val id: String) {
    PRESET("preset"),
    PHOTO("photo"),
    CUSTOM_CLIP("custom_clip"),
    HERMES_PET("hermes_pet");

    companion object {
        fun byId(id: String?): AvatarSource? = entries.firstOrNull { it.id == id }
    }
}

/** A clip file on disk; [modified] distinguishes a replaced clip at the same path. */
data class AvatarClip(
    val path: String,
    val modified: Long,
) {
    val key: String get() = "$path:$modified"
}

/**
 * Resolved avatar state for the active Hermes profile.
 */
data class ProfileAvatarState(
    val profileKey: String = DEFAULT_PROFILE_KEY,
    val source: AvatarSource = AvatarSource.PRESET,
    val preset: AvatarPreset = AvatarPreset.DEFAULT,
    val customBasePath: String? = null,
    val customBaseModified: Long = 0L,
    val ownClip: AvatarClip? = null,
    val ownPosterPath: String? = null,
    val ownMoodClips: Map<AgentMood, AvatarClip> = emptyMap(),
    val ownMoodPosterPaths: Map<AgentMood, String> = emptyMap(),
    val updatedAt: Long = 0L,
) {
    val hasCustomClips: Boolean get() = ownClip != null || ownMoodClips.isNotEmpty()
    val hasExportableFiles: Boolean get() = customBasePath != null || hasCustomClips

    /** Resolves the own-clip for [mood], inheriting from its shared fallback mood before global [ownClip]. */
    fun resolveOwnMoodClip(mood: AgentMood): Pair<AvatarClip?, String?> {
        ownMoodClips[mood]?.let { return it to ownMoodPosterPaths[mood] }
        val fallback = mood.sharedClipFallback
        if (fallback != null) {
            ownMoodClips[fallback]?.let { return it to ownMoodPosterPaths[fallback] }
        }
        return null to null
    }

    companion object {
        const val DEFAULT_PROFILE_KEY = "default"
    }
}

/** Why a picked video clip was refused before touching disk. */
enum class OwnClipRefusal {
    FORMAT,
    TOO_LONG,
    TOO_LARGE,
}

/** Metadata inspected from a picked video clip. */
data class OwnClipProbe(
    val container: String?,
    val videoCodec: String?,
    val durationMs: Long?,
    val bytes: Long?,
)

/** A validated clip copied to a staging file, awaiting Use or Cancel in the preview sheet. */
data class PendingOwnClip(
    val filePath: String,
    val posterPath: String?,
    val durationMs: Long,
    val bytes: Long,
)

/** Outcome of validating and staging a picked video clip. */
sealed class OwnClipImportResult {
    data class Ready(val pending: PendingOwnClip) : OwnClipImportResult()
    data class Refused(val refusal: OwnClipRefusal, val probe: OwnClipProbe) : OwnClipImportResult()
    data class Failed(val message: String) : OwnClipImportResult()
}

/** Count of files copied to the phone's gallery by Save to gallery. */
data class AvatarExportResult(
    val pictures: Int,
    val clips: Int,
) {
    val total: Int get() = pictures + clips
}

/**
 * Decides whether a finished turn counts as a hard task worthy of the milestone (star)
 * celebration clip; ordinary turns settle straight back into [AgentMood.IDLE].
 */
object MilestoneRule {
    const val LONG_TURN_MS = 35_000L
    const val MAKING_TURN_MS = 15_000L
    const val HEAVY_TOOL_CALLS = 4
    const val MAKING_TOOL_CALLS = 2

    fun qualifies(
        durationMs: Long,
        toolCalls: Int,
        hadMaking: Boolean,
        hadSubagent: Boolean,
    ): Boolean = when {
        hadSubagent -> true
        durationMs >= LONG_TURN_MS -> true
        toolCalls >= HEAVY_TOOL_CALLS -> true
        hadMaking && (durationMs >= MAKING_TURN_MS || toolCalls >= MAKING_TOOL_CALLS) -> true
        else -> false
    }
}

/**
 * Pure clip validation rules (format, length, size), testable on the JVM.
 */
object OwnClipRules {
    const val MAX_SECONDS = 15
    const val MAX_BYTES = 30L * 1024L * 1024L
    const val H264 = "video/avc"
    val containers: Set<String> = setOf("video/mp4", "video/quicktime")

    fun check(probe: OwnClipProbe): OwnClipRefusal? {
        val codec = probe.videoCodec ?: return OwnClipRefusal.FORMAT
        val duration = probe.durationMs ?: return OwnClipRefusal.FORMAT
        if (codec != H264) return OwnClipRefusal.FORMAT
        if (probe.container != null && probe.container !in containers) return OwnClipRefusal.FORMAT
        if (duration >= (MAX_SECONDS + 1) * 1000L) return OwnClipRefusal.TOO_LONG
        if (probe.bytes != null && probe.bytes > MAX_BYTES) return OwnClipRefusal.TOO_LARGE
        return null
    }
}

/**
 * Per-profile local avatar storage, OwnClip import/preview, gallery export,
 * global header size preference, and non-blocking base-image sync with Hermes profiles.
 */
interface AgentAvatarStore {
    val activeProfile: StateFlow<String>
    val state: StateFlow<ProfileAvatarState>
    val avatarSize: StateFlow<AvatarSize>

    /** Switch the store to [profileName] (null = gateway's default profile). */
    fun setActiveProfile(profileName: String?)

    /** Update the global header disc size preference. */
    fun setAvatarSize(size: AvatarSize)

    /** Wear one of the bundled animated character packs immediately; syncs base image in background. */
    suspend fun selectPreset(preset: AvatarPreset, serverProfileName: String? = null)

    /** Wear a custom photo from the gallery immediately; syncs to Hermes in background. */
    suspend fun adoptPhoto(uri: Uri, serverProfileName: String? = null): Result<Unit>

    /** Switch active source to the user's saved custom clips (if any exist). */
    suspend fun activateCustomClips()

    /** Switch active source to the Hermes Pet spritesheet. */
    suspend fun activateHermesPet()

    /** Inspect and stage a user video clip for preview (never touches active files until [adoptOwnClip]). */
    suspend fun importOwnClip(uri: Uri): OwnClipImportResult

    /** Commit a staged clip globally ([mood] == null) or for a single [mood] and activate custom clips. */
    suspend fun adoptOwnClip(pending: PendingOwnClip, mood: AgentMood? = null)

    /** Delete staged files when the preview sheet is dismissed. */
    fun discardOwnClip(pending: PendingOwnClip)

    /** Remove the user's own clip globally ([mood] == null) or for a single [mood]. */
    suspend fun clearOwnClip(mood: AgentMood? = null)

    /** Reset the active profile back to the default animated pack (Foxy). */
    suspend fun resetToDefault(serverProfileName: String? = null)

    /** Copy the active profile's custom picture and own clips to the phone's gallery via MediaStore. */
    suspend fun exportToGallery(): AvatarExportResult?
}
