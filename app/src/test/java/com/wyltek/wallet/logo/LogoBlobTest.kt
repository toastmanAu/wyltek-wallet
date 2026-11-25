package com.wyltek.wallet.logo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LogoBlobTest {
    private val red = 0xFFFF0000.toInt()
    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()

    private fun px(screen: ByteArray, x: Int, y: Int): Int {
        val o = (y * 240 + x) * 2
        return (screen[o].toInt() and 0xFF) or ((screen[o + 1].toInt() and 0xFF) shl 8)
    }

    private fun bit(print: ByteArray, x: Int, y: Int): Boolean =
        (print[y * 48 + x / 8].toInt() and (0x80 shr (x % 8))) != 0

    @Test fun `shared vector assembles to the pinned length and id`() {
        val screen = ByteArray(34560).also { it[0] = 0x00; it[1] = 0xF8.toByte() }
        val print = ByteArray(48 * 8).also { it[0] = 0x80.toByte() }
        val blob = LogoBlob.assemble(screen, print)
        assertEquals(34960, blob.size)
        assertEquals("31db27e4366f8d40", LogoBlob.id(blob))
    }

    @Test fun `fit keeps the shape inside the box`() {
        assertEquals(240 to 72, LogoBlob.fit(480, 144, 240, 72))
        assertEquals(240 to 24, LogoBlob.fit(1000, 100, 240, 72))
        assertEquals(7 to 72, LogoBlob.fit(100, 1000, 240, 72))
        assertEquals(240 to 1, LogoBlob.fit(3840, 1, 240, 72))
        assertEquals(1 to 72, LogoBlob.fit(1, 3840, 240, 72))
        assertEquals(1 to 80, LogoBlob.fit(10, 1000, 384, 80))
    }

    @Test fun `screen puts a 1x1 red pixel at the centre and nothing elsewhere`() {
        val s = LogoBlob.screenPixels(intArrayOf(red), 1, 1)
        assertEquals(34560, s.size)
        val cx = (240 - 1) / 2
        val cy = (72 - 1) / 2
        assertEquals(0xF800, px(s, cx, cy))
        var others = 0
        for (y in 0 until 72) for (x in 0 until 240) if ((x != cx || y != cy) && px(s, x, y) != 0) others++
        assertEquals(0, others)
    }

    @Test fun `screen transparent is black and white is ffff`() {
        assertEquals(0, LogoBlob.screenPixels(intArrayOf(0), 1, 1).count { it.toInt() != 0 })
        assertEquals(0xFFFF, px(LogoBlob.screenPixels(intArrayOf(white), 1, 1), 119, 35))
    }

    @Test fun `print white has no dots and black fills w by h centred`() {
        assertEquals(0, LogoBlob.blackDots(LogoBlob.printRows(IntArray(20 * 10) { white }, 20, 10, 128, false)))
        val p = LogoBlob.printRows(IntArray(20 * 10) { black }, 20, 10, 128, false)
        assertEquals(200, LogoBlob.blackDots(p))
        assertEquals(48 * 10, p.size)
        val first = (0 until 384).first { bit(p, it, 0) }
        assertEquals((384 - 20) / 2, first)
    }

    @Test fun `invert swaps and keeps the outside white`() {
        val p = LogoBlob.printRows(IntArray(20 * 10) { white }, 20, 10, 128, true)
        assertEquals(200, LogoBlob.blackDots(p))
        val q = LogoBlob.printRows(IntArray(20 * 10) { black }, 20, 10, 128, true)
        assertEquals(0, LogoBlob.blackDots(q))
    }

    @Test fun `a short source is padded to eight rows`() {
        val p = LogoBlob.printRows(IntArray(30 * 5) { black }, 30, 5, 128, false)
        assertEquals(384, p.size)
        assertEquals(150, LogoBlob.blackDots(p))
    }

    @Test fun `threshold moves a mid grey`() {
        val grey = 0xFF808080.toInt()
        assertEquals(1, LogoBlob.blackDots(LogoBlob.printRows(intArrayOf(grey), 1, 1, 129, false)))
        assertEquals(0, LogoBlob.blackDots(LogoBlob.printRows(intArrayOf(grey), 1, 1, 128, false)))
    }

    @Test fun `assemble rejects bad sizes`() {
        val print = ByteArray(48 * 8)
        assertThrows(IllegalArgumentException::class.java) { LogoBlob.assemble(ByteArray(34559), print) }
        for (n in listOf(0, 47, 48 * 81)) {
            assertThrows(IllegalArgumentException::class.java) { LogoBlob.assemble(ByteArray(34560), ByteArray(n)) }
        }
    }

    @Test fun `assemble rejects a non-multiple of 48 that is in range and accepts the limits`() {
        assertThrows(IllegalArgumentException::class.java) { LogoBlob.assemble(ByteArray(34560), ByteArray(48 * 8 + 1)) }
        assertThrows(IllegalArgumentException::class.java) { LogoBlob.assemble(ByteArray(34560), ByteArray(48 * 7)) }
        assertThrows(IllegalArgumentException::class.java) { LogoBlob.assemble(ByteArray(34561), ByteArray(48 * 8)) }
        assertEquals(34560 + 16 + 48 * 80, LogoBlob.assemble(ByteArray(34560), ByteArray(48 * 80)).size)
    }

    @Test fun `print composites transparency over white`() {
        assertEquals(0, LogoBlob.blackDots(LogoBlob.printRows(intArrayOf(0x00000000), 1, 1, 255, false)))
        val half = intArrayOf(0x80000000.toInt())
        assertEquals(1, LogoBlob.blackDots(LogoBlob.printRows(half, 1, 1, 129, false)))
        assertEquals(0, LogoBlob.blackDots(LogoBlob.printRows(half, 1, 1, 120, false)))
    }

    @Test fun `screen composites half transparent white over black to mid grey`() {
        val v = px(LogoBlob.screenPixels(intArrayOf(0x80FFFFFF.toInt()), 1, 1), 119, 35)
        assertEquals(0x8410, v)
    }

    @Test fun `print packs the most significant bit leftmost`() {
        val p = LogoBlob.printRows(intArrayOf(black), 1, 1, 128, false)
        assertEquals(191, (0 until 384).first { bit(p, it, 0) })
        assertEquals(0x01, p[23].toInt() and 0xFF)
    }
}
