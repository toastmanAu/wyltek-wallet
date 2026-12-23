package com.wyltek.wallet.feedback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

class FeedbackScreenTextTest {
    @Test fun blockReasons() {
        assertNull(blockReason(SubmitBlock.NONE))
        val setup = "Finish terminal set-up first (Terminal → Set-up)."
        assertEquals(setup, blockReason(SubmitBlock.NO_PROFILE))
        assertEquals(setup, blockReason(SubmitBlock.NO_TERMINAL))
        assertEquals(
            "This terminal is not registered for pilot reports. Contact the Blackbox team.",
            blockReason(SubmitBlock.TERMINAL_NOT_ENROLLED)
        )
        assertEquals("Answer at least one question.", blockReason(SubmitBlock.NOTHING_ANSWERED))
        assertEquals("No changes since your last submission.", blockReason(SubmitBlock.NO_CHANGES))
    }

    @Test fun submitLabels() {
        assertEquals("Submit", submitLabel(null))
        assertEquals("Submit an update", submitLabel(1_700_000_000L))
    }

    @Test fun submittedLineUsesGivenZone() {
        val line = submittedLine(0L, Locale.US, TimeZone.getTimeZone("UTC"))
        assertEquals(true, line.startsWith("Submitted Jan 1, 1970, 12:00"))
    }

    @Test fun submittedLineShiftsWithZone() {
        val a = submittedLine(0L, Locale.US, TimeZone.getTimeZone("UTC"))
        val b = submittedLine(0L, Locale.US, TimeZone.getTimeZone("Africa/Nairobi"))
        assertEquals(true, a != b)
        assertEquals(true, b.startsWith("Submitted Jan 1, 1970, 3:00"))
    }
}

class SubmittedLineSuffixTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private fun line(t: String?, c: Boolean) = submittedLine(0L, Locale.US, utc, terminalId = t, changesNotSent = c)
    private val base = submittedLine(0L, Locale.US, utc)

    @Test fun noTerminalNoChanges() = assertEquals(base, line(null, false))
    @Test fun terminalNoChanges() = assertEquals("$base · Terminal t_9", line("t_9", false))
    @Test fun terminalAndChanges() = assertEquals("$base · Terminal t_9 · changes not sent yet", line("t_9", true))
    @Test fun changesWithoutTerminal() = assertEquals("$base · changes not sent yet", line(null, true))
}

class CapTextTest {
    @Test fun underCapUnchanged() = assertEquals("hello", capText("hello"))
    @Test fun emptyStaysEmpty() = assertEquals("", capText(""))
    @Test fun oversizeTruncatedToCap() = assertEquals(2000, capText("a".repeat(2500)).length)
    @Test fun neverSplitsSurrogatePair() {
        val s = "a".repeat(1999) + "😀" + "b"
        val out = capText(s)
        assertEquals(1999, out.length)
        assertEquals(false, out.last().isHighSurrogate())
    }
    @Test fun pairFullyInsideIsKept() {
        val s = "a".repeat(1998) + "😀" + "b"
        assertEquals(2000, capText(s).length)
    }

    @Test fun theNotObservedChipHasAPlainLabel() {
        assertEquals("Didn't use", ratingChipLabel("N/O"))
        assertEquals("3", ratingChipLabel("3"))
    }

    @Test fun theScaleLineUsesTheChipsWording() {
        val scale = "Rating scale 1 = very poor • 5 = excellent • N/O = not observed or not applicable. Use N/O where you cannot judge an item."
        assertEquals(
            "Rating scale 1 = very poor • 5 = excellent • Didn't use = not observed or not applicable. " +
                "Use Didn't use where you cannot judge an item.",
            plainScale(scale)
        )
    }

    @Test fun theFormSaysAnswersAreKept() {
        assertEquals("Your answers are saved on this phone as you go. You can stop and come back later.", ANSWERS_SAVED_NOTE)
    }
}
