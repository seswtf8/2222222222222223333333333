package com.codm.assist.detect

import android.graphics.Bitmap

/**
 * Fast red-channel HSV pre-gate and reusable binary mask generator.
 *
 * Uses OpenCV HSV scale:
 * - Hue: 0..180 (red ranges: 0..10 and 170..180)
 * - Saturation: 0..255 (threshold >= 130)
 * - Value: 0..255 (threshold >= 90)
 *
 * Inference is skipped whenever red pixel area < 900.
 */
class ColorGate(
    private val minRedArea: Int = DEFAULT_MIN_RED_AREA
) {
    data class GateResult(
        val passed: Boolean,
        val redArea: Int,
        val width: Int,
        val height: Int,
        val mask: ByteArray
    )

    private var pixelBuffer = IntArray(0)
    private var maskBuffer = ByteArray(0)

    fun evaluate(bitmap: Bitmap): GateResult {
        val width = bitmap.width
        val height = bitmap.height
        val total = width * height
        if (total <= 0) {
            return GateResult(passed = false, redArea = 0, width = 0, height = 0, mask = maskBuffer)
        }

        if (pixelBuffer.size < total) {
            pixelBuffer = IntArray(total)
        }
        if (maskBuffer.size < total) {
            maskBuffer = ByteArray(total)
        }

        bitmap.getPixels(pixelBuffer, 0, width, 0, 0, width, height)
        return evaluatePixels(pixelBuffer, width, height)
    }

    fun evaluatePixels(pixels: IntArray, width: Int, height: Int): GateResult {
        val total = width * height
        if (maskBuffer.size < total) {
            maskBuffer = ByteArray(total)
        }

        var redCount = 0
        for (i in 0 until total) {
            val argb = pixels[i]
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF

            val isRed = isRedHsv(r, g, b)
            maskBuffer[i] = if (isRed) 1 else 0
            if (isRed) {
                redCount++
            }
        }

        return GateResult(
            passed = redCount >= minRedArea,
            redArea = redCount,
            width = width,
            height = height,
            mask = maskBuffer
        )
    }

    fun isRedHsv(r: Int, g: Int, b: Int): Boolean {
        // V >= 90 and red must be dominant for H in [0..10] or [170..180]
        if (r < MIN_V || r < g || r < b) return false
        val minVal = if (g < b) g else b
        val delta = r - minVal
        if (delta == 0) return false

        // S = (delta * 255) / V >= 130  =>  delta * 255 >= 130 * r
        if (delta * 255 < MIN_S * r) return false

        // When R == max: H_180 = (30 * (G - B)) / delta (mod 180)
        // H in [0..10] or [170..180] holds iff |30 * (G - B)| / delta <= 10  =>  3 * |G - B| <= delta
        val gbDiff = if (g >= b) g - b else b - g
        return gbDiff * 3 <= delta
    }

    companion object {
        const val DEFAULT_MIN_RED_AREA = 900
        private const val MIN_S = 130
        private const val MIN_V = 90
    }
}
