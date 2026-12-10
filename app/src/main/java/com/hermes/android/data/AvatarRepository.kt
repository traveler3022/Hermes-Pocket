package com.hermes.android.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.hermes.android.R
import com.hermes.android.domain.avatar.AgentAvatarStore
import com.hermes.android.domain.avatar.AgentMood
import com.hermes.android.domain.avatar.AvatarClip
import com.hermes.android.domain.avatar.AvatarExportResult
import com.hermes.android.domain.avatar.AvatarPreset
import com.hermes.android.domain.avatar.AvatarSize
import com.hermes.android.domain.avatar.OwnClipImportResult
import com.hermes.android.domain.avatar.OwnClipProbe
import com.hermes.android.domain.avatar.OwnClipRefusal
import com.hermes.android.domain.avatar.OwnClipRules
import com.hermes.android.domain.avatar.PendingOwnClip
import com.hermes.android.domain.avatar.ProfileAvatarState
import com.hermes.android.domain.profiles.HermesProfiles
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local per-profile avatar store backed by `filesDir/avatars/<profile>/`.
 *
 * Runtime coverage (Remote, Termux, Built-in Linux):
 * - Local files, presets, motion clips, OwnClip and AvatarSize work identically across all three
 *   runtimes because they live entirely on-device.
 * - Base-image sync calls [HermesProfiles.setAvatar] (`profiles.set_asset` in
 *   `tui_gateway/methods_profiles.py`) as best-effort so desktop and group views reflect the
 *   chosen face without blocking offline or single-runtime use.
 */
