package com.hermes.android.gateway

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import com.hermes.android.runtime.remote.TailnetRoute
import okhttp3.OkHttpClient
import java.io.IOException
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min

/**
 * OkHttp implementation of [GatewayClient].
 *
 * ## Responsibilities
 * - Manages a single WebSocket connection to the tui_gateway
 * - Serializes/deserializes JSON-RPC 2.0 messages
 * - Routes responses to pending requests by `id`
 * - Parses events into [GatewayEvent] sealed class instances
 * - Implements exponential backoff reconnection (mobile-network friendly)
 *
 * ## Phase 1.5 compliance
 * - This is the ONLY file in `gateway/` that imports OkHttp
 * - Only `di/GatewayModule.kt` references this class
 * - ViewModel/UI never import this class — they use the [GatewayClient] interface
 *
 * Reference: `tui_gateway/ws.py` (wire protocol), `ui-tui/src/gatewayClient.ts` (TS reference)
 */
@Singleton
class OkHttpGatewayClient @Inject constructor(
    private val httpClient: OkHttpClient,
    private val json: Json,
    private val stdioHub: StdioGatewayHub,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val profileScope: ProfileScope = ProfileScope(appContext),
    private val remoteFiles: RemoteFiles = RemoteFiles(appContext, httpClient),
    private val tailnet: TailnetRoute = TailnetRoute.None,
) : GatewayClient {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // Telegram-style: the moment ANY network comes back, dial immediately
        // instead of sleeping out a backoff window. Registered once for the
        // process lifetime (this is a @Singleton).
        registerNetworkCallback()
    }

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    // Fix: replay=5 could re-deliver stale MessageDelta/MessageComplete/ToolStart
    // events to a freshly (re)subscribed collector (e.g. retryConnection()),
    // potentially duplicating streamed text. finalizeOrphanedStreamingMessage()
    // already resets isStreaming/activeAssistantMessageId before any retry can
    // re-collect, so nothing actually needs the old events replayed — 0 removes
    // the risk entirely instead of relying on that ordering.
    // Collectors run on the main thread; a long frame there (a big reply
    // re-rendering) lets token-rate deltas pile up, and 256 filled in seconds.
    private val _events = MutableSharedFlow<GatewayEvent>(
        replay = 0,
        extraBufferCapacity = 2048,
    )
    override val events: SharedFlow<GatewayEvent> = _events.asSharedFlow()

    /** Sessions that lost an event to a full buffer; each is owed an [GatewayEvent.EventGap]. */
    private val droppedEventSessions = ConcurrentHashMap.newKeySet<String>()

    /**
     * A dropped event used to be only a log line: a lost message.complete left the
     * chat "working" for good. Its session now gets the same EventGap a seq hole
     * does, as soon as there is room, so the chat rebuilds from the server.
     */
    private fun emitEvent(event: GatewayEvent, label: String) {
        val sid = event.sessionId
        if (sid != null && sid in droppedEventSessions && _events.tryEmit(GatewayEvent.EventGap(sid))) {
            droppedEventSessions.remove(sid)
        }
        if (!_events.tryEmit(event)) {
            Timber.w("[Gateway] Event buffer full, dropped: $label")
            if (sid != null) droppedEventSessions.add(sid)
        }
    }

    /** Tracks canonical v1.0.0 session authority state for the current socket. */
    private val canonical = CanonicalGatewayProtocol()

    @Volatile
    private var webSocket: WebSocket? = null

    /** Keeps watch over the socket: the client has no ping (see GatewayModule). */
    private val linkWatch = LinkWatch(tailnet, httpClient.connectionPool)

    /** Frames received on the current socket, for [startHeartbeat]. */
    private val framesReceived = AtomicLong(0)
    @Volatile
    private var heartbeatJob: Job? = null
    private val heartbeatSeq = AtomicLong(0)

    @Volatile
    private var currentUrl: String? = null
    @Volatile
    private var reconnectJob: Job? = null

    private val nextRequestId = AtomicLong(1)
    private val pendingRequests = ConcurrentHashMap<Long, kotlinx.coroutines.CompletableDeferred<JsonElement>>()
    private val abandonedRequestIds = java.util.Collections.synchronizedSet(
        object : java.util.LinkedHashSet<Long>() {
            override fun add(element: Long): Boolean {
                if (size >= MAX_ABANDONED_IDS) iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
                return super.add(element)
            }
        }
    )

    @Volatile
    private var lastSessionId: String? = null

    private val eventSequence = EventSequenceTracker()

    /**
     * Group Chat member sessions seen on this transport (see [GatewayEventHelpers.isRoomSessionTitle]).
     * Over WebSocket the server never sends their frames (they have no client), but the stdio
     * gateway writes everything to its one channel: without this, each member turn would read
     * as a chat of the user's (notifications, auto-resume onto it, an approval sheet).
     */
    private val roomSessions = ConcurrentHashMap.newKeySet<String>()

    /** True for a frame of a room session; a room session announces itself with session.info first. */
    private fun isRoomSessionFrame(sid: String?, eventType: String, payload: JsonObject): Boolean {
        if (sid == null) return false
        if (sid in roomSessions) return true
        if (eventType != "session.info" || !GatewayEventHelpers.isRoomSessionTitle(payload["title"].asText())) {
            return false
        }
        roomSessions += sid
        payload["stored_session_id"].sessionIdOrNull()?.let { roomSessions += it }
        return true
    }

    /** HTTP status code from the last connection failure (for permanent error detection). */
    @Volatile
    private var lastHttpError: Int? = null

    /** Timestamp of the first failure in the current reconnect window. */
    @Volatile
    private var firstFailureAt: Long? = null

    /** Whether the last error was permanent (401/403/404). */
    @Volatile
    private var lastErrorPermanent: Boolean = false

    /** Request ids whose responses must NOT update [lastSessionId] (see
     *  GatewayClient.request's trackSession param). */
    private val nonTrackingRequestIds =
        java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /**
     * Live ids of sessions this client created or used with `trackSession =
     * false` (Task Desk launches, notification replies, kanban/group calls).
     * Their events must not update [lastSessionId] either — the reconnect
     * auto-resume target belongs to the user's chat (see
     * [com.hermes.android.data.SessionRepository.launchTask]: "deliberately
     * NOT tracked as the reconnect auto-resume target"). Without this, a
     * running background task streams events carrying its own session id,
     * silently becomes the resume target, and after a reconnect with no chat
     * open gets adopted as the user's open chat. A tracked response for the
     * same id (the user opens the task's transcript in the chat) re-enables
     * event tracking for it.
     */
    private val untrackedSessions =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override suspend fun connect(
        url: String,
        connectTimeoutMs: Long,
    ): ConnectionState {
        // Idempotent — if already connected, return immediately. But verify
        // the socket actually exists: a stale Connected (socket died, state
        // never downgraded) must fall through and dial, not no-op.
        if (_connectionState.value is ConnectionState.Connected) {
            if (webSocket != null) return _connectionState.value
            Timber.w("[Gateway] state=Connected but socket is null — re-dialing")
        }

        currentUrl = url
        // Reset the failure window on manual retry
        firstFailureAt = null
        lastErrorPermanent = false
        if (_connectionState.value !is ConnectionState.Reconnecting) {
            _connectionState.value = ConnectionState.Connecting
        }

        val result = startDial(url, connectTimeoutMs).await()
        // Self-heal: a failed dial must never be terminal. As long as the
        // user hasn't explicitly disconnect()ed, keep a background retry
        // loop alive.
        if (result !is ConnectionState.Connected &&
            _connectionState.value !is ConnectionState.Disconnected
        ) {
            scheduleReconnect()
        }
        return result
    }

    /**
     * SINGLE-FLIGHT dialing — the fix for the "218 connection attempts, none
     * ever completes" storm. Multiple dial sources exist (the reconnect loop,
     * the network callback, foreground onStart, and every request()'s
     * dial-on-demand); when each opened its own socket, every new attempt
     * CLOSED the previous attempt's still-handshaking socket (doConnect closes
     * webSocket first), so on any link where the handshake takes longer than
     * the gap between dial triggers, no attempt ever survived to
     * gateway.ready. Now there is at most ONE dial in flight, it runs on the
     * client's own scope (cancelling a caller never kills the dial), and
     * every other path joins its result.
     */
    @Volatile
    private var inFlightDial: kotlinx.coroutines.CompletableDeferred<ConnectionState>? = null

    private fun startDial(
        url: String,
        timeoutMs: Long = 15_000,
    ): kotlinx.coroutines.CompletableDeferred<ConnectionState> = synchronized(this) {
        inFlightDial?.let { existing ->
            if (!existing.isCompleted) return existing
        }
        val deferred = kotlinx.coroutines.CompletableDeferred<ConnectionState>()
        inFlightDial = deferred
        scope.launch {
            try {
                doConnect(url, deferred, timeoutMs, quietFailure = true)
            } finally {
                if (inFlightDial === deferred) inFlightDial = null
                if (!deferred.isCompleted) {
                    deferred.complete(ConnectionState.Failed("dial cancelled"))
                }
            }
        }
        deferred
    }

    private suspend fun doConnect(
        url: String,
        deferred: kotlinx.coroutines.CompletableDeferred<ConnectionState>,
        timeoutMs: Long,
        // From the reconnect loop: report the failure via the deferred only,
        // without stamping the terminal-looking Failed state — the loop shows
        // Reconnecting and keeps going.
        quietFailure: Boolean = false,
    ) {
        try {
            // Always close any existing socket before opening a new one. Both
            // the initial connect() and the reconnect() loop funnel through
            // here, so this is the single place that guarantees we never leave
            // an orphaned WebSocket alive on the gateway.
            val oldSocket = synchronized(this) {
                val socket = webSocket
                webSocket = null
                socket
            }
            oldSocket?.close(1000, "reconnecting")
            eventSequence.reset()
            canonical.reset()

            // The built-in Linux runtime's gateway is a child process on stdio; everything
            // else (Termux, remote) is a real WebSocket.
            val stdio = StdioGatewayHub.handles(url)
            val listener = GatewayWebSocketListener { state ->
                when (state) {
                    is WsState.Opened -> {
                        // Wait for gateway.ready event (handled in onMessage)
                    }
                    is WsState.Ready -> {
                        if (!deferred.isCompleted) {
                            _connectionState.value = ConnectionState.Connected(state.sessionId)
                            deferred.complete(_connectionState.value)
                            if (!stdio) webSocket?.let { startHeartbeat(it) }
                            scope.launch { advertiseCapabilities() }
                            // Session resume on reconnect. Capture into a local so
                            // a concurrent write to lastSessionId can't null it out
                            // between the check and the resume call.
                            lastSessionId?.let { sid ->
                                scope.launch { resumeSession(sid) }
                            }
                        }
                    }
                    is WsState.Closed -> {
                        handleDisconnect(state.reason)
                        if (!deferred.isCompleted) {
                            deferred.complete(_connectionState.value)
                        }
                    }
                    is WsState.Failure -> {
                        handleDisconnect(state.error.message ?: "WebSocket failure")
                        if (!deferred.isCompleted) {
                            deferred.complete(_connectionState.value)
                        }
                    }
                }
            }

            val newSocket = if (stdio) {
                stdioHub.open(listener)
            } else {
                httpClient.newWebSocket(Request.Builder().url(url).build(), listener)
            }
            synchronized(this) {
                webSocket = newSocket
            }
            if (stdio) stdioHub.activate(newSocket)

            // Wait for ready or timeout
            withTimeoutOrNull(timeoutMs) {
                // The deferred completes when gateway.ready arrives
                deferred.await()
            }
            if (!deferred.isCompleted) {
                val failed = ConnectionState.Failed("Connect timeout after ${timeoutMs}ms")
                if (!quietFailure) _connectionState.value = failed
                deferred.complete(failed)
                // Close the socket to prevent a late gateway.ready from flipping state
                webSocket?.close(1000, "connect timeout")
                webSocket = null
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // NEVER swallow cancellation into a Failed state — that turned a
            // routine job cancel into a phantom connection failure.
            if (!deferred.isCompleted) deferred.complete(ConnectionState.Failed("dial cancelled"))
            throw ce
        } catch (e: Exception) {
            Timber.e(e, "[Gateway] connect() failed")
            val failed = ConnectionState.Failed(e.message ?: "Connect failed")
            if (!quietFailure) _connectionState.value = failed
            if (!deferred.isCompleted) {
                deferred.complete(failed)
            }
        }
    }

    override fun forgetEndpoint() {
        synchronized(this) { currentUrl = null }
    }

    override suspend fun disconnect() {
        val ws = synchronized(this) {
            reconnectJob?.cancel()
            heartbeatJob?.cancel()
            // Setting Disconnected FIRST makes any in-flight dial's success moot;
            // startDial's finally also resolves its deferred for joiners.
            val socket = webSocket
            webSocket = null
            _connectionState.value = ConnectionState.Disconnected
            // Fail all pending requests
            pendingRequests.values.forEach { it.completeExceptionally(GatewayException("Disconnected")) }
            pendingRequests.clear()
            abandonedRequestIds.clear()
            nonTrackingRequestIds.clear()
            canonical.reset()
            socket
        }
        // Close outside the lock (network call)
        ws?.close(1000, "client disconnect")
    }

    override suspend fun request(
        method: String,
        params: Map<String, JsonElement>,
        timeoutMs: Long,
        trackSession: Boolean,
    ): JsonElement {
        ensureConnected()
        val profile = profileScope.profileFor(method, params)
            ?: return dispatchSend(method, params, timeoutMs, trackSession).also { profileScope.remember(null, it) }
        return try {
            dispatchSend(method, params + ("profile" to JsonPrimitive(profile)), timeoutMs, trackSession)
                .also { profileScope.remember(profile, it) }
        } catch (e: GatewayException) {
            when {
                // The profile is gone (deleted, or this is another server): back to the
                // launch profile instead of failing every call from now on.
                e.isUnknownProfile(profile) -> profileScope.forget(profile)
                e.refusedProfileParam() -> profileScope.refuse(method)
                else -> throw e
            }
            Timber.w("[Gateway] $method without profile '$profile': ${e.rpcMessage}")
            dispatchSend(method, params, timeoutMs, trackSession).also { profileScope.remember(null, it) }
        }
    }

    private suspend fun dispatchSend(
        method: String,
        params: Map<String, JsonElement>,
        timeoutMs: Long,
        trackSession: Boolean,
    ): JsonElement = if (canonical.isCanonical) {
        canonical.execute(method, params, lastSessionId) { wireMethod, wireParams, track ->
            send(wireMethod, wireParams, timeoutMs, trackSession && track)
        }
    } else {
        send(method, params, timeoutMs, trackSession)
    }

    private suspend fun ensureConnected() {
        var state = _connectionState.value
        if (state is ConnectionState.Connected && webSocket == null) {
            // Stale Connected: the socket died but no callback downgraded the
            // state yet. Kick the recovery machine and fall through to the
            // dial-on-demand path below instead of dying "WebSocket is null".
            handleDisconnect("stale Connected state (socket is null)")
            state = _connectionState.value
        }
        if (state !is ConnectionState.Connected) {
            // Dial-on-demand (v2ray model): a user action is the strongest
            // possible "we need a connection NOW" signal — dial instead of
            // failing or waiting out a backoff window. connect() joins any
            // in-flight attempt, so concurrent requests share one dial.
            val url = currentUrl ?: throw GatewayException("Not connected (state: $state)")
            state = connect(url)
            if (state !is ConnectionState.Connected) {
                throw GatewayException("Not connected (state: $state)")
            }
        }
    }

    private suspend fun send(
        method: String,
        params: Map<String, JsonElement>,
        timeoutMs: Long,
        trackSession: Boolean,
    ): JsonElement {
        ensureConnected()

        val id = nextRequestId.getAndIncrement()
        if (!trackSession) nonTrackingRequestIds.add(id)
        val request = GatewayRequest(id = id, method = method, params = params)
        val requestJson = json.encodeToString(GatewayRequest.serializer(), request)

        val deferred = kotlinx.coroutines.CompletableDeferred<JsonElement>()
        val ws = synchronized(this) {
            pendingRequests[id] = deferred
            webSocket
        }
        if (ws == null) {
            pendingRequests.remove(id)
            nonTrackingRequestIds.remove(id)
            handleDisconnect("socket vanished mid-request")
            throw GatewayException("WebSocket is null")
        }

        if (!ws.send(requestJson)) {
            pendingRequests.remove(id)
            nonTrackingRequestIds.remove(id)
            // A refused send means the socket is dead even if no callback has
            // fired yet — arm recovery now rather than waiting for the heartbeat
            // to notice.
            handleDisconnect("send failed (socket dead)")
            throw GatewayException("Failed to send WebSocket message")
        }

        // An attachment's base64 is answered only once all of it is uploaded: its time limit
        // grows with its size, so a slow uplink isn't taken for a failed request.
        val waitMs = if (requestJson.length >= LARGE_REQUEST_CHARS) {
            maxOf(timeoutMs, LARGE_REQUEST_BASE_MS + requestJson.length * 1000L / MIN_UPLINK_BYTES_PER_S)
        } else {
            timeoutMs
        }
        return try {
            withTimeoutOrNull(waitMs) {
                deferred.await()
            } ?: run {
                if (pendingRequests.remove(id) != null) abandonedRequestIds.add(id)
                nonTrackingRequestIds.remove(id)
                throw GatewayException("Request $method timed out after ${waitMs}ms")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // The caller gave up (a newer chat was picked, the screen went away).
            // Wrapped as a GatewayException it read as a failed request: a
            // superseded resume showed "Failed to resume", and the caller's own
            // cancellation checks never saw it.
            if (pendingRequests.remove(id) != null) abandonedRequestIds.add(id)
            nonTrackingRequestIds.remove(id)
            throw e
        } catch (e: Exception) {
            pendingRequests.remove(id)
            nonTrackingRequestIds.remove(id)
            if (e is GatewayException) throw e
            throw GatewayException("Request $method failed: ${e.message}", e)
        }
    }

    override suspend fun notify(method: String, params: Map<String, JsonElement>) {
        val state = _connectionState.value
        if (state !is ConnectionState.Connected) {
            Timber.w("[Gateway] notify() called while not connected (state: $state)")
            return
        }
        val id = nextRequestId.getAndIncrement()
        val request = GatewayRequest(id = id, method = method, params = params)
        val requestJson = json.encodeToString(GatewayRequest.serializer(), request)
        webSocket?.send(requestJson)
    }

    override suspend fun downloadFile(url: String): ByteArray = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (url.startsWith("file:")) {
            return@withContext try {
                stdioHub.readFile(url)
            } catch (e: IOException) {
                throw GatewayException("Download failed: ${e.message}")
            }
        }
        if (remoteFiles.isServerFile(url)) {
            return@withContext try {
                remoteFiles.fetch(url).readBytes()
            } catch (e: IOException) {
                throw GatewayException("Download failed: ${e.message}")
            }
        }
        val request = Request.Builder().url(url).get().build()
        // Not a server file (a web link): RemoteFiles' client still, for its read timeout
        // and HTTP/1.1 (the shared client has no read timeout, for the WebSocket).
        remoteFiles.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw GatewayException("Download failed: HTTP ${response.code}")
            }
            val body = response.body ?: throw GatewayException("Download failed: empty response")
            // Stream to a temp file to avoid OOM on large files
            val tempFile = java.io.File.createTempFile("download", ".tmp")
            try {
                body.source().use { source ->
                    tempFile.outputStream().use { output ->
                        val buffer = ByteArray(8192)
                        var bytesRead: Long = 0
                        while (true) {
                            val read = source.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            bytesRead += read
                        }
                        Timber.d("[Gateway] Downloaded $bytesRead bytes to ${tempFile.absolutePath}")
                    }
                }
                // Read the file back into memory (caller expects ByteArray)
                tempFile.readBytes()
            } finally {
                tempFile.delete()
            }
        }
    }

    override suspend fun fetchFile(url: String): java.io.File =
        if (remoteFiles.isServerFile(url)) {
            try {
                remoteFiles.fetch(url)
            } catch (e: IOException) {
                throw GatewayException("Download failed: ${e.message}")
            }
        } else {
            super.fetchFile(url)
        }

    // ── Heartbeat ──────────────────────────────────────────────────────────

    /**
     * Watches [ws] with [LinkWatch]. An idle link is given a `gateway.ping` to answer, which the
     * server does on its read loop, even mid-turn.
     */
    private fun startHeartbeat(ws: WebSocket) {
        heartbeatJob?.cancel()
        heartbeatJob = linkWatch.watch(
            scope,
            ws,
            frames = framesReceived::get,
            // A string id: the reply is no request of ours, and handleResponse lets it go.
            probe = { it.send("""{"jsonrpc":"2.0","id":"hb-${heartbeatSeq.incrementAndGet()}","method":"gateway.ping","params":{}}""") },
            current = { webSocket === ws },
            onDead = { dropSilentSocket(ws, it) },
        )
    }

    /** A socket that stopped answering: dropped and redialled, as a missed pong was. */
    private fun dropSilentSocket(ws: WebSocket, reason: String) {
        if (webSocket !== ws) return
        Timber.e("[Gateway] WebSocket failure: $reason")
        tailnet.stalled(ws.request().url.host)
        handleDisconnect(reason)
        // No longer the current socket, so its own failure callback is ignored.
        ws.cancel()
    }

    // ── Reconnection ───────────────────────────────────────────────────────

    /**
     * Tells the server this connection answers server→client requests. A WebSocket client
     * that never says so gets clarify/approval/sudo/secret requests failed at once instead
     * of shown (`tui_gateway/session_transports.py::_session_client_answers_requests`).
     * The stdio transport is not checked by the server, so there this is only a no-op.
     */
    private suspend fun advertiseCapabilities() {
        try {
            request(
                GatewayMethods.CLIENT_CAPABILITIES,
                mapOf("server_requests" to JsonPrimitive(true)),
                timeoutMs = 15_000,
                trackSession = false,
            )
        } catch (e: Exception) {
            Timber.w("[Gateway] client.capabilities failed: ${e.message}")
        }
    }

    private fun handleDisconnect(reason: String) {
        Timber.w("[Gateway] disconnected: $reason")
        synchronized(this) {
            webSocket = null
            // Fail all pending requests
            pendingRequests.values.forEach { it.completeExceptionally(GatewayException("Disconnected: $reason")) }
            pendingRequests.clear()
            abandonedRequestIds.clear()
            nonTrackingRequestIds.clear()
            canonical.reset()

            // Only a user-initiated disconnect() stops the machine. Failed is NOT
            // terminal — treating it as terminal is what used to strand the app
            // offline until a force-stop.
            if (_connectionState.value is ConnectionState.Disconnected) return

            // CRITICAL: downgrade the state. Nothing else does — and a live-drop
            // used to leave state=Connected with webSocket=null, so the reconnect
            // loop saw "Connected" and returned instantly, connect() early-returned
            // "already connected", dial-on-demand never fired, and every request
            // died with "WebSocket is null" until a force-stop. This one line is
            // what actually arms the whole recovery machine.
            if (_connectionState.value is ConnectionState.Connected ||
                _connectionState.value is ConnectionState.Connecting
            ) {
                _connectionState.value = ConnectionState.Reconnecting(
                    attempt = 0,
                    nextAttemptInMs = 0,
                    lastError = reason,
                )
            }
        }
        // Schedule reconnect outside the lock (it acquires its own lock)
        scheduleReconnect()
    }

    /** Idempotent: keeps exactly one retry loop alive. */
    private fun scheduleReconnect() {
        synchronized(this) {
            if (reconnectJob?.isActive == true) return
            reconnectJob = scope.launch { reconnect() }
        }
    }

    /**
     * Retry until Connected or user disconnect(). NEVER gives up on failure —
     * the connection is disposable, the server state is the source of truth,
     * so the only job here is to get a fresh pipe as soon as one is possible
     * (Telegram model). Backoff is capped low; the network callback and
     * dial-on-demand cut the wait entirely when there's a better signal.
     */
    private suspend fun reconnect() {
        var attempt = 0
        var lastReason: String? = null
        
        // Initialize the failure window on first entry
        if (firstFailureAt == null) {
            firstFailureAt = System.currentTimeMillis()
        }
        
        while (true) {
            when (_connectionState.value) {
                is ConnectionState.Connected -> {
                    // Success — reset the failure window
                    firstFailureAt = null
                    lastErrorPermanent = false
                    return
                }
                is ConnectionState.Disconnected -> return // user asked to stop
                else -> Unit
            }
            
            // Check for permanent error (401/403/404)
            if (lastErrorPermanent) {
                val reason = "Permanent error: HTTP ${lastHttpError ?: "unknown"}"
                Timber.e("[Gateway] $reason — stopping reconnect")
                _connectionState.value = ConnectionState.Failed(reason)
                return
            }
            
            // Check if we've exceeded the reconnect window
            val elapsed = System.currentTimeMillis() - (firstFailureAt ?: System.currentTimeMillis())
            if (elapsed > MAX_RECONNECT_WINDOW_MS) {
                val reason = "Reconnect timeout after ${elapsed / 1000}s (last: $lastReason)"
                Timber.e("[Gateway] $reason — stopping reconnect")
                _connectionState.value = ConnectionState.Failed(reason)
                return
            }
            
            attempt++
            // Exponent clamped BEFORE shifting: the old `1L shl (attempt-1)`
            // wrapped negative past attempt 63.
            val baseDelayMs = min(
                MAX_RECONNECT_DELAY_MS,
                INITIAL_RECONNECT_DELAY_MS shl min(attempt - 1, RECONNECT_BACKOFF_MAX_EXP),
            )
            // Add ±20% jitter to avoid thundering herd (though for a single-client
            // personal app this is mostly theoretical).
            val jitter = (baseDelayMs * 0.2 * (Math.random() * 2 - 1)).toLong()
            val delayMs = baseDelayMs + jitter
            // Carry the previous attempt's failure REASON into the state so
            // the UI/notification can show WHY it keeps reconnecting — the
            // difference between debuggable and "it just spins forever".
            _connectionState.value = ConnectionState.Reconnecting(
                attempt = attempt,
                nextAttemptInMs = delayMs,
                lastError = lastReason,
            )
            Timber.i("[Gateway] reconnect attempt $attempt in ${delayMs}ms (last: $lastReason, elapsed: ${elapsed / 1000}s)")
            delay(delayMs)

            // A request's dial-on-demand may have connected while we slept. Dialing
            // again would close that live socket and strand its in-flight requests
            // until their 120s timeout (the stale socket's callbacks are ignored).
            if (_connectionState.value is ConnectionState.Connected && webSocket != null) {
                firstFailureAt = null
                lastErrorPermanent = false
                return
            }

            val url = currentUrl ?: return
            try {
                when (val result = startDial(url).await()) {
                    is ConnectionState.Connected -> {
                        Timber.i("[Gateway] reconnected on attempt $attempt")
                        firstFailureAt = null
                        lastErrorPermanent = false
                        return
                    }
                    is ConnectionState.Failed -> lastReason = result.reason
                    else -> Unit
                }
            } catch (e: Exception) {
                lastReason = e.message
                Timber.w("[Gateway] reconnect attempt $attempt failed: ${e.message}")
            }
        }
    }

    /**
     * Network came back (or changed) — dial NOW instead of waiting out a
     * backoff window. Single-flight makes this safe: if a dial is already in
     * flight we join it; the sleeping loop discovers the result on its own
     * schedule. Nothing gets cancelled mid-handshake anymore.
     */
    private fun registerNetworkCallback() {
        try {
            val cm = appContext.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    val url = currentUrl ?: return
                    val state = _connectionState.value
                    if (state is ConnectionState.Connected || state is ConnectionState.Disconnected) return
                    Timber.i("[Gateway] network available — dialing immediately")
                    // Reset the failure window when network comes back
                    firstFailureAt = null
                    lastErrorPermanent = false
                    startDial(url)
                    scheduleReconnect() // safety net if this dial fails
                }
            })
        } catch (e: Exception) {
            // Missing permission / restricted context — degrade to backoff-only.
            Timber.w(e, "[Gateway] network callback unavailable")
        }
    }

    // ── Session resume ─────────────────────────────────────────────────────

    /**
     * Fix: this used to fire-and-forget — call session.resume and throw the
     * response away without even reading the live session_id it returns
     * (session.resume mints a NEW live id bound to the old transcript; the
     * original id it was called with stops being valid for prompt.submit).
     * ChatViewModel had no way to learn that id, so on reconnect it fell back
     * to its own independent session.most_recent + resume call — a second,
     * uncoordinated session.resume RPC racing this one on every reconnect.
     * Now we parse the returned session_id, adopt it as lastSessionId, and
     * re-publish it via connectionState so ChatViewModel can adopt the SAME
     * resumed session instead of resuming it a second time itself.
     */
    private suspend fun resumeSession(sessionId: String) {
        try {
            // lastSessionId is a LIVE id (that's what responses/events carry),
            // but session.resume resolves STORED db ids and 4007s on live ones
            // — so this auto-resume was silently failing every time. Attach to
            // the still-live session via session.activate first; fall back to
            // resume for the (stored-id / reaped-session) cases.
            val result = if (canonical.isCanonical) {
                request(GatewayMethods.SESSION_RESUME, sessionAttachParams(GatewayMethods.SESSION_RESUME, sessionId))
            } else {
                try {
                    request(GatewayMethods.SESSION_ACTIVATE, sessionAttachParams(GatewayMethods.SESSION_ACTIVATE, sessionId))
                } catch (activateError: Exception) {
                    Timber.w("[Gateway] activate failed (${activateError.message}); trying session.resume")
                    request(GatewayMethods.SESSION_RESUME, sessionAttachParams(GatewayMethods.SESSION_RESUME, sessionId))
                }
            }
            val liveId = (result as? JsonObject)?.get("session_id").sessionIdOrNull() ?: sessionId
            lastSessionId = liveId
            Timber.i("[Gateway] session resumed: $sessionId -> live $liveId")
            _connectionState.value = ConnectionState.Connected(liveId)
        } catch (e: Exception) {
            Timber.w("[Gateway] session resume failed, creating new: ${e.message}")
            lastSessionId = null
            // Will create a new session in Step 4
        }
    }

    private fun jsonToElementMap(obj: JsonObject): Map<String, JsonElement> =
        obj.toMap()

    // ── WebSocket listener ─────────────────────────────────────────────────

    private enum class WsStateKind { OPENED, READY, CLOSED, FAILURE }
    private sealed class WsState {
        object Opened : WsState()
        data class Ready(val sessionId: String?) : WsState()
        data class Closed(val reason: String) : WsState()
        data class Failure(val error: Throwable) : WsState()
    }

    private inner class GatewayWebSocketListener(
        private val onState: (WsState) -> Unit,
    ) : WebSocketListener() {

        // doConnect() closes the previous socket before opening a new one
        // (webSocket?.close(...) then webSocket = null then webSocket =
        // newWebSocket(...)). OkHttp still delivers that old socket's
        // onClosed/onFailure asynchronously, sometimes AFTER the new one is
        // already assigned — a stale callback from a listener bound to a
        // socket we've already abandoned. Without this guard it fires
        // handleDisconnect() on the new, healthy connection: webSocket = null
        // clobbers the live reference and a second reconnectJob spins up
        // fighting the working one. On a real device this reproduced as "tap
        // retry, nothing happens" — only a full app force-stop cleared the
        // stuck coroutines. Each callback's own webSocket param always
        // matches the exact socket THIS listener is attached to (OkHttp's
        // 1:1 listener/socket contract), so comparing it against the
        // currently-tracked field tells a stale callback from a live one.
        private fun isCurrent(socket: WebSocket) = socket === webSocket

        /** The socket got through the handshake, so a failure now drops a live connection. */
        @Volatile private var opened = false

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isCurrent(webSocket)) return
            opened = true
            Timber.d("[Gateway] WebSocket open")
            onState(WsState.Opened)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrent(webSocket)) return
            framesReceived.incrementAndGet()
            handleMessage(text, onState)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!isCurrent(webSocket)) return
            framesReceived.incrementAndGet()
            handleMessage(bytes.utf8(), onState)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Timber.d("[Gateway] WebSocket closing: $code $reason")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!isCurrent(webSocket)) {
                Timber.d("[Gateway] Ignoring onClosed from a stale/replaced socket: $reason")
                return
            }
            Timber.w("[Gateway] WebSocket closed: $code $reason")
            onState(WsState.Closed(reason))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!isCurrent(webSocket)) {
                Timber.d("[Gateway] Ignoring onFailure from a stale/replaced socket: ${t.message}")
                return
            }
            // Capture HTTP status code for permanent error detection
            response?.code?.let { code ->
                lastHttpError = code
                lastErrorPermanent = code in listOf(401, 403, 404)
                if (lastErrorPermanent) {
                    Timber.e("[Gateway] Permanent HTTP error: $code")
                }
            }
            Timber.e(t, "[Gateway] WebSocket failure")
            // A live tailnet connection went silent (missed pong) on an unchanged network: the
            // in-app Tailscale kept a dead relay link for ~10 minutes. Once per dropped socket.
            if (opened) tailnet.stalled(webSocket.request().url.host)
            onState(WsState.Failure(t))
        }
    }

    private fun handleMessage(raw: String, onState: (WsState) -> Unit = {}) {
        try {
            val element = json.parseToJsonElement(raw)
            if (element !is JsonObject) {
                Timber.w("[Gateway] non-object message: $raw")
                return
            }
            val obj = element.jsonObject

            // Three shapes: an event ("method" == "event"), a server→client
            // request ("method" + a "srq-…" id: clarify / approval / sudo /
            // secret), and a response to one of our own calls ("id" only). A
            // server request used to land in handleResponse, fail its Long id
            // parse and vanish — the agent then waited out its whole timeout.
            val method = (obj["method"] as? JsonPrimitive)?.contentOrNull
            if (method != null && method != "event" && "id" in obj) {
                handleServerRequest(obj)
            } else if ("id" in obj) {
                handleResponse(obj)
            } else if (method == "event") {
                handleEvent(obj, onState)
            } else {
                Timber.w("[Gateway] unknown message shape: ${raw.take(200)}")
            }
        } catch (e: Exception) {
            Timber.e(e, "[Gateway] failed to parse message: ${raw.take(200)}")
        }
    }

    private fun handleResponse(obj: JsonObject) {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: return
        val response = json.decodeFromJsonElement(GatewayResponse.serializer(), obj)

        val deferred = pendingRequests.remove(id) ?: run {
            nonTrackingRequestIds.remove(id)
            if (abandonedRequestIds.remove(id)) {
                Timber.d("[Gateway] late reply for cancelled/timed-out request id=$id")
            } else {
                Timber.w("[Gateway] no pending request for id=$id")
            }
            return
        }
        val skipSessionTracking = nonTrackingRequestIds.remove(id)

        if (response.error != null) {
            deferred.completeExceptionally(
                GatewayException(
                    "RPC error ${response.error.code}: ${response.error.message}",
                    code = response.error.code,
                    rpcMessage = response.error.message,
                    errorData = response.error.data,
                )
            )
        } else if (response.result != null) {
            val responseSid =
                // session.most_recent answers {"session_id": null} when there
                // is nothing to resume, and JsonNull.content is the string
                // "null" — adopting that is as bad as adopting "".
                (response.result as? JsonObject)?.get("session_id").sessionIdOrNull()
            if (skipSessionTracking) {
                responseSid?.let { untrackedSessions += it }
            } else {
                responseSid?.let {
                    lastSessionId = it
                    untrackedSessions.remove(it)
                }
            }
            deferred.complete(response.result)
        } else {
            deferred.completeExceptionally(GatewayException("Response has neither result nor error"))
        }
    }

    /**
     * A server→client request: kinds with a card become events, answered later
     * through [respondToServerRequest]; any other kind is declined at once so
     * the agent isn't left blocking on a question nobody can see.
     */
    private fun handleServerRequest(obj: JsonObject) {
        val id = (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return
        val method = (obj["method"] as? JsonPrimitive)?.contentOrNull ?: return
        val params = obj["params"] as? JsonObject ?: JsonObject(emptyMap())
        // A room member's approval or question: the room shows it (groups.state) and answers it
        // (groups.approve). No reply here — declining would answer it with a refusal.
        if (params["session_id"].sessionIdOrNull() in roomSessions) return
        val event = ServerRequestParser.parse(id, method, params)
        if (event == null) {
            Timber.w("[Gateway] no handler for server request $method; declining")
            sendFrame(
                JsonObject(
                    mapOf(
                        "jsonrpc" to JsonPrimitive("2.0"),
                        "id" to JsonPrimitive(id),
                        "error" to JsonObject(
                            mapOf(
                                "code" to JsonPrimitive(-32601),
                                "message" to JsonPrimitive("not supported by this client: $method"),
                            ),
                        ),
                    ),
                ),
            )
            return
        }
        emitEvent(event, "server request $method")
    }

    override fun respondToServerRequest(id: String, result: JsonObject): Boolean {
        if (canonical.isCanonical) {
            val prompt = canonical.findPrompt(id)
            if (prompt != null && prompt.kind == "clarify") {
                canonical.removePrompt(id)
                val params = canonical.buildClarifyRespondParams(prompt, result)
                scope.launch {
                    runCatching {
                        request(GatewayMethods.CLARIFY_RESPOND, params, timeoutMs = 15_000, trackSession = false)
                    }.onFailure { Timber.w(it, "[Gateway] canonical clarify.respond failed for $id") }
                }
                return true
            }
        }
        return sendFrame(
            JsonObject(mapOf("jsonrpc" to JsonPrimitive("2.0"), "id" to JsonPrimitive(id), "result" to result)),
        )
    }

    override fun redeliverServerRequests(requests: kotlinx.serialization.json.JsonArray) {
        requests.forEach { (it as? JsonObject)?.let(::handleServerRequest) }
    }

    private fun sendFrame(frame: JsonObject): Boolean = webSocket?.send(frame.toString()) == true

    private fun handleEvent(obj: JsonObject, onState: (WsState) -> Unit = {}) {
        val params = obj["params"] as? JsonObject ?: return
        val eventType = (params["event"] ?: params["type"]).asText() ?: return
        // Broadcasts (sessions.changed, cron.changed, …) carry session_id "":
        // they belong to no session, and adopting that empty id as the one to
        // resume is how a reconnect silently lands in a brand new chat.
        val sid = (params["sid"] ?: params["session_id"]).sessionIdOrNull()
        val payload = params["payload"] as? JsonObject ?: JsonObject(emptyMap())
        if (isRoomSessionFrame(sid, eventType, payload)) return
        // A hole in the per-session seq means frames were lost on this socket;
        // announce it before the event so the chat rebuilds from the server.
        val seq = (params["seq"] as? JsonPrimitive)?.longOrNull
        if (sid != null && seq != null && eventSequence.isGap(sid, seq)) {
            emitEvent(GatewayEvent.EventGap(sid), "event.gap")
        }

        if (eventType == "gateway.ready") {
            canonical.onGatewayReady(payload)
        }
        canonical.observeEvent(eventType, sid, params, payload)

        val event = parseEvent(eventType, sid, payload)
        if (event is GatewayEvent.GatewayReady) {
            // gateway.ready is the transport-level handshake that connect()
            // waits for. Without this, the socket can be open while the app
            // remains stuck in Connecting until timeout.
            onState(WsState.Ready(event.sessionId))
            // Track last session for resume
            // (gateway.ready usually doesn't carry a session id, but preserve
            // it if a future server version includes one.)
            if (event.sessionId != null) {
                lastSessionId = event.sessionId
            }
        } else if (event.sessionId != null && event.sessionId !in untrackedSessions) {
            lastSessionId = event.sessionId
        }
        emitEvent(event, eventType)
    }

    private fun parseEvent(
        eventType: String,
        sid: String?,
        payload: JsonObject,
    ): GatewayEvent {
        val p = payload
        // Fields are read with asText(): `.jsonPrimitive.content` turned a JSON null into
        // the text "null" (shown as a reply or its reasoning) and threw on an object,
        // which dropped the whole event.
        return when (eventType) {
            "gateway.ready" -> GatewayEvent.GatewayReady(
                sessionId = sid,
                skin = p["skin"]?.let { GatewayEventHelpers.parseSkinMap(it) },
            )
            "gateway.stderr" -> GatewayEvent.GatewayStderr(sid, p["line"].asText() ?: "")
            "gateway.start_timeout" -> GatewayEvent.GatewayStartTimeout(
                sid,
                p["cwd"].asText(),
                p["python"].asText(),
                p["stderr_tail"].asText(),
            )
            "gateway.protocol_error" -> GatewayEvent.GatewayProtocolError(
                sid, p["preview"].asText(),
            )
            "session.info" -> GatewayEvent.SessionInfo(sid, p.toMap())
            "session.title" -> GatewayEvent.SessionTitle(
                sid,
                p["session_id"].sessionIdOrNull() ?: sid.orEmpty(),
                p["title"].asText() ?: "",
            )
            "sessions.changed" -> GatewayEvent.SessionsChanged(sid)
            "message.reaction" -> p["row_id"].asText()?.toLongOrNull()
                ?.let { GatewayEvent.AgentReaction(sid, it, p["role"].asText() ?: "user", p["reactions"]) }
                ?: GatewayEvent.Unknown(sid, eventType, p.toMap())
            "message.start" -> GatewayEvent.MessageStart(sid)
            "message.delta" -> GatewayEvent.MessageDelta(
                sid,
                p["text"].asText() ?: "",
                p["rendered"].asText(),
            )
            "message.interim" -> GatewayEvent.MessageInterim(sid, p["text"].asText() ?: "")
            "message.complete" -> GatewayEvent.MessageComplete(
                sid,
                p["text"].asText() ?: "",
                p["rendered"].asText(),
                p["reasoning"].asText(),
                // `usage: null` or a nested value in it threw here, and the whole
                // message.complete was dropped: the turn never ended on screen.
                (p["usage"] as? JsonObject)
                    ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.let { k to it } }?.toMap(),
                (p["response_previewed"] as? JsonPrimitive)?.booleanOrNull ?: false,
                finalAssistantRowId = (p["persisted_turn"] as? JsonObject)
                    ?.get("final_assistant_row_id").asText()?.toLongOrNull(),
                status = p["status"].asText(),
            )
            "thinking.delta" -> GatewayEvent.ThinkingDelta(sid, p["text"].asText() ?: "")
            "reasoning.delta" -> GatewayEvent.ReasoningDelta(sid, p["text"].asText() ?: "")
            "reasoning.available" -> GatewayEvent.ReasoningAvailable(sid, p["text"].asText())
            "status.update" -> GatewayEvent.StatusUpdate(
                sid,
                p["kind"].asText(),
                p["text"].asText(),
            )
            "tool.start" -> GatewayEvent.ToolStart(
                sid,
                p["tool_id"].asText() ?: "",
                p["name"].asText(),
                // args_text only comes on verbose sessions; every other session sends the raw args.
                (p["args_text"] ?: p["args"]).asText(),
                p["context"].asText(),
                todos = p["todos"]?.let { GatewayEventHelpers.parseTodos(it) },
            )
            // Tools return structured results (browser_exec, web_search, …):
            // `result` and friends may be objects, not strings. Reading them as
            // primitives threw, and the whole event was dropped — the card stayed
            // "running" for good. Take them as text whatever their shape.
            "tool.complete" -> GatewayEvent.ToolComplete(
                sid,
                p["tool_id"].asText() ?: "",
                p["name"].asText(),
                p["result"].asText(),
                p["result_text"].asText(),
                p["summary"].asText(),
                p["duration_s"].asText()?.toDoubleOrNull(),
                p["inline_diff"].asText(),
                error = p["error"].asText(),
                todos = p["todos"]?.let { GatewayEventHelpers.parseTodos(it) },
            )
            "tool.generating" -> GatewayEvent.ToolGenerating(sid, p["name"].asText())
            "tool.progress" -> GatewayEvent.ToolProgress(
                sid,
                p["name"].asText(),
                p["preview"].asText(),
            )
            // Approval / clarify / sudo / secret arrive as server requests
            // (handleServerRequest) on legacy gateways, and as prompt events on
            // canonical v1.0.0 gateways; settled/request.cancel withdraws them.
            "approval.request" -> {
                val promptId = p["prompt_id"].asText().orEmpty()
                val enriched = JsonObject(
                    p + mapOf(
                        "session_id" to JsonPrimitive(sid.orEmpty()),
                        "request_id" to JsonPrimitive(promptId),
                    ),
                )
                ServerRequestParser.parse(promptId, "approval", enriched)
                    ?: GatewayEvent.Unknown(sid, eventType, p.toMap())
            }
            "clarify.request" -> {
                val promptId = p["prompt_id"].asText().orEmpty()
                val enriched = JsonObject(p + ("session_id" to JsonPrimitive(sid.orEmpty())))
                ServerRequestParser.parse(promptId, "clarify", enriched)
                    ?: GatewayEvent.Unknown(sid, eventType, p.toMap())
            }
            "approval.settled" -> GatewayEvent.RequestCancel(
                sid,
                p["prompt_id"].asText() ?: "",
                "approval",
            )
            "clarify.settled" -> GatewayEvent.RequestCancel(
                sid,
                p["prompt_id"].asText() ?: "",
                "clarify",
            )
            "request.cancel" -> GatewayEvent.RequestCancel(
                sid,
                p["id"].asText() ?: "",
                p["method"].asText() ?: "",
            )
            "notification.show" -> GatewayEvent.NotificationShow(
                sid,
                p["key"].asText(),
                p["kind"].asText(),
                p["level"].asText(),
                p["text"].asText(),
                p["ttl_ms"].asText()?.toLongOrNull(),
            )
            "notification.clear" -> GatewayEvent.NotificationClear(
                sid,
                p["key"].asText(),
            )
            "billing.step_up.verification" -> GatewayEvent.BillingStepUpVerification(
                sid,
                p["verification_url"].asText() ?: "",
                p["user_code"].asText(),
            )
            "voice.status" -> GatewayEvent.VoiceStatus(sid, p["state"].asText())
            "voice.transcript" -> GatewayEvent.VoiceTranscript(
                sid,
                p["text"].asText(),
                p["no_speech_limit"].asText() == "true",
            )
            "subagent.spawn_requested", "subagent.start", "subagent.thinking",
            "subagent.tool", "subagent.progress", "subagent.complete" -> GatewayEvent.SubagentEvent(
                // The chat matches on the bare stage (start, complete…); with the
                // prefix left on, no sub-agent card ever appeared.
                sid, eventType.removePrefix("subagent."), p.toMap(),
            )
            "background.complete" -> GatewayEvent.BackgroundComplete(
                sid,
                p["task_id"].asText() ?: "",
                p["text"].asText() ?: "",
            )
            "btw.complete" -> GatewayEvent.BtwComplete(
                sid,
                p["task_id"].asText() ?: "",
                p["text"].asText() ?: "",
                p["question"].asText(),
            )
            "review.summary" -> GatewayEvent.ReviewSummary(sid, p["text"].asText())
            "browser.progress" -> GatewayEvent.BrowserProgress(
                sid,
                p["level"].asText(),
                p["message"].asText(),
            )
            "skin.changed" -> GatewayEvent.SkinChanged(sid, p["skin"]?.let { GatewayEventHelpers.parseSkinMap(it) })
            "dashboard.new_session_requested" -> GatewayEvent.DashboardNewSessionRequested(
                sid, p["reason"].asText(),
            )
            "pet.changed" -> GatewayEvent.PetChanged(
                sid,
                enabled = (p["enabled"] as? JsonPrimitive)?.booleanOrNull ?: false,
                slug = p["slug"].asText(),
                displayName = p["displayName"].asText(),
                spritesheetRevision = p["spritesheetRevision"].asText(),
            )
            "pet.generate.progress" -> GatewayEvent.PetGenerateProgress(
                sid,
                token = p["token"].asText() ?: "",
                count = (p["count"] as? JsonPrimitive)?.intOrNull ?: 0,
                index = (p["index"] as? JsonPrimitive)?.intOrNull,
                dataUri = p["dataUri"].asText(),
            )
            "pet.hatch.progress" -> GatewayEvent.PetHatchProgress(
                sid,
                event = p["event"].asText() ?: "",
                detail = p["detail"].asText(),
                state = p["state"].asText(),
                done = (p["done"] as? JsonPrimitive)?.intOrNull ?: p["done"].asText()?.toIntOrNull(),
                total = (p["total"] as? JsonPrimitive)?.intOrNull ?: p["total"].asText()?.toIntOrNull(),
            )
            "error" -> GatewayEvent.Error(sid, p["message"].asText())
            "todo.updated" -> GatewayEvent.TodoUpdated(
                sid,
                p["todos"]?.let { GatewayEventHelpers.parseTodos(it) } ?: emptyList(),
            )
            else -> GatewayEvent.Unknown(sid, eventType, p.toMap())
        }
    }

    /**
     * Release resources. For a @Singleton with process lifetime this is
     * technically unnecessary (the process exit cleans up), but it makes
     * the class testable and future-proof if the lifetime changes.
     */
    fun close() {
        reconnectJob?.cancel()
        webSocket?.close(1000, "client shutdown")
        webSocket = null
        pendingRequests.values.forEach { it.completeExceptionally(GatewayException("Client closed")) }
        pendingRequests.clear()
        nonTrackingRequestIds.clear()
        canonical.reset()
        scope.cancel()
    }

    companion object {
        private const val INITIAL_RECONNECT_DELAY_MS = 1_000L

        // Capped LOW (Telegram-grade): with the network callback and
        // dial-on-demand carrying the fast paths, the loop is only a safety
        // net — but a 30s ceiling made "it eventually comes back" feel broken.
        private const val MAX_RECONNECT_DELAY_MS = 15_000L

        /** Clamp for the backoff shift: 1s,2s,4s,8s then the 15s ceiling. */
        private const val RECONNECT_BACKOFF_MAX_EXP = 4
        private const val MAX_RECONNECT_WINDOW_MS = 120_000L // 2 minutes

        /** A request this big (an attachment's base64) is answered only once it is uploaded. */
        private const val LARGE_REQUEST_CHARS = 256 * 1024
        private const val LARGE_REQUEST_BASE_MS = 30_000L

        /** The slowest uplink an upload is given time for: 32 KB/s, about 256 kbit/s. */
        private const val MIN_UPLINK_BYTES_PER_S = 32 * 1024L
        private const val MAX_ABANDONED_IDS = 512
    }
}

/**
 * A payload field as text: a string/number as itself, an object or array as its
 * JSON, null/absent as null. For fields the gateway may send either way.
 */
internal fun JsonElement?.asText(): String? = when (this) {
    null, is JsonNull -> null
    is JsonPrimitive -> contentOrNull
    else -> toString()
}

/**
 * A session id the gateway actually gave us, or null: the field absent, JSON null, blank
 * (session-less broadcasts carry ""), or the text "null". `JsonNull` is a `JsonPrimitive`
 * whose `.content` is the four-character string "null", which once sailed into
 * activeSessionId and produced `session.activate session_id='null'` calls against a
 * session that never existed.
 */
internal fun JsonElement?.sessionIdOrNull(): String? =
    (this as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
