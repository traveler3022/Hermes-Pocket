package com.hermes.android.ui.viewmodel

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hermes.android.domain.avatar.AgentAvatarStore
import com.hermes.android.domain.avatar.AgentMood
import com.hermes.android.domain.avatar.AvatarExportResult
import com.hermes.android.domain.avatar.AvatarPreset
import com.hermes.android.domain.avatar.AvatarSize
import com.hermes.android.domain.avatar.HermesPets
import com.hermes.android.domain.avatar.OwnClipImportResult
import com.hermes.android.domain.avatar.OwnClipProbe
import com.hermes.android.domain.avatar.OwnClipRefusal
import com.hermes.android.domain.avatar.PendingOwnClip
import com.hermes.android.domain.avatar.PetDraft
import com.hermes.android.domain.avatar.PetGalleryEntry
import com.hermes.android.domain.avatar.PetGallerySnapshot
import com.hermes.android.domain.avatar.PetGenStatus
import com.hermes.android.domain.avatar.PetHatchOutcome
import com.hermes.android.domain.avatar.PetSpriteSheet
import com.hermes.android.domain.avatar.PetStreamEvent
import com.hermes.android.domain.avatar.ProfileAvatarState
import com.hermes.android.domain.profiles.HermesProfiles
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.UUID
import javax.inject.Inject

/**
 * Coordinates the live agent avatar state (local presets/photos/OwnClip + Hermes native
 * animated companion spritesheets via `pet.*`) for the active profile.
 */
