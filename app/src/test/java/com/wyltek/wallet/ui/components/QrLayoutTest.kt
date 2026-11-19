package com.wyltek.wallet.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QrLayoutTest {
    @Test fun scaleIsLargestIntegerThatFits() {
        val l = qrLayout(matrixSize = 77, availablePx = 1000)
        assertEquals(12, l.scale)
        assertEquals(77 * 12, l.sizePx)
        assertEquals((1000 - 77 * 12) / 2, l.offsetPx)
    }

    @Test fun exactFitHasNoOffset() {
        val l = qrLayout(50, 500)
        assertEquals(10, l.scale)
        assertEquals(0, l.offsetPx)
    }

    @Test fun neverZeroEvenWhenTooSmall() {
        val l = qrLayout(100, 60)
        assertEquals(1, l.scale)
        assertEquals(0, l.offsetPx)
    }

    @Test fun offsetNeverNegativeAndCodeFitsWhenPossible() {
        for (m in 21..177 step 4) for (a in 200..1400 step 37) {
            val l = qrLayout(m, a)
            assertTrue(l.scale >= 1)
            assertTrue(l.offsetPx >= 0)
            if (a >= m) assertTrue(l.sizePx + 2 * l.offsetPx <= a)
        }
    }
}