@Singleton
class AvatarRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val profiles: HermesProfiles,
) : AgentAvatarStore {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val rootDir: File = File(context.filesDir, "avatars").apply { mkdirs() }

    private val _activeProfile = MutableStateFlow(sanitizeKey(profiles.active.value))
    override val activeProfile: StateFlow<String> = _activeProfile.asStateFlow()

    private val _avatarSize = MutableStateFlow(
        AvatarSize.byId(prefs.getString(KEY_AVATAR_SIZE, AvatarSize.DEFAULT_ID))
    )
    override val avatarSize: StateFlow<AvatarSize> = _avatarSize.asStateFlow()

    private val _state = MutableStateFlow(ProfileAvatarState(profileKey = _activeProfile.value))
    override val state: StateFlow<ProfileAvatarState> = _state.asStateFlow()

    init {
        runCatching {
            val dir = profileDir(_activeProfile.value)
            cleanPendingFiles(dir)
            _state.value = readProfileState(_activeProfile.value)
        }.onFailure { Timber.w(it, "AvatarRepository initial load failed") }
    }

    override fun setActiveProfile(profileName: String?) {
        val key = sanitizeKey(profileName)
        if (key == _activeProfile.value) return
        _activeProfile.value = key
        runCatching {
            val dir = profileDir(key)
            cleanPendingFiles(dir)
            _state.value = readProfileState(key)
        }.onFailure { Timber.w(it, "AvatarRepository profile switch failed") }
    }

    override fun setAvatarSize(size: AvatarSize) {
        if (_avatarSize.value == size) return
        _avatarSize.value = size
        prefs.edit().putString(KEY_AVATAR_SIZE, size.id).apply()
    }

    override suspend fun selectPreset(preset: AvatarPreset, serverProfileName: String?) {
        val key = _activeProfile.value
        withContext(Dispatchers.IO) {
            val dir = profileDir(key)
            baseFile(dir).delete()
            writeMeta(dir, preset = preset)
            publishState(key)
            syncPresetToServer(preset, serverProfileName ?: key)
        }
    }

    override suspend fun adoptPhoto(uri: Uri, serverProfileName: String?): Result<Unit> =
        withContext(Dispatchers.IO) {
            val key = _activeProfile.value
            runCatching {
                val bitmap = decodeScaledBitmap(uri)
                try {
                    val dir = profileDir(key)
                    writeBitmapAtomic(baseFile(dir), bitmap)
                    writeMeta(dir, preset = null)
                    publishState(key)
                } finally {
                    bitmap.recycle()
                }
                syncFileToServer(baseFile(profileDir(key)), serverProfileName ?: key)
            }
        }

    override suspend fun importOwnClip(uri: Uri): OwnClipImportResult =
        withContext(Dispatchers.IO) {
            val probe = probeClip(uri)
            OwnClipRules.check(probe)?.let { refusal ->
                return@withContext OwnClipImportResult.Refused(refusal, probe)
            }
            val dir = profileDir(_activeProfile.value)
            val dst = pendingClipFile(dir)
            val posterDst = pendingPosterFile(dir)
            try {
                dst.delete()
                posterDst.delete()
                val input = context.contentResolver.openInputStream(uri)
                    ?: return@withContext OwnClipImportResult.Failed("cannot open")
                val copied = input.use { copyBounded(it, dst, OwnClipRules.MAX_BYTES) }
                    ?: return@withContext OwnClipImportResult.Refused(
                        OwnClipRefusal.TOO_LARGE,
                        probe.copy(bytes = null),
                    )
                val poster = extractFirstFrame(dst)
                val posterPath = if (poster != null) {
                    try {
                        writeBitmapAtomic(posterDst, poster)
                        posterDst.path
                    } finally {
                        poster.recycle()
                    }
                } else {
                    null
                }
                OwnClipImportResult.Ready(
                    PendingOwnClip(
                        filePath = dst.path,
                        posterPath = posterPath,
                        durationMs = probe.durationMs ?: 0L,
                        bytes = copied,
                    )
                )
            } catch (e: Exception) {
                Timber.w(e, "OwnClip import failed")
                dst.delete()
                posterDst.delete()
                OwnClipImportResult.Failed(e.message ?: "cannot read")
            }
        }

    override suspend fun adoptOwnClip(pending: PendingOwnClip, mood: AgentMood?) {
        val key = _activeProfile.value
        withContext(Dispatchers.IO) {
            val dir = profileDir(key)
            val src = File(pending.filePath)
            val target = if (mood == null) ownClipFile(dir) else ownMoodClipFile(dir, mood)
            if (src.exists()) {
                moveOrCopy(src, target)
            }
            val posterTarget = if (mood == null) ownPosterFile(dir) else ownMoodPosterFile(dir, mood)
            val pendingPoster = pending.posterPath?.let(::File)
            if (pendingPoster != null && pendingPoster.exists()) {
                moveOrCopy(pendingPoster, posterTarget)
            } else {
                posterTarget.delete()
            }
            publishState(key)
        }
    }

    override fun discardOwnClip(pending: PendingOwnClip) {
        runCatching { File(pending.filePath).delete() }
        pending.posterPath?.let { path -> runCatching { File(path).delete() } }
    }

    override suspend fun clearOwnClip(mood: AgentMood?) {
        val key = _activeProfile.value
        withContext(Dispatchers.IO) {
            val dir = profileDir(key)
            if (mood == null) {
                ownClipFile(dir).delete()
                ownPosterFile(dir).delete()
                AgentMood.entries.forEach { m ->
                    ownMoodClipFile(dir, m).delete()
                    ownMoodPosterFile(dir, m).delete()
                }
            } else {
                ownMoodClipFile(dir, mood).delete()
                ownMoodPosterFile(dir, mood).delete()
            }
            cleanPendingFiles(dir)
            publishState(key)
        }
    }

    override suspend fun resetToDefault(serverProfileName: String?) {
        val key = _activeProfile.value
        withContext(Dispatchers.IO) {
            val dir = profileDir(key)
            baseFile(dir).delete()
            writeMeta(dir, preset = null, preferBuiltIn = true)
            publishState(key)
            runCatching {
                profiles.setAvatar(serverProfileName ?: key, null)
            }.onFailure { Timber.d(it, "Profile avatar clear sync skipped") }
        }
    }

    override suspend fun exportToGallery(): AvatarExportResult? =
        withContext(Dispatchers.IO) {
            val dir = profileDir(_activeProfile.value)
            val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
            val items = collectExportItems(dir, stamp)
            if (items.isEmpty()) return@withContext null
            var pictures = 0
            var clips = 0
            for (item in items) {
                val ok = runCatching { saveToMediaStore(item) }
                    .onFailure { Timber.w(it, "Avatar export failed for ${item.name}") }
                    .getOrDefault(false)
                if (ok) {
                    if (item.video) clips++ else pictures++
                }
            }
            AvatarExportResult(pictures = pictures, clips = clips)
        }

    // ── Internal helpers ────────────────────────────────────────────────

    private fun sanitizeKey(profileName: String?): String {
        val cleaned = profileName.orEmpty().trim().replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return cleaned.ifEmpty { ProfileAvatarState.DEFAULT_PROFILE_KEY }
    }

    private fun profileDir(key: String): File = File(rootDir, key).apply { mkdirs() }
    private fun baseFile(dir: File): File = File(dir, "base.png")
    private fun metaFile(dir: File): File = File(dir, "meta.json")
    private fun ownClipFile(dir: File): File = File(dir, "own-clip.mp4")
    private fun ownPosterFile(dir: File): File = File(dir, "own-clip.png")
    private fun ownMoodClipFile(dir: File, mood: AgentMood): File =
        File(dir, "own-clip-${mood.name.lowercase(Locale.US)}.mp4")
    private fun ownMoodPosterFile(dir: File, mood: AgentMood): File =
        File(dir, "own-clip-${mood.name.lowercase(Locale.US)}.png")
    private fun pendingClipFile(dir: File): File = File(dir, "own-clip.pending.mp4")
    private fun pendingPosterFile(dir: File): File = File(dir, "own-clip.pending.png")

    private fun cleanPendingFiles(dir: File) {
        pendingClipFile(dir).delete()
        pendingPosterFile(dir).delete()
    }

    private fun publishState(key: String) {
        if (key == _activeProfile.value) {
            _state.value = readProfileState(key)
        }
    }

    private fun readProfileState(key: String): ProfileAvatarState {
        val dir = profileDir(key)
        val meta = runCatching {
            val f = metaFile(dir)
            if (f.isFile) JSONObject(f.readText()) else null
        }.getOrNull()
        val preset = AvatarPreset.byId(meta?.optString("preset")?.takeIf { it.isNotBlank() })
        val preferBuiltIn = meta?.optBoolean("prefer_built_in", false) == true
        val base = baseFile(dir).takeIf { it.isFile && it.length() > 0L }
        val own = ownClipFile(dir).takeIf { it.isFile && it.length() > 0L }
            ?.let { AvatarClip(it.path, it.lastModified()) }
        val ownPoster = if (own != null) {
            ownPosterFile(dir).takeIf { it.isFile && it.length() > 0L }?.path
        } else null
        val moodClips = buildMap {
            for (mood in AgentMood.entries) {
                val f = ownMoodClipFile(dir, mood)
                if (f.isFile && f.length() > 0L) {
                    put(mood, AvatarClip(f.path, f.lastModified()))
                }
            }
        }
        val moodPosters = buildMap {
            for (mood in moodClips.keys) {
                val f = ownMoodPosterFile(dir, mood)
                if (f.isFile && f.length() > 0L) {
                    put(mood, f.path)
                }
            }
        }
        return ProfileAvatarState(
            profileKey = key,
            preset = if (base == null) preset else null,
            customBasePath = base?.path,
            customBaseModified = base?.lastModified() ?: 0L,
            ownClip = own,
            ownPosterPath = ownPoster,
            ownMoodClips = moodClips,
            ownMoodPosterPaths = moodPosters,
            preferBuiltIn = preferBuiltIn,
            updatedAt = System.currentTimeMillis(),
        )
    }

    private fun writeMeta(dir: File, preset: AvatarPreset?, preferBuiltIn: Boolean = false) {
        val json = JSONObject().apply {
            if (preset != null) put("preset", preset.id)
            if (preferBuiltIn) put("prefer_built_in", true)
            put("updated", System.currentTimeMillis())
        }
        val tmp = File(dir, "meta.json.tmp")
        tmp.writeText(json.toString())
        moveOrCopy(tmp, metaFile(dir))
    }

    private fun decodeScaledBitmap(uri: Uri): Bitmap {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > STORED_PX) {
                val scale = STORED_PX.toFloat() / longest.toFloat()
                decoder.setTargetSize(
                    (info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1),
                )
            }
        }
    }

    private fun writeBitmapAtomic(file: File, bitmap: Bitmap) {
        val scaled = if (bitmap.width > STORED_PX || bitmap.height > STORED_PX) {
            val s = STORED_PX.toFloat() / maxOf(bitmap.width, bitmap.height)
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * s).toInt().coerceAtLeast(1),
                (bitmap.height * s).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            moveOrCopy(tmp, file)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    private fun moveOrCopy(src: File, dst: File) {
        if (!src.renameTo(dst)) {
            dst.delete()
            if (!src.renameTo(dst)) {
                src.copyTo(dst, overwrite = true)
                src.delete()
            }
        }
    }

    private suspend fun syncPresetToServer(preset: AvatarPreset, profileName: String) {
        val resId = when (preset) {
            AvatarPreset.FOXY -> R.drawable.avatar_foxy_idle
            AvatarPreset.ROBO -> R.drawable.avatar_robo_idle
            AvatarPreset.SKY -> R.drawable.avatar_sky_idle
            AvatarPreset.MOSS_COURIER -> R.drawable.avatar_preset_moss_courier_idle
            AvatarPreset.TIDE_TINKER -> R.drawable.avatar_preset_tide_tinker_idle
            AvatarPreset.DUSK_MOTH -> R.drawable.avatar_preset_dusk_moth_idle
            AvatarPreset.COPPER_ACORN -> R.drawable.avatar_preset_copper_acorn_idle
        }
        val tmp = File(context.cacheDir, "avatar-sync-${preset.id}.png")
        runCatching {
            val bmp = BitmapFactory.decodeResource(context.resources, resId) ?: return
            try {
                writeBitmapAtomic(tmp, bmp)
            } finally {
                bmp.recycle()
            }
            profiles.setAvatar(profileName, Uri.fromFile(tmp))
        }.onFailure { Timber.d(it, "Preset avatar server sync skipped") }
        tmp.delete()
    }

    private suspend fun syncFileToServer(file: File, profileName: String) {
        if (!file.isFile) return
        runCatching {
            profiles.setAvatar(profileName, Uri.fromFile(file))
        }.onFailure { Timber.d(it, "Custom avatar server sync skipped") }
    }

    private fun probeClip(uri: Uri): OwnClipProbe {
        val resolver = context.contentResolver
        var bytes: Long? = runCatching {
            resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()?.takeIf { it >= 0L }
        if (bytes == null) {
            bytes = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
                }
            }.getOrNull()
        }
        var container: String? = null
        var durationMs: Long? = null
        runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                container = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            } finally {
                runCatching { retriever.release() }
            }
        }.onFailure { Timber.d(it, "OwnClip metadata probe failed") }
        var codec: String? = null
        runCatching {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                for (i in 0 until extractor.trackCount) {
                    val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/")) {
                        codec = mime
                        break
                    }
                }
            } finally {
                runCatching { extractor.release() }
            }
        }.onFailure { Timber.d(it, "OwnClip track probe failed") }
        return OwnClipProbe(container, codec, durationMs, bytes)
    }

    private fun copyBounded(input: InputStream, dst: File, limit: Long): Long? {
        dst.parentFile?.let { parent ->
            if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("Cannot create avatar directory")
            }
        }
        var copied = 0L
        var over = false
        val buffer = ByteArray(64 * 1024)
        FileOutputStream(dst).use { out ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (copied + n > limit) {
                    over = true
                    break
                }
                out.write(buffer, 0, n)
                copied += n
            }
        }
        if (over) {
            dst.delete()
            return null
        }
        return copied
    }

    private fun extractFirstFrame(file: File): Bitmap? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } finally {
            runCatching { retriever.release() }
        }
    }.onFailure { Timber.d(it, "OwnClip first frame extraction failed") }.getOrNull()

    private data class ExportItem(val file: File, val name: String, val video: Boolean)

    private fun collectExportItems(dir: File, stamp: String): List<ExportItem> {
        val out = mutableListOf<ExportItem>()
        fun add(file: File, name: String, video: Boolean) {
            if (file.isFile && file.length() > 0L) out += ExportItem(file, "$stamp-$name", video)
        }
        add(baseFile(dir), "base.png", video = false)
        add(ownClipFile(dir), "own-clip.mp4", video = true)
        for (mood in AgentMood.entries) {
            val m = mood.name.lowercase(Locale.US)
            add(ownMoodClipFile(dir, mood), "own-clip-$m.mp4", video = true)
        }
        return out
    }

    private fun saveToMediaStore(item: ExportItem): Boolean {
        val mime = if (item.video) "video/mp4" else "image/png"
        val collection = if (item.video) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val folder = (if (item.video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) +
            "/" + EXPORT_ALBUM
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: return false
        try {
            resolver.openOutputStream(uri)?.use { out ->
                item.file.inputStream().use { it.copyTo(out) }
            } ?: return false
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return true
    }

    companion object {
        private const val PREFS_NAME = "hermes_avatar_prefs"
        private const val KEY_AVATAR_SIZE = "avatar_size"
        private const val STORED_PX = 512
        private const val EXPORT_ALBUM = "HermesPocket/avatar"
    }
}
