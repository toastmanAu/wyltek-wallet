package com.wyltek.wallet.logo

import java.security.MessageDigest

/**
 * Encodes a merchant logo into the fixed-layout blob the terminal downloads.
 * Pure JVM: callers scale the image first and hand over ARGB pixel arrays.
 */
object LogoBlob {
    const val SCREEN_W = 240
    const val SCREEN_H = 72
    const val PRINT_W = 384
    const val PRINT_H_MIN = 8
    const val PRINT_H_MAX = 80

    private const val HEADER_SIZE = 16
    private const val SCREEN_BYTES = SCREEN_W * SCREEN_H * 2
    private const val PRINT_ROW_BYTES = PRINT_W / 8

    /** Largest w x h with the source's shape inside the box; never below 1 in either dimension. */
    fun fit(srcW: Int, srcH: Int, boxW: Int, boxH: Int): Pair<Int, Int> {
        require(srcW > 0 && srcH > 0 && boxW > 0 && boxH > 0) { "sizes must be positive" }
        val sw = srcW.toLong()
        val sh = srcH.toLong()
        // Width-limited when the source is relatively wider than the box.
        val widthLimited = sw * boxH >= sh * boxW
        val w: Long
        val h: Long
        if (widthLimited) {
            w = boxW.toLong()
            h = (sh * boxW + sw / 2) / sw
        } else {
            h = boxH.toLong()
            w = (sw * boxH + sh / 2) / sh
        }
        return w.coerceIn(1, boxW.toLong()).toInt() to h.coerceIn(1, boxH.toLong()).toInt()
    }

    /** argb: w x h pixels already scaled by the caller. Composites on black, centres. */
    fun screenPixels(argb: IntArray, w: Int, h: Int): ByteArray {
        require(w in 1..SCREEN_W && h in 1..SCREEN_H && argb.size == w * h) { "bad source size" }
        val out = ByteArray(SCREEN_BYTES)
        val ox = (SCREEN_W - w) / 2
        val oy = (SCREEN_H - h) / 2
        for (y in 0 until h) for (x in 0 until w) {
            val p = argb[y * w + x]
            val a = p ushr 24
            val r = (((p shr 16) and 0xFF) * a + 127) / 255
            val g = (((p shr 8) and 0xFF) * a + 127) / 255
            val b = ((p and 0xFF) * a + 127) / 255
            val v = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
            val o = ((oy + y) * SCREEN_W + ox + x) * 2
            out[o] = (v and 0xFF).toByte()
            out[o + 1] = (v shr 8).toByte()
        }
        return out
    }

