package com.codm.assist.aim

import com.codm.assist.inject.Injector
import kotlinx.coroutines.delay
import timber.log.Timber

/**
 * Runs a 300px horizontal drag over 300ms using the active Injector and computes
 * the calibrated aim gain from the user-reported rotation angle in degrees.
 */
class Calibrator {

    suspend fun runHorizontalDrag(
        injector: Injector,
        startX: Float,
        startY: Float
    ): Boolean {
        return try {
            val pointerId = CALIBRATION_POINTER_ID
            val steps = DRAG_STEPS
            val stepDelayMs = DRAG_DURATION_MS / steps
            val dxPerStep = DRAG_DISTANCE_PX / steps.toFloat()

            injector.down(pointerId, startX, startY)
            for (i in 1..steps) {
                delay(stepDelayMs)
                injector.move(pointerId, startX + dxPerStep * i, startY)
            }
            injector.up(pointerId)
            true
        } catch (t: Throwable) {
            Timber.e(t, "Calibration drag failed")
            false
        }
    }

    fun computeGainFromDegrees(
        measuredDegrees: Float,
        screenWidthPx: Int
    ): Float {
        if (measuredDegrees <= 0.5f || screenWidthPx <= 0) {
            return 0.2f
        }
        // Estimate horizontal FOV (~70 degrees on mobile landscape).
        // 1px screen error ~= (70 / screenWidthPx) degrees;
        // 1 degree rotation requires (300 / measuredDegrees) drag pixels.
        val degPerPixelOnScreen = ASSUMED_HORIZONTAL_FOV_DEG / screenWidthPx.toFloat()
        val pxDragPerDeg = DRAG_DISTANCE_PX / measuredDegrees
        val fullStepGain = degPerPixelOnScreen * pxDragPerDeg
        // Apply 0.35 stability damping so convergence stays critically damped without oscillation
        return (fullStepGain * STABILITY_DAMPING).coerceIn(0.05f, 0.85f)
    }

    companion object {
        const val DRAG_DISTANCE_PX = 300f
        const val DRAG_DURATION_MS = 300L
        private const val DRAG_STEPS = 20
        private const val CALIBRATION_POINTER_ID = 0
        private const val ASSUMED_HORIZONTAL_FOV_DEG = 70f
        private const val STABILITY_DAMPING = 0.35f
    }
}
