package com.wyltek.wallet.feedback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

class FeedbackScreenTextTest {
    @Test fun blockReasons() {
        assertNull(blockReason(SubmitBlock.NONE))
        val setup = "Finish terminal setup first (Settings → Set up terminal)."
        assertEquals(setup, blockReason(SubmitBlock.NO_PROFILE))
        assertEquals(setup, blockReason(SubmitBlock.NO_TERMINAL))
        assertEquals(
            "This terminal is not registered for pilot reports. Contact the Blackbox team.",
            blockReason(SubmitBlock.TERMINAL_NOT_ENROLLED)
        )
        assertEquals("Answer at least one question.", blockReason(SubmitBlock.NOTHING_ANSWERED))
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