    /**
     * Composites on white, then decides each dot by [style]. [threshold] is the Lighter / Darker slider
     * (higher = more black) and [invert] swaps black and white, in every style.
     *  - THRESHOLD: grey = (77 R + 150 G + 29 B) shr 8, black when grey < threshold.
     *  - SOLID: black when the pixel is not paper, whatever its colour: min(R, G, B) < solidCut(threshold).
     *  - SHADED: the grey is shifted by the slider and turned into dots by Floyd-Steinberg error diffusion.
     */
    fun printRows(
        argb: IntArray, w: Int, h: Int, threshold: Int, invert: Boolean, style: PrintStyle = PrintStyle.THRESHOLD,
    ): ByteArray {
        require(w in 1..PRINT_W && h in 1..PRINT_H_MAX && argb.size == w * h) { "bad source size" }
        val rows = maxOf(h, PRINT_H_MIN)
        val out = ByteArray(PRINT_ROW_BYTES * rows)
        val ox = (PRINT_W - w) / 2
        fun mark(x: Int, y: Int) {
            val col = ox + x
            out[y * PRINT_ROW_BYTES + col / 8] =
                (out[y * PRINT_ROW_BYTES + col / 8].toInt() or (0x80 shr (col % 8))).toByte()
        }
        // Per pixel after compositing on white: the grey level and the channel nearest black.
        val grey = IntArray(w * h)
        val minCh = IntArray(w * h)
        for (i in argb.indices) {
            val p = argb[i]
            val a = p ushr 24
            val r = (((p shr 16) and 0xFF) * a + 255 * (255 - a) + 127) / 255
            val g = (((p shr 8) and 0xFF) * a + 255 * (255 - a) + 127) / 255
            val b = ((p and 0xFF) * a + 255 * (255 - a) + 127) / 255
            grey[i] = (77 * r + 150 * g + 29 * b) shr 8
            minCh[i] = minOf(r, g, b)
        }
        when (style) {
            PrintStyle.THRESHOLD ->
                for (y in 0 until h) for (x in 0 until w) if ((grey[y * w + x] < threshold) != invert) mark(x, y)
            PrintStyle.SOLID -> {
                val cut = solidCut(threshold)
                for (y in 0 until h) for (x in 0 until w) if ((minCh[y * w + x] < cut) != invert) mark(x, y)
            }
            PrintStyle.SHADED -> {
                // Sixteenths of a grey level, so the 7/3/5/1 split loses nothing.
                val cur = IntArray(w + 2)
                val next = IntArray(w + 2)
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        var v = (grey[y * w + x] + 128 - threshold).coerceIn(0, 255)
                        if (invert) v = 255 - v
                        val old = v * 16 + cur[x + 1]
                        val black = old < 128 * 16
                        if (black) mark(x, y)
                        val e = (old - if (black) 0 else 255 * 16) / 16
                        cur[x + 2] += e * 7
                        next[x] += e * 3
                        next[x + 1] += e * 5
                        next[x + 2] += e
                    }
                    next.copyInto(cur)
                    next.fill(0)
                }
            }
        }
        return out
    }

    /** SOLID's paper cut-off for a slider value: 32 -> 172, 128 -> 208, 224 -> 244 (off-white paper stays white). */
    fun solidCut(threshold: Int): Int = 160 + threshold * 3 / 8

    /** Header + screen + print rows. Throws IllegalArgumentException on bad sizes. */
    fun assemble(screen: ByteArray, print: ByteArray): ByteArray {
        require(screen.size == SCREEN_BYTES) { "screen must be $SCREEN_BYTES bytes" }
        require(print.size % PRINT_ROW_BYTES == 0) { "print must be whole 48-byte rows" }
        val ph = print.size / PRINT_ROW_BYTES
        require(ph in PRINT_H_MIN..PRINT_H_MAX) { "print height $ph out of range" }
        val out = ByteArray(HEADER_SIZE + SCREEN_BYTES + print.size)
        "BBLG".forEachIndexed { i, c -> out[i] = c.code.toByte() }
        out[4] = 1
        putLe16(out, 6, SCREEN_W)
        putLe16(out, 8, SCREEN_H)
        putLe16(out, 10, PRINT_W)
        putLe16(out, 12, ph)
        screen.copyInto(out, HEADER_SIZE)
        print.copyInto(out, HEADER_SIZE + SCREEN_BYTES)
        return out
    }

    /** First 16 lower-case hex of SHA-256 of the whole blob. */
    fun id(blob: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(blob).take(8).joinToString("") { "%02x".format(it) }

    /** True only for a finished blob: exact header, a print height in range, and a length that matches it. */
    fun isValid(blob: ByteArray): Boolean {
        if (blob.size < HEADER_SIZE) return false
        if (!"BBLG".indices.all { blob[it] == "BBLG"[it].code.toByte() }) return false
        if (blob[4].toInt() != 1 || blob[5].toInt() != 0) return false
        if (le16(blob, 6) != SCREEN_W || le16(blob, 8) != SCREEN_H || le16(blob, 10) != PRINT_W) return false
        if (le16(blob, 14) != 0) return false
        val ph = le16(blob, 12)
        if (ph !in PRINT_H_MIN..PRINT_H_MAX) return false
        return blob.size == HEADER_SIZE + SCREEN_BYTES + PRINT_ROW_BYTES * ph
    }

    fun blackDots(print: ByteArray): Int = print.sumOf { Integer.bitCount(it.toInt() and 0xFF) }

    private fun le16(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun putLe16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = (v shr 8).toByte()
    }
}

/** How the receipt version is made from the picked image. */
enum class PrintStyle {
    /** Everything that is not paper-white prints black: a clean silhouette of a coloured logo. */
    SOLID,
    /** Dark prints, light does not: for a dark logo on a light background. */
    THRESHOLD,
    /** Colours become patterns of dots, so lighter and darker areas stay distinct. */
    SHADED,
}

/** Turns a finished blob back into ARGB pixels, for previews: what the terminal will show and print. */
object LogoPreview {
    /** The 240 x 72 screen region of a valid blob as opaque ARGB. */
    fun screenArgb(blob: ByteArray): IntArray {
        require(LogoBlob.isValid(blob)) { "not a logo blob" }
        val out = IntArray(LogoBlob.SCREEN_W * LogoBlob.SCREEN_H)
        for (i in out.indices) {
            val v = (blob[16 + i * 2].toInt() and 0xFF) or ((blob[17 + i * 2].toInt() and 0xFF) shl 8)
            val r5 = v shr 11
            val g6 = (v shr 5) and 0x3F
            val b5 = v and 0x1F
            val r = (r5 shl 3) or (r5 shr 2)
            val g = (g6 shl 2) or (g6 shr 4)
            val b = (b5 shl 3) or (b5 shr 2)
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    fun printHeight(blob: ByteArray): Int = ((blob[13].toInt() and 0xFF) shl 8) or (blob[12].toInt() and 0xFF)

    /** The print rows as 384 x printHeight ARGB: black dots on white paper. */
    fun printArgb(blob: ByteArray): IntArray {
        require(LogoBlob.isValid(blob)) { "not a logo blob" }
        val rowBytes = LogoBlob.PRINT_W / 8
        val base = 16 + LogoBlob.SCREEN_W * LogoBlob.SCREEN_H * 2
        val out = IntArray(LogoBlob.PRINT_W * printHeight(blob))
        for (i in out.indices) {
            val y = i / LogoBlob.PRINT_W
            val x = i % LogoBlob.PRINT_W
            val bit = (blob[base + y * rowBytes + x / 8].toInt() shr (7 - x % 8)) and 1
            out[i] = if (bit == 1) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        return out
    }
}
