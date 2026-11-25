package com.wyltek.wallet.logo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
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

    /**
     * EXIF orientation tag -> (clockwise rotation in degrees, then mirror left-right). Pure.
     * Unknown tags mean upright. Same table as androidx.exifinterface.
     */
    fun exifTransform(tag: Int): Pair<Int, Boolean> = when (tag) {
        2 -> 0 to true
        3 -> 180 to false
        4 -> 180 to true
        5 -> 270 to true
        6 -> 90 to false
        7 -> 90 to true
        8 -> 270 to false
        else -> 0 to false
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
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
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

    /** Applies the camera's orientation; recycles [src] when a new bitmap replaces it. */
    private fun upright(src: Bitmap, tag: Int): Bitmap {
        val (degrees, mirrored) = exifTransform(tag)
        if (degrees == 0 && !mirrored) return src
        val m = Matrix()
        if (degrees != 0) m.postRotate(degrees.toFloat())
        if (mirrored) m.postScale(-1f, 1f)
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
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
