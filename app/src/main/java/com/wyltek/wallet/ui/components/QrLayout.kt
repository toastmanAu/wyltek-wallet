package com.wyltek.wallet.ui.components

/** Whole-pixel placement of a QR matrix: every module is exactly [scale] physical pixels. */
data class QrLayout(val scale: Int, val sizePx: Int, val offsetPx: Int)

/** Largest integer [QrLayout.scale] (at least 1) that fits [matrixSize] modules in [availablePx], centred. */
fun qrLayout(matrixSize: Int, availablePx: Int): QrLayout {
    val scale = (availablePx / matrixSize.coerceAtLeast(1)).coerceAtLeast(1)
    val size = scale * matrixSize
    return QrLayout(scale, size, ((availablePx - size) / 2).coerceAtLeast(0))
}
