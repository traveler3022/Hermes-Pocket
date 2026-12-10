package com.hermes.android.ui.viewmodel

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hermes.android.domain.avatar.AgentAvatarStore
import com.hermes.android.domain.avatar.AgentMood
import com.hermes.android.domain.avatar.AvatarExportResult
import com.hermes.android.domain.avatar.AvatarPreset
import com.hermes.android.domain.avatar.AvatarSize
import com.hermes.android.domain.avatar.OwnClipImportResult
import com.hermes.android.domain.avatar.OwnClipProbe
import com.hermes.android.domain.avatar.OwnClipRefusal
import com.hermes.android.domain.avatar.PendingOwnClip
import com.hermes.android.domain.avatar.ProfileAvatarState
import com.hermes.android.domain.profiles.HermesProfiles
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Coordinates the live agent avatar state for the active Hermes profile and drives
 * the Avatar Studio screen (presets, gallery photo, OwnClip preview/adopt, size, export).
 */
@HiltViewModel
class AvatarViewModel @Inject constructor(
    private val store: AgentAvatarStore,
    private val profiles: HermesProfiles,
) : ViewModel() {

    sealed class Event {
        data class ClipRefused(val refusal: OwnClipRefusal, val probe: OwnClipProbe) : Event()
        data object ClipUnreadable : Event()
        data object PhotoFailed : Event()
        data class Exported(val result: AvatarExportResult) : Event()
        data object ExportEmpty : Event()
    }

    data class PendingClipSelection(
        val pending: PendingOwnClip,
        val mood: AgentMood?,
    )

    val state: StateFlow<ProfileAvatarState> = store.state
    val avatarSize: StateFlow<AvatarSize> = store.avatarSize

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _pendingClip = MutableStateFlow<PendingClipSelection?>(null)
    val pendingClip: StateFlow<PendingClipSelection?> = _pendingClip.asStateFlow()

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 4)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    init {
        viewModelScope.launch {
            profiles.active.collect { activeName ->
                store.setActiveProfile(activeName)
            }
        }
    }

    fun setAvatarSize(size: AvatarSize) {
        store.setAvatarSize(size)
    }

    fun selectPreset(preset: AvatarPreset, serverProfileName: String? = null) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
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
                val res = store.adoptPhoto(uri, serverProfileName)
                if (res.isFailure) _events.tryEmit(Event.PhotoFailed)
            } finally {
                _busy.value = false
            }
        }
    }

    fun importOwnClip(uri: Uri, mood: AgentMood?) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                when (val outcome = store.importOwnClip(uri)) {
                    is OwnClipImportResult.Ready -> _pendingClip.value = PendingClipSelection(outcome.pending, mood)
                    is OwnClipImportResult.Refused -> _events.tryEmit(Event.ClipRefused(outcome.refusal, outcome.probe))
                    is OwnClipImportResult.Failed -> _events.tryEmit(Event.ClipUnreadable)
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun confirmOwnClip() {
        val current = _pendingClip.value ?: return
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                store.adoptOwnClip(current.pending, current.mood)
                _pendingClip.value = null
            } finally {
                _busy.value = false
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
}
