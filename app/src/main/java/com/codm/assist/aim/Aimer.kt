package com.codm.assist.aim

import com.codm.assist.AssistConfig
import com.codm.assist.track.Track
import com.codm.assist.track.Tracker
import kotlin.math.hypot

data class AimOutput(
    val target: Track?,
    val targetX: Float,
    val targetY: Float,
    val stepX: Float?,
    val stepY: Float?,
    val errorPx: Float,
    val shouldFire: Boolean
)

/**
 * Computes smoothed aim delta toward the nearest tracked target inside FOV radius,
 * plus 2-frame consecutive lock trigger with cooldown gating.
 */
class Aimer {

    private var prevStepX = 0f
    private var prevStepY = 0f
    private var consecutiveLockFrames = 0
    private var lastFireMs = 0L

    fun step(
        tracks: List<Track>,
        crosshairX: Float,
        crosshairY: Float,
        config: AssistConfig,
        nowMs: Long
    ): AimOutput {
        if (tracks.isEmpty()) {
            resetSmoothAndTrigger()
            return AimOutput(
                target = null,
                targetX = crosshairX,
                targetY = crosshairY,
                stepX = null,
                stepY = null,
                errorPx = Float.MAX_VALUE,
                shouldFire = false
            )
        }

        var nearest: Track? = null
        var nearestErr = Float.MAX_VALUE
        var nearestTx = crosshairX
        var nearestTy = crosshairY

        for (track in tracks) {
            if (!track.confirmed) continue
            val tx = track.predictedX(Tracker.DEFAULT_LEAD_SEC)
            val ty = track.predictedY(Tracker.DEFAULT_LEAD_SEC)
            val err = hypot(tx - crosshairX, ty - crosshairY)
            if (err < nearestErr) {
                nearestErr = err
                nearest = track
                nearestTx = tx
                nearestTy = ty
            }
        }

        if (nearest == null || nearestErr > config.fov) {
            resetSmoothAndTrigger()
            return AimOutput(
                target = null,
                targetX = crosshairX,
                targetY = crosshairY,
                stepX = null,
                stepY = null,
                errorPx = nearestErr,
                shouldFire = false
            )
        }

        val errX = nearestTx - crosshairX
        val errY = nearestTy - crosshairY

        val rawStepX = errX * config.gain
        val rawStepY = errY * config.gain

        val outX = config.smooth * prevStepX + (1f - config.smooth) * rawStepX
        val outY = config.smooth * prevStepY + (1f - config.smooth) * rawStepY

        prevStepX = outX
        prevStepY = outY

        if (nearestErr < config.triggerRadius) {
            consecutiveLockFrames++
        } else {
            consecutiveLockFrames = 0
        }

        val canFire = config.triggerEnabled &&
            consecutiveLockFrames >= REQUIRED_LOCK_FRAMES &&
            (nowMs - lastFireMs) >= config.cooldownMs

        if (canFire) {
            lastFireMs = nowMs
        }

        return AimOutput(
            target = nearest,
            targetX = nearestTx,
            targetY = nearestTy,
            stepX = if (config.aimEnabled) outX else null,
            stepY = if (config.aimEnabled) outY else null,
            errorPx = nearestErr,
            shouldFire = canFire
        )
    }

    fun resetSmoothAndTrigger() {
        prevStepX = 0f
        prevStepY = 0f
        consecutiveLockFrames = 0
    }

    companion object {
        const val REQUIRED_LOCK_FRAMES = 2
    }
}
