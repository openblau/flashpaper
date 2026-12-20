package com.joeblau.flashpaper.feature.messages

import org.junit.Assert.assertEquals
import org.junit.Test

class MessagesCaptionOverflowTest {

    @Test
    fun captionThatRewrapsPastTheLimitCanStillBeShortened() {
        val fourLines = "A caption that fit in four lines before the viewport narrowed"
        // The draft caption was accepted while it rendered within the limit...
        val editor = FlashEditorDraftState().updateCaption(fourLines, renderedLineCount = 4)
        assertEquals(fourLines, editor.editState.text.text)

        // ...then the viewport narrowed and it now renders 5 lines. Backspace must still work.
        val shortened = editor.updateCaption(fourLines.dropLast(1), renderedLineCount = 5)
        assertEquals(fourLines.dropLast(1), shortened.editState.text.text)

        // Growing the overflowing caption, or adding a hard line break, stays rejected.
        assertEquals(shortened, shortened.updateCaption(fourLines, renderedLineCount = 5))
        assertEquals(
            shortened,
            shortened.updateCaption(fourLines.dropLast(3) + "\n", renderedLineCount = 5),
        )
        // Same-length replacements that overflow stay rejected too.
        assertEquals(
            shortened,
            shortened.updateCaption(fourLines.dropLast(2) + "W", renderedLineCount = 5),
        )
    }
}