@HiltViewModel
class AvatarViewModel @Inject constructor(
    private val store: AgentAvatarStore,
    private val pets: HermesPets,
    private val profiles: HermesProfiles,
) : ViewModel() {

    sealed class Event {
        data class ClipRefused(val refusal: OwnClipRefusal, val probe: OwnClipProbe) : Event()
        data object ClipUnreadable : Event()
        data object PhotoFailed : Event()
        data class Exported(val result: AvatarExportResult) : Event()
        data object ExportEmpty : Event()
        data class Message(val text: String) : Event()
    }

    data class PendingClipSelection(
        val pending: PendingOwnClip,
        val mood: AgentMood?,
    )

    enum class GenPhase {
        IDLE,
        GENERATING,
        CHOOSING,
        HATCHING,
        PREVIEW,
    }

    data class PetGenerationUiState(
        val phase: GenPhase = GenPhase.IDLE,
        val prompt: String = "",
        val petName: String = "",
        val referenceUri: Uri? = null,
        val selectedProvider: String = "",
        val token: String = "",
        val cancelToken: String = "",
        val drafts: List<PetDraft?> = List(4) { null },
        val selectedDraftIndex: Int? = null,
        val hatchState: String? = null,
        val hatchDone: Int = 0,
        val hatchTotal: Int = 0,
        val hatched: PetHatchOutcome? = null,
        val error: String? = null,
    )

    val state: StateFlow<ProfileAvatarState> = store.state
    val avatarSize: StateFlow<AvatarSize> = store.avatarSize
    val activePet: StateFlow<PetSpriteSheet?> = pets.activeSprite

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Dedicated spinner flag for OwnClip import/commit so preset/pet taps never pop a modal dialog. */
    private val _clipBusy = MutableStateFlow(false)
    val clipBusy: StateFlow<Boolean> = _clipBusy.asStateFlow()

    private val thumbLane = Semaphore(3)

    private val _pendingClip = MutableStateFlow<PendingClipSelection?>(null)
    val pendingClip: StateFlow<PendingClipSelection?> = _pendingClip.asStateFlow()

    private val _gallery = MutableStateFlow<PetGallerySnapshot?>(null)
    val gallery: StateFlow<PetGallerySnapshot?> = _gallery.asStateFlow()

    private val _galleryLoading = MutableStateFlow(false)
    val galleryLoading: StateFlow<Boolean> = _galleryLoading.asStateFlow()

    private val _thumbs = MutableStateFlow<Map<String, ByteArray>>(emptyMap())
    val thumbs: StateFlow<Map<String, ByteArray>> = _thumbs.asStateFlow()

    private val _genStatus = MutableStateFlow<PetGenStatus?>(null)
    val genStatus: StateFlow<PetGenStatus?> = _genStatus.asStateFlow()

    private val _gen = MutableStateFlow(PetGenerationUiState())
    val gen: StateFlow<PetGenerationUiState> = _gen.asStateFlow()

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 4)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private var activeGenJob: Job? = null

    init {
        viewModelScope.launch {
            profiles.active.collect { activeName ->
                store.setActiveProfile(activeName)
                _gallery.value = null
            }
        }
        viewModelScope.launch {
            pets.events.collect { ev ->
                when (ev) {
                    is PetStreamEvent.DraftArrived -> {
                        _gen.update { cur ->
                            if (cur.phase != GenPhase.GENERATING) return@update cur
                            val nextToken = ev.token.ifBlank { cur.token }
                            val idx = ev.index
                            val bytes = ev.imageBytes
                            val nextDrafts = if (idx != null && bytes != null && idx in cur.drafts.indices) {
                                cur.drafts.toMutableList().also { it[idx] = PetDraft(idx, bytes) }
                            } else {
                                cur.drafts
                            }
                            cur.copy(token = nextToken, drafts = nextDrafts)
                        }
                    }
                    is PetStreamEvent.HatchProgress -> {
                        _gen.update { cur ->
                            if (cur.phase != GenPhase.HATCHING) return@update cur
                            cur.copy(
                                hatchState = ev.state ?: ev.event,
                                hatchDone = ev.done ?: cur.hatchDone,
                                hatchTotal = ev.total ?: cur.hatchTotal,
                            )
                        }
                    }
                }
            }
        }
    }

    // ── Local avatar & size ─────────────────────────────────────────────

    fun setAvatarSize(size: AvatarSize) {
        store.setAvatarSize(size)
    }

    fun selectPreset(preset: AvatarPreset, serverProfileName: String? = null) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                if (pets.activeSprite.value != null) pets.disable()
                store.selectPreset(preset, serverProfileName)
            } finally {
                _busy.value = false
            }
        }
    }

    fun adoptPhoto(uri: Uri, serverProfileName: String? = null) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                if (pets.activeSprite.value != null) pets.disable()
                val res = store.adoptPhoto(uri, serverProfileName)
                if (res.isFailure) _events.tryEmit(Event.PhotoFailed)
            } finally {
                _busy.value = false
            }
        }
    }

    fun importOwnClip(uri: Uri, mood: AgentMood?) {
        if (_clipBusy.value) return
        viewModelScope.launch {
            _clipBusy.value = true
            try {
                when (val outcome = store.importOwnClip(uri)) {
                    is OwnClipImportResult.Ready -> _pendingClip.value = PendingClipSelection(outcome.pending, mood)
                    is OwnClipImportResult.Refused -> _events.tryEmit(Event.ClipRefused(outcome.refusal, outcome.probe))
                    is OwnClipImportResult.Failed -> _events.tryEmit(Event.ClipUnreadable)
                }
            } finally {
                _clipBusy.value = false
            }
        }
    }

    fun confirmOwnClip() {
        val current = _pendingClip.value ?: return
        if (_clipBusy.value) return
        viewModelScope.launch {
            _clipBusy.value = true
            try {
                store.adoptOwnClip(current.pending, current.mood)
                _pendingClip.value = null
            } finally {
                _clipBusy.value = false
            }
        }
    }

    fun cancelOwnClip() {
        val current = _pendingClip.value ?: return
        _pendingClip.value = null
        store.discardOwnClip(current.pending)
    }

    fun clearOwnClip(mood: AgentMood? = null) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                store.clearOwnClip(mood)
            } finally {
                _busy.value = false
            }
        }
    }

    fun resetToDefault(serverProfileName: String? = null) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                if (pets.activeSprite.value != null) pets.disable()
                store.resetToDefault(serverProfileName)
            } finally {
                _busy.value = false
            }
        }
    }

    fun exportToGallery() {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                val result = store.exportToGallery()
                if (result == null || result.total == 0) {
                    _events.tryEmit(Event.ExportEmpty)
                } else {
                    _events.tryEmit(Event.Exported(result))
                }
            } finally {
                _busy.value = false
            }
        }
    }

    // ── Hermes native animated companion (`pet.*`) ──────────────────────

    fun loadHermesPets(force: Boolean = false) {
        if (_galleryLoading.value && !force) return
        viewModelScope.launch {
            _galleryLoading.value = true
            try {
                _genStatus.value = pets.generateStatus()
                pets.gallery(localOnly = true).onSuccess { snap ->
                    _gallery.value = snap
                }
                pets.gallery(localOnly = false).onSuccess { snap ->
                    _gallery.value = snap
                }
            } finally {
                _galleryLoading.value = false
            }
        }
    }

    fun loadPetThumb(entry: PetGalleryEntry) {
        if (entry.slug in _thumbs.value) return
        viewModelScope.launch {
            val bytes = thumbLane.withPermit {
                if (entry.slug in _thumbs.value) return@withPermit null
                pets.thumb(entry.slug, entry.spritesheetUrl)
            } ?: return@launch
            _thumbs.update { it + (entry.slug to bytes) }
        }
    }

    fun selectHermesPet(slug: String) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                val res = pets.select(slug)
                res.onSuccess {
                    _gallery.update { it?.copy(enabled = true, activeSlug = slug) }
                }.onFailure { err ->
                    _events.tryEmit(Event.Message(err.message ?: "Could not activate companion"))
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun removeHermesPet(slug: String) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                pets.remove(slug).onSuccess {
                    loadHermesPets(force = true)
                }.onFailure { err ->
                    _events.tryEmit(Event.Message(err.message ?: "Could not remove companion"))
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun setGenPrompt(prompt: String) {
        _gen.update { it.copy(prompt = prompt, error = null) }
    }

    fun setGenPetName(name: String) {
        _gen.update { it.copy(petName = name) }
    }

    fun setReferenceImage(uri: Uri?) {
        _gen.update { it.copy(referenceUri = uri, error = null) }
    }

    fun setGenProvider(provider: String) {
        _gen.update { it.copy(selectedProvider = provider) }
    }

    fun selectDraft(index: Int) {
        _gen.update { cur ->
            if (cur.drafts.getOrNull(index) == null) cur
            else cur.copy(selectedDraftIndex = if (cur.selectedDraftIndex == index) null else index)
        }
    }

    fun startGenerateDrafts() {
        val snapshot = _gen.value
        if (snapshot.phase == GenPhase.GENERATING || snapshot.phase == GenPhase.HATCHING) return
        if (snapshot.prompt.isBlank() && snapshot.referenceUri == null) return

        activeGenJob?.cancel()
        _gen.update {
            it.copy(
                phase = GenPhase.GENERATING,
                token = "",
                drafts = List(4) { null },
                selectedDraftIndex = null,
                hatched = null,
                error = null,
            )
        }
        activeGenJob = viewModelScope.launch {
            try {
                val res = pets.generateDrafts(
                    prompt = snapshot.prompt,
                    referenceImageUri = snapshot.referenceUri,
                    count = 4,
                    style = "auto",
                    provider = snapshot.selectedProvider.ifBlank { null },
                )
                res.onSuccess { (token, drafts) ->
                    val slots = List(4) { i -> drafts.firstOrNull { it.index == i } }
                    _gen.update { cur ->
                        cur.copy(
                            phase = if (drafts.isNotEmpty()) GenPhase.CHOOSING else GenPhase.IDLE,
                            token = token,
                            drafts = slots,
                            petName = cur.petName.ifBlank { deriveDefaultName(cur.prompt) },
                            error = if (drafts.isEmpty()) "No drafts returned" else null,
                        )
                    }
                }.onFailure { err ->
                    _gen.update { it.copy(phase = GenPhase.IDLE, error = err.message ?: "Generation failed") }
                }
            } catch (_: CancellationException) {
                _gen.update { it.copy(phase = GenPhase.IDLE) }
            }
        }
    }

    fun startHatch() {
        val snapshot = _gen.value
        val index = snapshot.selectedDraftIndex ?: return
        if (snapshot.token.isBlank() || snapshot.phase == GenPhase.HATCHING) return
        val cancelToken = UUID.randomUUID().toString().take(12)
        val name = snapshot.petName.trim().ifBlank { deriveDefaultName(snapshot.prompt) }

        activeGenJob?.cancel()
        _gen.update {
            it.copy(
                phase = GenPhase.HATCHING,
                cancelToken = cancelToken,
                petName = name,
                hatchState = null,
                hatchDone = 0,
                hatchTotal = 0,
                hatched = null,
                error = null,
            )
        }
        activeGenJob = viewModelScope.launch {
            try {
                val res = pets.hatch(
                    token = snapshot.token,
                    index = index,
                    name = name,
                    prompt = snapshot.prompt,
                    style = "auto",
                    provider = snapshot.selectedProvider.ifBlank { null },
                    cancelToken = cancelToken,
                )
                res.onSuccess { outcome ->
                    _gen.update {
                        it.copy(
                            phase = GenPhase.PREVIEW,
                            hatched = outcome,
                            error = null,
                        )
                    }
                }.onFailure { err ->
                    _gen.update {
                        it.copy(
                            phase = GenPhase.CHOOSING,
                            error = err.message ?: "Hatching failed",
                        )
                    }
                }
            } catch (_: CancellationException) {
                _gen.update { it.copy(phase = GenPhase.CHOOSING) }
            }
        }
    }

    fun adoptHatched() {
        val outcome = _gen.value.hatched ?: return
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                pets.select(outcome.slug).onSuccess {
                    _gen.value = PetGenerationUiState()
                    loadHermesPets(force = true)
                }.onFailure { err ->
                    _gen.update { it.copy(error = err.message ?: "Could not activate companion") }
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun discardHatched() {
        val outcome = _gen.value.hatched ?: return
        viewModelScope.launch {
            pets.remove(outcome.slug)
            _gen.update { it.copy(phase = GenPhase.CHOOSING, hatched = null) }
            loadHermesPets(force = true)
        }
    }

    fun cancelGeneration() {
        val cur = _gen.value
        val tokenToCancel = when (cur.phase) {
            GenPhase.HATCHING -> cur.cancelToken.ifBlank { cur.token }
            GenPhase.GENERATING -> cur.token
            else -> ""
        }
        activeGenJob?.cancel()
        activeGenJob = null
        if (tokenToCancel.isNotBlank()) {
            viewModelScope.launch { pets.cancel(tokenToCancel) }
        }
        _gen.update {
            it.copy(
                phase = if (cur.drafts.any { d -> d != null } && cur.phase == GenPhase.HATCHING) {
                    GenPhase.CHOOSING
                } else {
                    GenPhase.IDLE
                },
            )
        }
    }

    private fun deriveDefaultName(prompt: String): String {
        val stop = setOf("a", "an", "and", "the", "with", "of", "for", "in", "on", "to", "cute", "style")
        val words = prompt.replace(Regex("[^\\p{L}\\p{N}\\s-]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        val picked = words.filterNot { it.lowercase() in stop }.ifEmpty { words }.take(2)
        return picked.joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
            .take(24)
            .ifBlank { "Companion" }
    }
}
