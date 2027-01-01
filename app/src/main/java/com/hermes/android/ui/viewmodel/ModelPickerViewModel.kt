package com.hermes.android.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hermes.android.runtime.ServerIdentity
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

data class ModelPickerUiState(
    val models: List<ModelOption> = emptyList(),
    val activeModel: String? = null,
    val activeProvider: String? = null,
    val isLoading: Boolean = false,
    /** A manual refresh is running (the sheet's header shows a spinner instead of the refresh icon). */
    val refreshing: Boolean = false,
    // Starred models pinned atop the sheet (local prefs per server, max ModelFavorites.MAX).
    val favorites: List<ModelFavorite> = emptyList(),
    val confirm: ModelSwitchConfirm? = null,
    // One-shot switch feedback, shown as a snackbar.
    val notice: String? = null,
)

/**
 * The chat composer's model chip and sheet: the catalogue, the open chat's
 * running model, starred models, and switching the chat's model.
 */
@HiltViewModel
class ModelPickerViewModel @Inject constructor(
    private val modelSwitcher: ModelSwitcher,
    private val servers: ServerIdentity,
    @ApplicationContext context: Context,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ModelPickerUiState())
    val uiState: StateFlow<ModelPickerUiState> = _uiState.asStateFlow()

    // Same prefs file as the other client-side chat settings.
    private val prefs = context.getSharedPreferences("hermes_chat_prefs", Context.MODE_PRIVATE)

    /** Live id + pick of a switch the gateway queued for the next turn (`deferred`). */
    private var pendingSwitch: Pair<String, ModelOption>? = null

    /** The in-flight catalogue fetch; a newer [load] supersedes it so a slow stale reply can't land last. */
    private var loadJob: Job? = null
    private var loadingSessionId: String? = null
    private var hasActiveLoad: Boolean = false

    /** One manual refresh in flight; the sheet's header button shows a spinner while it runs. */
    private var refreshForce: Boolean = false

    /** The last catalogue fetch that landed: its session and time, so reopening the sheet within [CATALOG_TTL_MS]
     * uses the cached list and only a manual refresh (or age/session change) re-fetches. */
    private var lastCatalogMs: Long = 0
    private var lastCatalogSession: String? = null

    /** The server the shown stars belong to: a provider name only means something on its own server. */
    private var server: String = servers.current()

    init {
        useServer(server)
        viewModelScope.launch {
            servers.changes.collect { key ->
                if (key == server) return@collect
                server = key
                useServer(key)
                load(null)
            }
        }
        load(null)
    }

    private fun favoritesKey(server: String) = "$KEY_FAVORITES@$server"

    private fun useServer(key: String) {
        _uiState.update { it.copy(favorites = ModelFavorites.decode(prefs.getString(favoritesKey(key), null))) }
    }

    /**
     * Stars saved before they were kept per server go to the first server whose catalogue
     * has them, so another server never shows a pick it can't switch to.
     */
    private fun adoptLegacyFavorites(catalogServer: String, models: List<ModelOption>) {
        if (catalogServer != server) return
        val key = favoritesKey(server)
        if (prefs.contains(key) || !prefs.contains(KEY_FAVORITES)) return
        val offered = models.mapTo(HashSet()) { ModelFavorite(it.provider, it.modelId) }
        val legacy = ModelFavorites.decode(prefs.getString(KEY_FAVORITES, null))
        val mine = legacy.filter { it in offered }
        if (mine.isEmpty()) return
        val rest = legacy - mine.toSet()
        val edit = prefs.edit().putString(key, ModelFavorites.encode(mine))
        if (rest.isEmpty()) edit.remove(KEY_FAVORITES) else edit.putString(KEY_FAVORITES, ModelFavorites.encode(rest))
        edit.apply()
        _uiState.update { it.copy(favorites = mine) }
    }

    /**
     * [liveSessionId]: the open chat — its running model is reported instead of config.yaml's default.
     * Re-fetches when the session changed, the catalogue is older than [CATALOG_TTL_MS], or a manual
     * [refresh] asked for it; otherwise serves the cached list (model.options is ~1s on every call).
     */
    fun load(liveSessionId: String?) {
        val sid = liveSessionId?.takeIf { it.isNotBlank() }
        if (hasActiveLoad && loadJob?.isActive == true && loadingSessionId == sid && !refreshForce) return
        val refreshNow = refreshForce || sid != lastCatalogSession ||
            System.currentTimeMillis() - lastCatalogMs > CATALOG_TTL_MS
        _uiState.update { it.copy(isLoading = true, refreshing = refreshNow) }
        loadJob?.cancel()
        loadingSessionId = sid
        hasActiveLoad = true
        val catalogServer = server
        loadJob = viewModelScope.launch {
            try {
                val catalog = modelSwitcher.loadCatalog(sid, refresh = refreshNow)
                lastCatalogMs = System.currentTimeMillis()
                lastCatalogSession = sid
                adoptLegacyFavorites(catalogServer, catalog.models)
                _uiState.update { state ->
                    // A queued mid-turn pick isn't on the agent yet, and config.yaml's
                    // default must not replace a chat model already known.
                    val adopt = if (sid != null) pendingSwitch?.first != sid else state.activeModel == null
                    state.copy(
                        models = catalog.models,
                        activeModel = catalog.model.takeIf { adopt } ?: state.activeModel,
                        activeProvider = catalog.provider.takeIf { adopt } ?: state.activeProvider,
                        isLoading = false,
                        refreshing = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "[ModelPicker] Failed to load models")
                _uiState.update { it.copy(isLoading = false, refreshing = false) }
            } finally {
                refreshForce = false
                if (loadingSessionId == sid) hasActiveLoad = false
            }
        }
    }

    /** Manual "Refresh" from the sheet header: busts Hermes' catalogue cache and re-fetches. */
    fun refresh() {
        // Refresh whatever the sheet was last showing (the open chat if it had one).
        refreshForce = true
        load(loadingSessionId?.takeIf { it.isNotBlank() } ?: lastCatalogSession)
    }

    /** [confirmed]: re-send of a pick the user confirmed ([confirmSwitch]). */
    fun select(model: ModelOption, liveSessionId: String?, storedSessionId: String?, confirmed: Boolean = false) {
        val live = liveSessionId?.takeIf { it.isNotBlank() }
        viewModelScope.launch {
            val outcome = try {
                modelSwitcher.switch(model.provider, model.modelId, live, storedSessionId, confirmed)
            } catch (e: Exception) {
                Timber.e(e, "[ModelPicker] Failed to select model")
                ModelSwitchOutcome.Failed("Failed to select model: ${e.message}")
            }
            when (outcome) {
                is ModelSwitchOutcome.Failed -> _uiState.update { it.copy(notice = outcome.message) }
                is ModelSwitchOutcome.NeedsConfirm -> _uiState.update {
                    it.copy(confirm = ModelSwitchConfirm(model, live, storedSessionId, outcome.message))
                }
                is ModelSwitchOutcome.Applied -> {
                    pendingSwitch = if (outcome.deferred && live != null) live to model else null
                    _uiState.update {
                        it.copy(
                            activeModel = model.modelId,
                            activeProvider = model.provider,
                            notice = if (outcome.deferred) {
                                "Model changes to ${model.modelId} on your next message"
                            } else {
                                "Model set to ${model.modelId}"
                            },
                        )
                    }
                    // No refetch here: the pick just landed, the cached catalogue is still the
                    // one this pick came from, and session.info re-syncs the running model via
                    // onSessionModel once it lands. A manual refresh (or the 5-min TTL on the
                    // next open) keeps the list fresh on the server's side.
                }
            }
        }
    }

    fun confirmSwitch() {
        val confirm = _uiState.value.confirm ?: return
        _uiState.update { it.copy(confirm = null) }
        select(confirm.model, confirm.liveSessionId, confirm.storedSessionId, confirmed = true)
    }

    fun dismissConfirm() {
        _uiState.update { it.copy(confirm = null) }
    }

    fun clearNotice() {
        _uiState.update { it.copy(notice = null) }
    }

    /** Star/unstar a model (no-op when starring past the cap). */
    fun toggleFavorite(model: ModelOption) {
        val updated = ModelFavorites.toggle(_uiState.value.favorites, ModelFavorite(model.provider, model.modelId))
        prefs.edit().putString(favoritesKey(server), ModelFavorites.encode(updated)).apply()
        _uiState.update { it.copy(favorites = updated) }
    }

    /**
     * Adopt the open chat's model from its session.info — the gateway's source
     * of truth, which also reports a queued pick while it is pending.
     */
    fun onSessionModel(liveSessionId: String?, model: String, provider: String?) {
        if (liveSessionId.isNullOrBlank() || model.isBlank()) return
        if (pendingSwitch?.first == liveSessionId) pendingSwitch = null
        _uiState.update {
            it.copy(activeModel = model, activeProvider = provider?.takeIf { p -> p.isNotBlank() } ?: it.activeProvider)
        }
    }

    private companion object {
        const val KEY_FAVORITES = "favorite_models"

        /** Re-fetch the catalogue when the last fetch is older than this (ms). */
        const val CATALOG_TTL_MS = 5 * 60_000L
    }
}
