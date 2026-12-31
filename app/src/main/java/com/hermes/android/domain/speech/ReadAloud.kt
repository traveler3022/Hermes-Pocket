package com.hermes.android.domain.speech

import kotlinx.coroutines.flow.StateFlow

/** One spoken sentence/segment of a reply. */
data class SpeechSegment(
    val text: String,
    val paragraphBreakBefore: Boolean = false,
)

/** Real-time word-level progress inside the segment being read. */
data class ReadAloudProgress(
    val segmentIndex: Int = 0,
    val wordStart: Int = 0,
    val wordEnd: Int = 0,
)

/** Live playback state of chat Read Aloud. */
data class ReadAloudState(
    /** Message id currently being read, or null when idle. */
    val targetId: String? = null,
    val isPlaying: Boolean = false,
    val isPaused: Boolean = false,
    val isLoading: Boolean = false,
    val speed: Float = 1.0f,
    /** Short line currently being read. */
    val preview: String = "",
    val segmentIndex: Int = 0,
    val segmentCount: Int = 0,
    val segments: List<SpeechSegment> = emptyList(),
    val isFinished: Boolean = false,
) {
    val isActive: Boolean get() = targetId != null && (isPlaying || isPaused || isLoading)
}

/**
 * Reads a chat reply aloud with the phone's TTS engine.
 *
 * Android's [android.speech.tts.TextToSpeech] has no native pause/resume, so text is split into
 * sentences and the active sentence + character offset are tracked, letting pause/resume and live
 * speed changes continue right where they stopped.
 */
interface ReadAloud {
    val state: StateFlow<ReadAloudState>
    val progress: StateFlow<ReadAloudProgress>

    /** Starts reading [rawText] (Markdown is cleaned) for [messageId]. */
    fun playMessage(messageId: String, rawText: String)

    fun pause()

    fun resume()

    /** Stops playback and resets state to idle (keeps the chosen speed). */
    fun stop()

    /** Jumps to [segmentIndex]; plays immediately unless paused and [playIfPaused] is false. */
    fun seekTo(segmentIndex: Int, playIfPaused: Boolean = true)

    /** Changes and persists playback speed; restarts from the current word if playing. */
    fun setSpeed(speed: Float)

    /** Device TTS voices: (id, label) pairs, for a voice picker. */
    suspend fun deviceVoices(): List<Pair<String, String>>

    /** Saves the chosen device voice id (blank = engine default). */
    fun setDeviceVoice(voiceId: String)

    companion object {
        val SPEEDS: List<Float> = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

        /** Formats e.g. 1.0f → "1x", 1.25f → "1.25x", 0.5f → "0.5x". */
        fun formatSpeed(speed: Float): String = when {
            speed == speed.toInt().toFloat() -> "${speed.toInt()}x"
            (speed * 10f) == (speed * 10f).toInt().toFloat() -> "%.1fx".format(java.util.Locale.US, speed)
            else -> "%.2fx".format(java.util.Locale.US, speed)
        }
    }
}
