package com.wyltek.wallet.ui.components

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** Quiet zone, in modules, drawn as part of the code (the QR spec asks for 4). */
const val QR_QUIET_MODULES: Int = 4

/**
 * The code at exactly one pixel per module, quiet zone included, pure black on pure white. Low error correction keeps
 * the module count (and so the pixel density the scanner has to resolve) as small as the content allows.
 */
fun generateQrModuleBitmap(content: String): Bitmap? {
    return try {
        val hints = mapOf(
            EncodeHintType.MARGIN to QR_QUIET_MODULES,
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
        )
        val m = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
        val pixels = IntArray(m.width * m.height) { i -> if (m.get(i % m.width, i / m.width)) Color.BLACK else Color.WHITE }
        Bitmap.createBitmap(pixels, m.width, m.height, Bitmap.Config.ARGB_8888)
    } catch (e: Exception) {
        null
    }
}

/** Kept for callers that want a plain bitmap; now sharp, integer-scaled modules. */
fun generateQrCodeBitmap(content: String, sizePx: Int = 512): Bitmap? {
    val modules = generateQrModuleBitmap(content) ?: return null
    val l = qrLayout(modules.width, sizePx)
    val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    out.eraseColor(Color.WHITE)
    val scaled = Bitmap.createScaledBitmap(modules, l.sizePx, l.sizePx, false)
    android.graphics.Canvas(out).drawBitmap(scaled, l.offsetPx.toFloat(), l.offsetPx.toFloat(), null)
    return out
}

@Composable
fun QrCodeImage(
    content: String,
    modifier: Modifier = Modifier.size(200.dp)
) {
    val modules = remember(content) { generateQrModuleBitmap(content) } ?: return
    val image = remember(modules) { modules.asImageBitmap() }
    // Draw at the largest whole-pixel scale with nearest-neighbour so no module straddles a pixel boundary.
    Canvas(modifier = modifier) {
        val avail = minOf(size.width, size.height).toInt()
        val l = qrLayout(modules.width, avail)
        drawRect(androidx.compose.ui.graphics.Color.White)
        drawImage(
            image = image,
            srcSize = IntSize(modules.width, modules.height),
            dstOffset = IntOffset(l.offsetPx, l.offsetPx),
            dstSize = IntSize(l.sizePx, l.sizePx),
            filterQuality = FilterQuality.None,
        )
    }
}
