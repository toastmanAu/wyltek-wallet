package com.wyltek.wallet.logo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri

/** Android-side loading of a picked image: a bounded decode, then the two scaled pixel arrays. */
object LogoImage {
    private const val MAX_DECODED_SIDE = 1024
    private const val MAX_DECLARED_SIDE = 16384

    class Scaled(
        val screen: IntArray, val sw: Int, val sh: Int,
        val print: IntArray, val pw: Int, val ph: Int,
    )

    /** inSampleSize so that neither decoded side exceeds 1024. Pure. Non-positive input gives 1. */
    fun sampleSize(declaredW: Int, declaredH: Int): Int {
        if (declaredW <= 0 || declaredH <= 0) return 1
        var s = 1
        while (ceilDiv(declaredW, s) > MAX_DECODED_SIDE || ceilDiv(declaredH, s) > MAX_DECODED_SIDE) s *= 2
        return s
    }

    class Oriented(val argb: IntArray, val w: Int, val h: Int)

    /**
     * Pixels of an image stored with EXIF orientation [tag], returned as the viewer should see them.
     * Pure. Unknown tags (0, 9, ...) leave the image unchanged. For each output pixel (ox, oy) the
     * source pixel is picked directly, so there is no rotate/mirror ordering to get wrong.
     */
    fun orient(argb: IntArray, w: Int, h: Int, tag: Int): Oriented {
        require(w > 0 && h > 0 && argb.size == w * h) { "bad source size" }
        if (tag !in 2..8) return Oriented(argb, w, h)
        val swap = tag >= 5
        val ow = if (swap) h else w
        val oh = if (swap) w else h
        val out = IntArray(ow * oh)
        for (oy in 0 until oh) for (ox in 0 until ow) {
            val (x, y) = when (tag) {
                2 -> (w - 1 - ox) to oy
                3 -> (w - 1 - ox) to (h - 1 - oy)
                4 -> ox to (h - 1 - oy)
                5 -> oy to ox
                6 -> oy to (h - 1 - ox)
                7 -> (w - 1 - oy) to (h - 1 - ox)
                else -> (w - 1 - oy) to ox // 8
            }
            out[oy * ow + ox] = argb[y * w + x]
        }
        return Oriented(out, ow, oh)
    }

    private fun ceilDiv(a: Int, b: Int): Int = (a + b - 1) / b

    /** Blocking; call off the main thread. Null on any failure. */
    fun load(context: Context, uri: Uri): Scaled? {
        var decoded: Bitmap? = null
        return try {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            // decodeStream returns null when only bounds are asked for, so the stream itself is the check.
            val stream = resolver.openInputStream(uri) ?: return null
            stream.use { BitmapFactory.decodeStream(it, null, bounds) }
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0 || w > MAX_DECLARED_SIDE || h > MAX_DECLARED_SIDE) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(w, h)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
            decoded = upright(decoded, orientationOf(context, uri))
            val (sw, sh) = LogoBlob.fit(decoded.width, decoded.height, LogoBlob.SCREEN_W, LogoBlob.SCREEN_H)
            val (pw, ph) = LogoBlob.fit(decoded.width, decoded.height, LogoBlob.PRINT_W, LogoBlob.PRINT_H_MAX)
            Scaled(pixels(decoded, sw, sh), sw, sh, pixels(decoded, pw, ph), pw, ph)
        } catch (e: Exception) {
            logLogoFailure("load", e)
            null
        } catch (e: OutOfMemoryError) {
            logLogoFailure("load", e)
            null
        } finally {
            decoded?.recycle()
        }
    }

    private fun orientationOf(context: Context, uri: Uri): Int = try {
        context.contentResolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    /** Applies the camera's orientation through [orient]; recycles [src] when a new bitmap replaces it. */
    private fun upright(src: Bitmap, tag: Int): Bitmap {
        if (tag !in 2..8) return src
        val px = IntArray(src.width * src.height)
        src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
        val o = orient(px, src.width, src.height, tag)
        src.recycle()
        return Bitmap.createBitmap(o.argb, o.w, o.h, Bitmap.Config.ARGB_8888)
    }

    private fun pixels(src: Bitmap, w: Int, h: Int): IntArray {
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        try {
            val out = IntArray(w * h)
            scaled.getPixels(out, 0, w, 0, 0, w, h)
            return out
        } finally {
            if (scaled !== src) scaled.recycle()
        }
    }
}
