package io.daytrace.app

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Test

class EditorFormattingTest {
    @Test fun emptyDocumentAndEmptyFinalLine() {
        for (s in listOf("", "a\n")) {
            val input = TextFieldValue(s, TextRange(s.length))
            val changed = prefixLines(input, "• ")
            assertEquals(s + "• ", changed.text)
            assertEquals(TextRange(s.length + 2), changed.selection)
            assertEquals(input, prefixLines(changed, "• "))
        }
    }

    @Test fun selectedLinesExcludeNextLineAndKeepReverseSelection() {
        val input = TextFieldValue("🌊\n山\n川", TextRange(5, 0))
        val changed = prefixLines(input, "│ ")
        assertEquals("│ 🌊\n│ 山\n川", changed.text)
        assertEquals(TextRange(9, 2), changed.selection)
        assertEquals(input, prefixLines(changed, "│ "))
    }

    @Test fun removingPrefixClampsCaretToStartOfLine() {
        val input = TextFieldValue("a\n• b", TextRange(3))
        assertEquals(TextFieldValue("a\nb", TextRange(2)), prefixLines(input, "• "))
    }
}
