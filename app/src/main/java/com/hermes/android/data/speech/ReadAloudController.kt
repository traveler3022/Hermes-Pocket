package com.hermes.android.data.speech

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.hermes.android.domain.speech.ReadAloud
import com.hermes.android.domain.speech.ReadAloudProgress
import com.hermes.android.domain.speech.ReadAloudState
import com.hermes.android.domain.speech.SpeechSegment
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Device TTS implementation of [ReadAloud], ported from AntiGem's ChatReadAloud.kt (GPL-3.0).
 *
 * Android's [TextToSpeech] has no native pause/resume: the reply is split into sentences and the
 * active sentence + character offset are tracked through [UtteranceProgressListener.onRangeStart]
 * so Pause/Resume and live speed changes continue right where they left off. At most
 * [QUEUE_WINDOW] segments are queued in the engine at once, to stay gapless without overflowing
 * OEM queues.
 */
@Singleton
class ReadAloudController @Inject constructor(
    @ApplicationContext private val context: Context,
) : ReadAloud {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private enum class EngineState { IDLE, INITIALIZING, READY }

    private var engineState = EngineState.IDLE
    private var tts: TextToSpeech? = null
    private var configuredVoice: String? = null

    private var activeToken = 0L
    private var prepareJob: Job? = null
    private var segments: List<SpeechSegment> = emptyList()
    private var currentSegmentIndex = 0
    private var currentCharOffset = 0
    private var nextToEnqueue = 0
    private var retriedDeadEngine = false
    private var consecutiveErrors = 0

    private val _state = MutableStateFlow(
        ReadAloudState(speed = prefs.getFloat(KEY_SPEED, 1f).coerceIn(ReadAloud.SPEEDS.first(), ReadAloud.SPEEDS.last())),
    )
    override val state: StateFlow<ReadAloudState> = _state.asStateFlow()

    private val _progress = MutableStateFlow(ReadAloudProgress())
    override val progress: StateFlow<ReadAloudProgress> = _progress.asStateFlow()

    private val focusRequest: AudioFocusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener(
                AudioManager.OnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                        pause()
                    }
                },
                mainHandler,
            )
            .build()
    }

    override fun playMessage(messageId: String, rawText: String) {
        if (rawText.isBlank()) return
        val token: Long
        val engineToStop: TextToSpeech?
        synchronized(lock) {
            prepareJob?.cancel()
            prepareJob = null
            activeToken++
            token = activeToken
            segments = emptyList()
            currentSegmentIndex = 0
            currentCharOffset = 0
            nextToEnqueue = 0
            retriedDeadEngine = false
            consecutiveErrors = 0
            engineToStop = tts
            _state.value = ReadAloudState(
                targetId = messageId,
                isLoading = true,
                speed = _state.value.speed,
            )
            _progress.value = ReadAloudProgress()
        }
        runOnMain { runCatching { engineToStop?.stop() } }

        val job = scope.launch {
            val cleaned = SpeechText.cleanMessageForSpeech(rawText)
            val parts = SpeechText.segmentText(cleaned)
            var empty = false
            val proceed: Boolean = synchronized(lock) {
                if (token != activeToken) return@synchronized false
                if (parts.isEmpty()) {
                    finishPlaybackLocked()
                    empty = true
                    return@synchronized false
                }
                segments = parts
                currentSegmentIndex = 0
                currentCharOffset = 0
                nextToEnqueue = 0
                _state.value = _state.value.copy(
                    isLoading = true,
                    preview = parts.first().text,
                    segmentIndex = 0,
                    segmentCount = parts.size,
                    segments = parts,
                )
                _progress.value = ReadAloudProgress(segmentIndex = 0)
                true
            }
            if (empty || !proceed) return@launch
            runOnMain {
                if (synchronized(lock) { token != activeToken || _state.value.isPaused }) return@runOnMain
                requestAudioFocus()
                startSpeakingOnMain(token)
            }
        }
        synchronized(lock) {
            if (token == activeToken) prepareJob = job else job.cancel()
        }
    }

    override fun pause() {
        val engineToStop: TextToSpeech?
        synchronized(lock) {
            val cur = _state.value
            if (!cur.isActive || cur.isPaused) return
            prepareJob?.cancel()
            prepareJob = null
            activeToken++
            engineToStop = tts
            if (segments.isEmpty()) {
                _state.value = ReadAloudState(speed = cur.speed)
                _progress.value = ReadAloudProgress()
            } else {
                _state.value = cur.copy(isPlaying = false, isPaused = true, isLoading = false)
            }
        }
        abandonAudioFocus()
        runOnMain { runCatching { engineToStop?.stop() } }
    }

    override fun resume() {
        if (_state.value.isFinished) {
            seekTo(0)
            return
        }
        val token: Long
        synchronized(lock) {
            val cur = _state.value
            if (!cur.isPaused || segments.isEmpty()) return
            activeToken++
            token = activeToken
            retriedDeadEngine = false
            val ready = engineState == EngineState.READY && tts != null
            _state.value = cur.copy(
                isPlaying = ready,
                isPaused = false,
                isLoading = !ready,
                preview = segments.getOrNull(currentSegmentIndex)?.text ?: cur.preview,
            )
        }
        requestAudioFocus()
        runOnMain { startSpeakingOnMain(token) }
    }

    override fun stop() {
        val engineToStop: TextToSpeech?
        synchronized(lock) {
            prepareJob?.cancel()
            prepareJob = null
            activeToken++
            segments = emptyList()
            currentSegmentIndex = 0
            currentCharOffset = 0
            nextToEnqueue = 0
            retriedDeadEngine = false
            consecutiveErrors = 0
            engineToStop = tts
            val speed = _state.value.speed
            if (_state.value.isActive) {
                _state.value = ReadAloudState(speed = speed)
                _progress.value = ReadAloudProgress()
            }
        }
        abandonAudioFocus()
        runOnMain {
            runCatching { engineToStop?.stop() }
            runCatching { engineToStop?.setSpeechRate(_state.value.speed) }
        }
    }

    override fun seekTo(segmentIndex: Int, playIfPaused: Boolean) {
        val tokenToSpeak: Long?
        val engineToStop: TextToSpeech?
        synchronized(lock) {
            val cur = _state.value
            if (!cur.isActive || segments.isEmpty()) return
            val targetIdx = segmentIndex.coerceIn(0, segments.lastIndex)
            activeToken++
            currentSegmentIndex = targetIdx
            currentCharOffset = 0
            nextToEnqueue = 0
            retriedDeadEngine = false
            consecutiveErrors = 0
            val text = segments[targetIdx].text
            _progress.value = ReadAloudProgress(segmentIndex = targetIdx)
            if (cur.isPaused && !playIfPaused) {
                tokenToSpeak = null
                engineToStop = tts
                _state.value = cur.copy(isFinished = false, preview = text, segmentIndex = targetIdx)
            } else {
                tokenToSpeak = activeToken
                engineToStop = null
                val ready = engineState == EngineState.READY && tts != null
                _state.value = cur.copy(
                    isFinished = false,
                    isPlaying = ready,
                    isPaused = false,
                    isLoading = !ready,
                    preview = text,
                    segmentIndex = targetIdx,
                )
            }
        }
        if (tokenToSpeak != null) {
            if (!_state.value.isPaused) requestAudioFocus()
            runOnMain { startSpeakingOnMain(tokenToSpeak) }
        } else {
            runOnMain { runCatching { engineToStop?.stop() } }
        }
    }

    override fun setSpeed(speed: Float) {
        val clamped = speed.coerceIn(ReadAloud.SPEEDS.first(), ReadAloud.SPEEDS.last())
        val tokenToRestart: Long?
        synchronized(lock) {
            prefs.edit().putFloat(KEY_SPEED, clamped).apply()
            val cur = _state.value
            if (cur.speed == clamped) return
            if (cur.isPlaying && segments.isNotEmpty()) {
                activeToken++
                tokenToRestart = activeToken
                retriedDeadEngine = false
                _state.value = cur.copy(speed = clamped)
            } else {
                tokenToRestart = null
                _state.value = cur.copy(speed = clamped)
            }
        }
        if (tokenToRestart != null) {
            runOnMain { startSpeakingOnMain(tokenToRestart) }
        }
    }

    override suspend fun deviceVoices(): List<Pair<String, String>> {
        val engine = withTimeoutOrNull(10_000) { runCatching { awaitEngine() }.getOrNull() }
            ?: return emptyList()
        return try {
            runCatching {
                engine.voices.orEmpty()
                    .map { v -> v.name to "${v.locale.displayName} · ${v.name}" }
                    .sortedBy { it.first }
            }.getOrDefault(emptyList())
        } finally {
            runCatching { engine.shutdown() }
        }
    }

    /** Creates a short-lived engine for the voice list and waits for its init callback. */
    private suspend fun awaitEngine(): TextToSpeech? = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { cont ->
            val ref = AtomicReference<TextToSpeech?>()
            val engine = TextToSpeech(context.applicationContext) { status ->
                // Post so the constructor returns and `ref` is set first, even if an OEM engine
                // invokes the listener synchronously inside the constructor.
                mainHandler.post {
                    val instance = ref.get()
                    if (status != TextToSpeech.SUCCESS) runCatching { instance?.shutdown() }
                    if (cont.isActive) cont.resume(if (status == TextToSpeech.SUCCESS) instance else null)
                }
            }
            ref.set(engine)
            cont.invokeOnCancellation { runCatching { engine.shutdown() } }
        }
    }

    override fun setDeviceVoice(voiceId: String) {
        val trimmed = voiceId.trim()
        val tokenToRestart: Long?
        synchronized(lock) {
            prefs.edit().putString(KEY_VOICE, trimmed).apply()
            if (_state.value.isPlaying && segments.isNotEmpty()) {
                activeToken++
                tokenToRestart = activeToken
                retriedDeadEngine = false
            } else {
                tokenToRestart = null
            }
        }
        if (tokenToRestart != null) {
            runOnMain { startSpeakingOnMain(tokenToRestart) }
        }
    }

    // ------------------------------------------------------------------ internal playback

    /** All engine transitions run on the main thread. */
    private fun startSpeakingOnMain(token: Long) {
        val engine: TextToSpeech?
        val needInit: Boolean
        synchronized(lock) {
            if (token != activeToken) return
            when {
                engineState == EngineState.READY && tts != null -> {
                    engine = tts
                    needInit = false
                }
                engineState == EngineState.INITIALIZING -> return
                else -> {
                    engine = null
                    needInit = true
                    engineState = EngineState.INITIALIZING
                }
            }
        }

        if (needInit) {
            try {
                var instance: TextToSpeech? = null
                instance = TextToSpeech(context.applicationContext) { status ->
                    // Post so the constructor returns and `instance` is assigned first, even if
                    // an OEM engine invokes the listener synchronously inside the constructor.
                    mainHandler.post { onEngineInitialized(instance, status) }
                }
                synchronized(lock) { tts = instance }
            } catch (t: Throwable) {
                Timber.w(t, "[ReadAloud] TextToSpeech creation failed")
                onEngineInitFailed()
            }
            return
        }

        if (engine != null) {
            if (configuredVoice != savedVoiceId()) applySavedVoice(engine)
            enqueueFromSavedPositionOnMain(engine, token)
        }
    }

    private fun savedVoiceId(): String =
        synchronized(lock) { prefs.getString(KEY_VOICE, "").orEmpty().trim() }

    private fun onEngineInitialized(instance: TextToSpeech?, status: Int) {
        if (status != TextToSpeech.SUCCESS || instance == null) {
            Timber.w("[ReadAloud] TextToSpeech init failed with status=%s", status)
            runCatching { instance?.shutdown() }
            onEngineInitFailed()
            return
        }

        runCatching {
            instance.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
        }
        instance.setOnUtteranceProgressListener(utteranceListener)

        val tokenToSpeak: Long?
        synchronized(lock) {
            if (tts !== instance) {
                runCatching { instance.shutdown() }
                return
            }
            engineState = EngineState.READY
            val cur = _state.value
            if (cur.isActive && !cur.isPaused && segments.isNotEmpty()) {
                _state.value = cur.copy(isPlaying = true, isLoading = false)
                tokenToSpeak = activeToken
            } else {
                tokenToSpeak = null
            }
        }
        applySavedVoice(instance)

        if (tokenToSpeak != null) {
            enqueueFromSavedPositionOnMain(instance, tokenToSpeak)
        }
    }

    private fun applySavedVoice(engine: TextToSpeech) {
        val saved = savedVoiceId()
        val voice = if (saved.isEmpty()) null else engine.voices?.firstOrNull { it.name == saved }
        if (voice != null) runCatching { engine.setVoice(voice) }
        configuredVoice = saved
    }

    private fun onEngineInitFailed() {
        val reset: Boolean
        synchronized(lock) {
            tts = null
            engineState = EngineState.IDLE
            reset = segments.isNotEmpty()
            if (reset) {
                activeToken++
                segments = emptyList()
                currentSegmentIndex = 0
                currentCharOffset = 0
                nextToEnqueue = 0
                val speed = _state.value.speed
                if (_state.value.isActive) {
                    _state.value = ReadAloudState(speed = speed)
                }
                _progress.value = ReadAloudProgress()
            }
        }
        if (reset) abandonAudioFocus()
    }

    private class EnqueuePlan(
        val firstSlice: String,
        val firstIdx: Int,
        val firstOffset: Int,
        val extraSegments: List<Pair<Int, String>>,
        val speed: Float,
    )

    private fun enqueueFromSavedPositionOnMain(engine: TextToSpeech, token: Long) {
        val plan: EnqueuePlan? = synchronized(lock) {
            if (token != activeToken || segments.isEmpty()) return
            var segIdx = currentSegmentIndex.coerceIn(0, segments.lastIndex)
            var offset = currentCharOffset.coerceIn(0, segments[segIdx].text.length)

            // Trailing whitespace/end of a segment: move on to the next segment.
            while (segIdx < segments.size && segments[segIdx].text.substring(offset).isBlank()) {
                segIdx++
                offset = 0
            }
            if (segIdx >= segments.size) {
                finishPlaybackLocked()
                return@synchronized null
            }

            currentSegmentIndex = segIdx
            currentCharOffset = offset
            val segText = segments[segIdx].text
            val firstSlice = segText.substring(offset)
            val extraSegments = ArrayList<Pair<Int, String>>(QUEUE_WINDOW)
            nextToEnqueue = segIdx + 1
            while (nextToEnqueue < segments.size && nextToEnqueue < segIdx + QUEUE_WINDOW) {
                extraSegments.add(nextToEnqueue to segments[nextToEnqueue].text)
                nextToEnqueue++
            }
            val speed = _state.value.speed
            _state.value = _state.value.copy(
                isPlaying = true,
                isPaused = false,
                isLoading = false,
                preview = segText,
                segmentIndex = segIdx,
                segmentCount = segments.size,
            )
            _progress.value = ReadAloudProgress(segmentIndex = segIdx, wordStart = offset, wordEnd = offset)
            EnqueuePlan(firstSlice, segIdx, offset, extraSegments, speed)
        }

        if (plan == null) {
            abandonAudioFocus()
            return
        }

        runCatching { engine.setSpeechRate(plan.speed) }
        val firstResult = runCatching {
            engine.speak(plan.firstSlice, TextToSpeech.QUEUE_FLUSH, null, utteranceId(token, plan.firstIdx, plan.firstOffset))
        }.getOrDefault(TextToSpeech.ERROR)

        if (firstResult != TextToSpeech.SUCCESS) {
            Timber.w("[ReadAloud] TTS speak refused (%s); recreating engine once", firstResult)
            handleDeadEngineOnMain(engine, token)
            return
        }

        for ((idx, text) in plan.extraSegments) {
            runCatching {
                engine.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId(token, idx, 0))
            }
        }
    }

    private fun handleDeadEngineOnMain(dead: TextToSpeech, token: Long) {
        val shouldRetry: Boolean
        synchronized(lock) {
            if (token != activeToken) return
            if (tts === dead) {
                tts = null
                engineState = EngineState.IDLE
            }
            shouldRetry = !retriedDeadEngine
            retriedDeadEngine = true
            if (shouldRetry) {
                _state.value = _state.value.copy(isPlaying = false, isLoading = true)
            }
        }
        runCatching { dead.shutdown() }
        if (shouldRetry) {
            startSpeakingOnMain(token)
        } else {
            onEngineInitFailed()
        }
    }

    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            val parsed = parseUtteranceId(utteranceId) ?: return
            synchronized(lock) {
                if (parsed.token != activeToken) return
                if (parsed.segmentIndex !in segments.indices) return
                consecutiveErrors = 0
                currentSegmentIndex = parsed.segmentIndex
                currentCharOffset = parsed.baseOffset
                val cur = _state.value
                if (cur.isActive && !cur.isPaused) {
                    _state.value = cur.copy(
                        isPlaying = true,
                        isLoading = false,
                        preview = segments[parsed.segmentIndex].text,
                        segmentIndex = parsed.segmentIndex,
                        segmentCount = segments.size,
                    )
                    _progress.value = ReadAloudProgress(
                        segmentIndex = parsed.segmentIndex,
                        wordStart = parsed.baseOffset,
                        wordEnd = parsed.baseOffset,
                    )
                }
            }
        }

        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
            val parsed = parseUtteranceId(utteranceId) ?: return
            synchronized(lock) {
                if (parsed.token != activeToken) return
                val seg = segments.getOrNull(parsed.segmentIndex)?.text ?: return
                val wStart = (parsed.baseOffset + start).coerceIn(0, seg.length)
                val wEnd = (parsed.baseOffset + end).coerceIn(wStart, seg.length)
                currentSegmentIndex = parsed.segmentIndex
                currentCharOffset = wStart
                _progress.value = ReadAloudProgress(
                    segmentIndex = parsed.segmentIndex,
                    wordStart = wStart,
                    wordEnd = wEnd,
                )
            }
        }

        override fun onDone(utteranceId: String?) {
            val parsed = parseUtteranceId(utteranceId) ?: return
            var nextPair: Pair<Int, String>? = null
            var finished = false
            synchronized(lock) {
                if (parsed.token != activeToken) return
                consecutiveErrors = 0
                if (parsed.segmentIndex >= segments.lastIndex) {
                    finishPlaybackLocked()
                    finished = true
                } else {
                    if (currentSegmentIndex <= parsed.segmentIndex) {
                        currentSegmentIndex = parsed.segmentIndex + 1
                        currentCharOffset = 0
                    }
                    if (nextToEnqueue < segments.size) {
                        nextPair = nextToEnqueue to segments[nextToEnqueue].text
                        nextToEnqueue++
                    }
                }
            }
            if (finished) {
                abandonAudioFocus()
            } else {
                nextPair?.let { (idx, text) ->
                    runOnMain {
                        val engine = synchronized(lock) { if (parsed.token == activeToken) tts else null }
                        if (engine != null) {
                            runCatching { engine.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId(parsed.token, idx, 0)) }
                        }
                    }
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = handleError(utteranceId)

        override fun onError(utteranceId: String?, errorCode: Int) = handleError(utteranceId)

        private fun handleError(utteranceId: String?) {
            val parsed = parseUtteranceId(utteranceId) ?: return
            var nextPair: Pair<Int, String>? = null
            var finished = false
            synchronized(lock) {
                if (parsed.token != activeToken) return
                consecutiveErrors++
                if (parsed.segmentIndex >= segments.lastIndex || consecutiveErrors >= 2) {
                    finishPlaybackLocked()
                    finished = true
                } else {
                    if (currentSegmentIndex <= parsed.segmentIndex) {
                        currentSegmentIndex = parsed.segmentIndex + 1
                        currentCharOffset = 0
                    }
                    if (nextToEnqueue < segments.size) {
                        nextPair = nextToEnqueue to segments[nextToEnqueue].text
                        nextToEnqueue++
                    }
                }
            }
            if (finished) {
                abandonAudioFocus()
            } else {
                nextPair?.let { (idx, text) ->
                    runOnMain {
                        val engine = synchronized(lock) { if (parsed.token == activeToken) tts else null }
                        if (engine != null) {
                            runCatching { engine.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId(parsed.token, idx, 0)) }
                        }
                    }
                }
            }
        }
    }

    private fun finishPlaybackLocked() {
        activeToken++
        segments = emptyList()
        currentSegmentIndex = 0
        currentCharOffset = 0
        nextToEnqueue = 0
        retriedDeadEngine = false
        consecutiveErrors = 0
        _state.value = ReadAloudState(speed = _state.value.speed)
        _progress.value = ReadAloudProgress()
    }

    private data class ParsedUtterance(val token: Long, val segmentIndex: Int, val baseOffset: Int)

    private fun utteranceId(token: Long, segmentIndex: Int, baseOffset: Int): String =
        "ra_${token}_${segmentIndex}_${baseOffset}"

    private fun parseUtteranceId(id: String?): ParsedUtterance? {
        if (id == null || !id.startsWith("ra_")) return null
        val parts = id.split('_')
        if (parts.size != 4) return null
        val token = parts[1].toLongOrNull() ?: return null
        val seg = parts[2].toIntOrNull() ?: return null
        val off = parts[3].toIntOrNull() ?: return null
        return ParsedUtterance(token, seg, off)
    }

    // ------------------------------------------------------------------ audio focus

    private fun requestAudioFocus() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            am.abandonAudioFocusRequest(focusRequest)
            am.requestAudioFocus(focusRequest)
        }
    }

    private fun abandonAudioFocus() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { am.abandonAudioFocusRequest(focusRequest) }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private companion object {
        const val PREFS_NAME = "read_aloud_prefs"
        const val KEY_SPEED = "read_aloud_speed"
        const val KEY_VOICE = "read_aloud_voice"
        /** Keep at most 2 segments queued in Android TTS: gapless without overflowing OEM queues. */
        const val QUEUE_WINDOW = 2
    }
}
