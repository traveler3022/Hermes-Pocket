package com.hermes.android.data

import com.hermes.android.data.speech.SpeechText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTextTest {

    @Test
    fun stripsMarkdownForSpeech() {
        val raw = """
            ## Heading

            **Bold** and *italic* and `inline` and [a link](https://example.com) and https://bare.example/x

            ```kotlin
            val secret = 42
            ```

            - bullet one
            - [x] done task
        """.trimIndent()

        val cleaned = SpeechText.cleanMessageForSpeech(raw)

        assertFalse(cleaned.contains("```"))
        assertFalse(cleaned.contains("https://"))
        assertFalse(cleaned.contains("**"))
        assertFalse(cleaned.contains("`"))
        assertFalse(cleaned.contains("#"))
        assertFalse(cleaned.contains("- "))
        assertTrue(cleaned.contains("Heading"))
        assertTrue(cleaned.contains("Bold"))
        assertTrue(cleaned.contains("a link"))
        assertFalse(cleaned.contains("secret"))
    }

    @Test
    fun splitsSentencesAndKeepsParagraphBreakFlag() {
        val segments = SpeechText.segmentText("First sentence. Second one!\nThird paragraph here?")

        assertEquals(3, segments.size)
        assertEquals("First sentence.", segments[0].text)
        assertEquals("Second one!", segments[1].text)
        assertEquals("Third paragraph here?", segments[2].text)
        assertFalse(segments[0].paragraphBreakBefore)
        assertFalse(segments[1].paragraphBreakBefore)
        assertTrue(segments[2].paragraphBreakBefore)
    }

    @Test
    fun splitsLongTextUnderTheCharacterCap() {
        val long = (1..400).joinToString(" ") { "word$it" }
        val segments = SpeechText.segmentText(long)

        assertTrue(segments.size > 1)
        assertTrue(segments.all { it.text.length <= 800 })
        assertTrue(segments.joinToString(" ") { it.text }.contains("word400"))
    }

    @Test
    fun dropsSegmentsWithoutSpeakableContent() {
        val segments = SpeechText.segmentText("...\n---\n!!!")
        assertTrue(segments.isEmpty())
    }

    @Test
    fun selectionCleanupOnlyTrimsWhitespace() {
        val cleaned = SpeechText.cleanSelectionForSpeech("hello\tworld  \n\n  again")
        assertEquals("hello, world \n again", cleaned)
    }
}
