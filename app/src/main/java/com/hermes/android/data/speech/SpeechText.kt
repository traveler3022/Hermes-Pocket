package com.hermes.android.data.speech

import com.hermes.android.domain.speech.SpeechSegment

/**
 * Turns a Markdown reply into natural spoken text and splits it into TTS-safe segments.
 *
 * Ported from AntiGem's ChatReadAloud.kt (GPL-3.0, Santosh Kurmi): text cleaning, sentence
 * splitting and the 800-character cap with clause/word fallbacks.
 */
internal object SpeechText {
    private const val MAX_SEGMENT_CHARS = 800

    private val fencedBacktick = Regex("```[\\s\\S]*?(?:```|$)")
    private val fencedTilde = Regex("~~~[\\s\\S]*?(?:~~~|$)")
    private val mdImage = Regex("!\\[[^\\]]*\\]\\([^)]*\\)")
    private val mdLink = Regex("\\[([^\\]]+)\\]\\([^)]*\\)")
    private val mdRefLink = Regex("\\[([^\\]]+)\\]\\[[^\\]]*\\]")
    private val mdRefDef = Regex("(?m)^\\s*\\[[^\\]]+\\]:\\s*\\S+.*$")
    private val htmlComment = Regex("<!--[\\s\\S]*?-->")
    private val htmlTag = Regex("</?[a-zA-Z][^>]*>")
    private val bareUrl = Regex("(?:https?|file)://\\S+")
    private val tableDivider = Regex("(?m)^\\s*\\|?[\\s:\\-|]+\\|[\\s:\\-|]*$")
    private val headingPrefix = Regex("(?m)^\\s{0,3}#{1,6}\\s+")
    private val blockquotePrefix = Regex("(?m)^\\s*>+\\s?")
    private val horizontalRule = Regex("(?m)^\\s*([-*_])(?:\\s*\\1){2,}\\s*$")
    private val taskBox = Regex("(?m)^\\s*[-*+]\\s+\\[[ xX]\\]\\s+")
    private val bulletPrefix = Regex("(?m)^\\s*[-*•◦+]\\s+")
    private val boldItalic = Regex("\\*{3}([^*\\n]+)\\*{3}")
    private val boldStar = Regex("\\*{2}([^*\\n]+)\\*{2}")
    private val boldUnder = Regex("(?<!\\w)__([^_\\n]+)__(?!\\w)")
    private val italicStar = Regex("\\*([^\\s*][^\\n*]*?[^\\s*]|[^\\s*])\\*")
    private val italicUnder = Regex("(?<!\\w)_([^\\s_][^\\n_]*?[^\\s_]|[^\\s_])_(?!\\w)")
    private val strike = Regex("~~([^~\\n]+)~~")
    private val inlineCode = Regex("`([^`\\n]+)`")
    private val latexDelims = Regex("\\$\\$|\\\\\\[|\\\\\\]|\\\\\\(|\\\\\\)")
    private val sentenceSplit = Regex("(?<=[.!?])(?:\\s+|$)|(?<=[।॥。！？؟])\\s*")
    private val softClauseSplit = Regex("(?<=[,;:])\\s+")

    /** Cleans a full assistant Markdown reply so it sounds natural when spoken. */
    fun cleanMessageForSpeech(raw: String): String {
        if (raw.isBlank()) return ""
        var s = raw
        s = fencedBacktick.replace(s, "\n")
        s = fencedTilde.replace(s, "\n")
        s = mdImage.replace(s, " ")
        s = mdLink.replace(s, "$1")
        s = mdRefLink.replace(s, "$1")
        s = mdRefDef.replace(s, "")
        s = htmlTag.replace(s, " ")
        s = bareUrl.replace(s, " ")
        s = tableDivider.replace(s, "")
        s = s.replace("|", ", ")
        s = horizontalRule.replace(s, "\n")
        s = headingPrefix.replace(s, "")
        s = blockquotePrefix.replace(s, "")
        s = taskBox.replace(s, "")
        s = bulletPrefix.replace(s, "")
        s = boldItalic.replace(s, "$1")
        s = boldStar.replace(s, "$1")
        s = boldUnder.replace(s, "$1")
        s = italicStar.replace(s, "$1")
        s = italicUnder.replace(s, "$1")
        s = strike.replace(s, "$1")
        s = inlineCode.replace(s, "$1")
        s = latexDelims.replace(s, " ")
        s = s.replace("`", "")
        s = s.replace(Regex("[ \\t]+"), " ")
        s = s.replace(Regex(" ?\\n ?"), "\n")
        s = s.replace(Regex("\\n{2,}"), "\n")
        return s.trim()
    }

    /** Light cleanup for text the user explicitly highlighted in the chat feed. */
    fun cleanSelectionForSpeech(raw: String): String {
        if (raw.isBlank()) return ""
        return htmlComment.replace(raw, " ")
            .replace("\t", ", ")
            .replace(Regex("[ ]{2,}"), " ")
            .replace(Regex("\\n{2,}"), "\n")
            .trim()
    }

    /** Splits cleaned text into TTS-safe sentence segments, preserving paragraph breaks. */
    fun segmentText(text: String): List<SpeechSegment> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<SpeechSegment>()
        for (line in text.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            var isFirstInParagraph = out.isNotEmpty()
            val sentences = sentenceSplit.split(trimmed)
            for (sentence in sentences) {
                val s = sentence.trim()
                if (s.isEmpty() || !hasSpeakableContent(s)) continue
                if (s.length <= MAX_SEGMENT_CHARS) {
                    out.add(SpeechSegment(s, paragraphBreakBefore = isFirstInParagraph))
                    isFirstInParagraph = false
                } else {
                    val beforeSize = out.size
                    val pieces = ArrayList<String>()
                    appendBounded(s, pieces)
                    for (piece in pieces) {
                        out.add(SpeechSegment(piece, paragraphBreakBefore = isFirstInParagraph && out.size == beforeSize))
                        isFirstInParagraph = false
                    }
                }
            }
        }
        return out
    }

    private fun hasSpeakableContent(s: String): Boolean = s.any { it.isLetterOrDigit() }

    private fun appendBounded(longText: String, out: MutableList<String>) {
        val clauses = softClauseSplit.split(longText)
        val sb = StringBuilder()
        for (clause in clauses) {
            val c = clause.trim()
            if (c.isEmpty()) continue
            if (c.length > MAX_SEGMENT_CHARS) {
                if (sb.isNotEmpty()) {
                    out.add(sb.toString().trim())
                    sb.clear()
                }
                for (word in c.split(' ')) {
                    if (word.isEmpty()) continue
                    if (sb.length + word.length + 1 > MAX_SEGMENT_CHARS && sb.isNotEmpty()) {
                        out.add(sb.toString().trim())
                        sb.clear()
                    }
                    if (word.length > MAX_SEGMENT_CHARS) {
                        var pos = 0
                        while (pos < word.length) {
                            var end = (pos + MAX_SEGMENT_CHARS).coerceAtMost(word.length)
                            // Don't split a surrogate pair.
                            if (end < word.length && end > pos && word[end].isLowSurrogate() && word[end - 1].isHighSurrogate()) end--
                            out.add(word.substring(pos, end))
                            pos = end
                        }
                    } else {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(word)
                    }
                }
            } else {
                if (sb.length + c.length + 1 > MAX_SEGMENT_CHARS && sb.isNotEmpty()) {
                    out.add(sb.toString().trim())
                    sb.clear()
                }
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(c)
            }
        }
        if (sb.isNotEmpty()) out.add(sb.toString().trim())
    }
}
