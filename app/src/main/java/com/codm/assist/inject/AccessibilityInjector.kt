package com.codm.assist.inject

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * Fallback AccessibilityService registered in AndroidManifest.xml.
 * Holds a weak/volatile singleton reference so AccessibilityInjector can dispatch
 * 16ms GestureDescription strokes when Shizuku is unavailable or dies.
 */
class AssistAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Timber.i("AssistAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.trim() ?: return
        if (pkg.isEmpty() || pkg == packageName || isTransientSystemPackage(pkg)) return
        currentForegroundPackage = pkg
    }

    private fun isTransientSystemPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower == "com.android.systemui" ||
            lower == "android" ||
            lower.contains("inputmethod") ||
            lower.contains("keyboard") ||
            lower.contains("gboard")
    }

    override fun onInterrupt() {
        Timber.w("AssistAccessibilityService interrupted")
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        currentForegroundPackage = null
        Timber.i("AssistAccessibilityService destroyed")
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: AssistAccessibilityService? = null
            private set

        @Volatile
        var currentForegroundPackage: String? = null
            private set

        fun isConnected(): Boolean = instance != null
    }
}

/**
 * Fallback touch injector using AccessibilityService.dispatchGesture() with 16ms stroke intervals.
 */
class AccessibilityInjector : Injector {

    private data class StrokeState(
        var x: Float,
        var y: Float,
        var stroke: GestureDescription.StrokeDescription?,
        var inFlight: Boolean = false
    )

    private val slots = ConcurrentHashMap<Int, StrokeState>()
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun isReady(): Boolean = AssistAccessibilityService.isConnected()

    override fun backendName(): String = "Accessibility-Fallback"

    override fun down(id: Int, x: Float, y: Float) {
        val service = AssistAccessibilityService.instance ?: return
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, STROKE_INTERVAL_MS, true)
        val state = StrokeState(x = x, y = y, stroke = stroke, inFlight = true)
        slots[id] = state
        dispatchStroke(service, id, stroke)
    }

    override fun move(id: Int, x: Float, y: Float) {
        val service = AssistAccessibilityService.instance ?: return
        val state = slots[id]
        if (state == null) {
            down(id, x, y)
            return
        }
        if (state.inFlight) {
            // Update target coordinates for next interval without stacking gestures
            return
        }

        val prevStroke = state.stroke
        val path = Path().apply {
            moveTo(state.x, state.y)
            lineTo(x, y)
        }
        val nextStroke = if (prevStroke != null) {
            try {
                prevStroke.continueStroke(path, 0L, STROKE_INTERVAL_MS, true)
            } catch (_: Throwable) {
                GestureDescription.StrokeDescription(path, 0L, STROKE_INTERVAL_MS, true)
            }
        } else {
            GestureDescription.StrokeDescription(path, 0L, STROKE_INTERVAL_MS, true)
        }

        state.x = x
        state.y = y
        state.stroke = nextStroke
        state.inFlight = true
        dispatchStroke(service, id, nextStroke)
    }

    override fun up(id: Int) {
        val service = AssistAccessibilityService.instance
        val state = slots.remove(id) ?: return
        if (service == null) return

        val path = Path().apply { moveTo(state.x, state.y) }
        val endStroke = try {
            state.stroke?.continueStroke(path, 0L, STROKE_INTERVAL_MS, false)
                ?: GestureDescription.StrokeDescription(path, 0L, STROKE_INTERVAL_MS, false)
        } catch (_: Throwable) {
            GestureDescription.StrokeDescription(path, 0L, STROKE_INTERVAL_MS, false)
        }

        val gesture = GestureDescription.Builder().addStroke(endStroke).build()
        mainHandler.post {
            try {
                service.dispatchGesture(gesture, null, null)
            } catch (t: Throwable) {
                Timber.w(t, "Accessibility up gesture failed")
            }
        }
    }

    override fun pulseDrag(id: Int, startX: Float, startY: Float, dx: Float, dy: Float, durationMs: Long) {
        val service = AssistAccessibilityService.instance ?: return
        val existing = slots[id]
        if (existing?.inFlight == true) return
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(startX + dx, startY + dy)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(10L, 24L), false)
        val state = StrokeState(x = startX + dx, y = startY + dy, stroke = null, inFlight = true)
        slots[id] = state
        dispatchStroke(service, id, stroke)
    }

    private fun dispatchStroke(
        service: AssistAccessibilityService,
        id: Int,
        stroke: GestureDescription.StrokeDescription
    ) {
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        mainHandler.post {
            try {
                service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            slots[id]?.inFlight = false
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            slots[id]?.let {
                                it.inFlight = false
                                it.stroke = null
                            }
                        }
                    },
                    mainHandler
                )
            } catch (t: Throwable) {
                slots[id]?.inFlight = false
                Timber.w(t, "Accessibility dispatchGesture failed")
            }
        }
    }

    override fun release() {
        val activeIds = slots.keys.toList()
        for (id in activeIds) {
            up(id)
        }
        slots.clear()
    }

    companion object {
        const val STROKE_INTERVAL_MS = 16L
    }
}
