package com.codm.assist.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.codm.assist.track.Track
import java.util.Locale

/**
 * Full-screen non-blocking HUD overlay.
 * - TYPE_APPLICATION_OVERLAY
 * - FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN
 * - LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
 * - Cyan (#00E5FF) 2px strokes, alpha 180 default so captured overlay never trips the red ColorGate.
 */
class OverlayView(context: Context) : View(context) {

    data class HudState(
        val fovRadiusPx: Float = 220f,
        val gain: Float = 0.2f,
        val fps: Float = 0f,
        val modeLabel: String = "FALLBACK",
        val backendLabel: String = "Shizuku",
        val opacity: Float = 0.706f,
        val paused: Boolean = false,
        val tracks: List<Track> = emptyList(),
        val selectedTargetX: Float? = null,
        val selectedTargetY: Float? = null,
        val warningText: String? = null
    )

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var attached = false

    @Volatile
    private var hudState = HudState()

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CYAN_COLOR
        style = Paint.Style.STROKE
        strokeWidth = 2f
        alpha = DEFAULT_ALPHA
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CYAN_COLOR
        textSize = 28f
        alpha = DEFAULT_ALPHA
    }

    private val warningBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 11, 15, 20)
        style = Paint.Style.FILL
    }

    private val warningTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 193, 7) // Amber (outside red HSV gate range)
        textSize = 26f
        textAlign = Paint.Align.CENTER
    }

    private val drawBox = RectF()

    fun attach() {
        if (attached) return
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        windowManager.addView(this, params)
        attached = true
    }

    fun detach() {
        if (!attached) return
        try {
            windowManager.removeViewImmediate(this)
        } catch (_: Throwable) {
        } finally {
            attached = false
        }
    }

    fun updateState(state: HudState) {
        hudState = state
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val state = hudState
        val alphaVal = (state.opacity * 255f).toInt().coerceIn(30, 255)
        strokePaint.alpha = alphaVal
        textPaint.alpha = alphaVal

        val cx = width * 0.5f
        val cy = height * 0.5f

        // 1. FOV circle & center reticle in CYAN (#00E5FF), 2px stroke
        canvas.drawCircle(cx, cy, state.fovRadiusPx, strokePaint)
        canvas.drawLine(cx - 12f, cy, cx + 12f, cy, strokePaint)
        canvas.drawLine(cx, cy - 12f, cx, cy + 12f, strokePaint)

        // 2. Confirmed target boxes in CYAN (no fake stick-figure skeletons)
        if (!state.paused) {
            for (track in state.tracks) {
                if (!track.confirmed) continue
                drawBox.set(track.box)
                canvas.drawRect(drawBox, strokePaint)

                // Subtle tactical corner ticks + center dot inside target
                val corner = (minOf(drawBox.width(), drawBox.height()) * 0.22f).coerceIn(6f, 16f)
                canvas.drawLine(drawBox.left, drawBox.top, drawBox.left + corner, drawBox.top, strokePaint)
                canvas.drawLine(drawBox.left, drawBox.top, drawBox.left, drawBox.top + corner, strokePaint)
                canvas.drawLine(drawBox.right - corner, drawBox.top, drawBox.right, drawBox.top, strokePaint)
                canvas.drawLine(drawBox.right, drawBox.top, drawBox.right, drawBox.top + corner, strokePaint)
                canvas.drawLine(drawBox.left, drawBox.bottom - corner, drawBox.left, drawBox.bottom, strokePaint)
                canvas.drawLine(drawBox.left, drawBox.bottom, drawBox.left + corner, drawBox.bottom, strokePaint)
                canvas.drawLine(drawBox.right, drawBox.bottom - corner, drawBox.right, drawBox.bottom, strokePaint)
                canvas.drawLine(drawBox.right - corner, drawBox.bottom, drawBox.right, drawBox.bottom, strokePaint)
            }

            // 3. Aim line to selected predicted target
            val tx = state.selectedTargetX
            val ty = state.selectedTargetY
            if (tx != null && ty != null) {
                canvas.drawLine(cx, cy, tx, ty, strokePaint)
                canvas.drawCircle(tx, ty, 6f, strokePaint)
            }
        }

        // 4. Gain / FPS / Mode HUD text
        val statusPrefix = if (state.paused) "PAUSED | " else ""
        val hudText = String.format(
            Locale.US,
            "%sgain=%.2f | %.1f FPS | %s | %s",
            statusPrefix,
            state.gain,
            state.fps,
            state.modeLabel,
            state.backendLabel
        )
        canvas.drawText(hudText, 36f, 54f, textPaint)

        // 5. Non-red fallback warning banner (if Shizuku disconnected)
        val warning = state.warningText
        if (!warning.isNullOrBlank()) {
            val bannerTop = 76f
            val bannerBottom = 122f
            canvas.drawRect(cx - 340f, bannerTop, cx + 340f, bannerBottom, warningBgPaint)
            canvas.drawText(warning, cx, 108f, warningTextPaint)
        }
    }

    companion object {
        val CYAN_COLOR: Int = Color.parseColor("#00E5FF")
        const val DEFAULT_ALPHA = 180
    }
}
