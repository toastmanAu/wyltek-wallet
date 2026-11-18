package com.wyltek.wallet.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLimitInputTest {
    @Test fun blankIsInvalid() = assertNull(parseAutoLimitCkb(""))
    @Test fun zeroIsInvalid() = assertNull(parseAutoLimitCkb("0"))
    @Test fun negativeIsInvalid() = assertNull(parseAutoLimitCkb("-1"))
    @Test fun textIsInvalid() = assertNull(parseAutoLimitCkb("abc"))

    @Test fun oneCkbIsOneHundredMillionShannons() = assertEquals(100_000_000L, parseAutoLimitCkb("1"))

    @Test fun largestValueThatFitsIsAccepted() {
        val max = Long.MAX_VALUE / 100_000_000L
        assertEquals(max * 100_000_000L, parseAutoLimitCkb(max.toString()))
    }

    @Test fun valueThatWouldOverflowIsInvalid() {
        assertNull(parseAutoLimitCkb((Long.MAX_VALUE / 100_000_000L + 1).toString()))
        assertNull(parseAutoLimitCkb("99999999999999999999999"))
    }

    // Whole CKB only, as before: the field never accepted fractions (toLongOrNull), and
    // a fraction must not silently become 0 any more.
    @Test fun fractionIsInvalid() {
        assertNull(parseAutoLimitCkb("1.5"))
        assertNull(parseAutoLimitCkb("0.5"))
    }

    @Test fun mintNeedsALimitOnlyWhenSendCkbIsTicked() {
        assertFalse(autoLimitBlocksMint(sendCkbTicked = true, input = "5"))
        assertTrue(autoLimitBlocksMint(sendCkbTicked = true, input = ""))
        assertTrue(autoLimitBlocksMint(sendCkbTicked = true, input = "0"))
        assertFalse(autoLimitBlocksMint(sendCkbTicked = false, input = ""))
    }

    @Test fun errorTextIsTheAgreedSentence() = assertEquals(
        "Enter an auto-approve limit above 0. Sends above it will ask you first.",
        AUTO_LIMIT_ERROR
    )

    // ── cumulative cap ───────────────────────────────────────────────────────
    @Test fun cumulativeBlankIsNoLimit() {
        assertEquals(0L, parseCumulativeCkb(""))
        assertEquals(0L, parseCumulativeCkb("  "))
    }
    @Test fun cumulativeZeroIsNoLimit() = assertEquals(0L, parseCumulativeCkb("0"))
    @Test fun cumulativeFiveCkb() = assertEquals(500_000_000L, parseCumulativeCkb("5"))
    @Test fun cumulativeNegativeIsInvalid() = assertNull(parseCumulativeCkb("-1"))
    @Test fun cumulativeTextAndFractionAreInvalid() {
        assertNull(parseCumulativeCkb("abc"))
        assertNull(parseCumulativeCkb("1.5"))
    }
    @Test fun cumulativeOverflowBoundary() {
        val max = Long.MAX_VALUE / 100_000_000L
        assertEquals(max * 100_000_000L, parseCumulativeCkb(max.toString()))
        assertNull(parseCumulativeCkb((max + 1).toString()))
        assertNull(parseCumulativeCkb("99999999999999999999999"))
    }
    @Test fun cumulativeBlocksMintOnlyWhenSendCkbTicked() {
        assertTrue(cumulativeBlocksMint(true, "-1"))
        assertFalse(cumulativeBlocksMint(true, ""))
        assertFalse(cumulativeBlocksMint(false, "-1"))
    }
}
