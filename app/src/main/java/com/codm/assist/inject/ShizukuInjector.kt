package com.codm.assist.inject

import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import timber.log.Timber
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shizuku-backed touch injector using ShizukuBinderWrapper to obtain a shell-privileged
 * UiAutomation / IInputManager binder and inject real MotionEvents (SOURCE_TOUCHSCREEN, pressure 1.0).
 *
 * Includes a recenter state machine: if an aim move approaches or crosses screen bounds,
 * it lifts the active pointer (ACTION_UP / ACTION_POINTER_UP) and re-DOWNs at screen center
 * with a fresh pointer id before continuing the movement delta.
 */
class ShizukuInjector(
    private var screenWidth: Int,
    private var screenHeight: Int,
    private val onBinderDead: () -> Unit
) : Injector {

    private data class ActivePointer(
        var androidPointerId: Int,
        var downTime: Long,
        var logicalX: Float,
        var logicalY: Float,
        var physicalX: Float,
        var physicalY: Float,
        var toggleBit: Boolean = false
    )

    private val pointers = LinkedHashMap<Int, ActivePointer>()

    private var injectionTarget: Any? = null
    private var injectMethod: Method? = null
    private var targetIsUiAutomation = false
    @Volatile
    private var binderAlive = false
    private val pulseInProgress = AtomicBoolean(false)
    private val pulseThread = HandlerThread("ShizukuTouchPulse").apply { start() }
    private val pulseHandler = Handler(pulseThread.looper)

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Timber.w("Shizuku binder died")
        binderAlive = false
        injectionTarget = null
        injectMethod = null
        pointers.clear()
        onBinderDead()
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        binderAlive = Shizuku.pingBinder()
        if (binderAlive) {
            initializePrivilegedBridge()
        }
    }

    init {
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addBinderReceivedListener(binderReceivedListener)
        binderAlive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (binderAlive) {
            initializePrivilegedBridge()
        }
    }

    fun updateScreenSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            screenWidth = width
            screenHeight = height
        }
    }

    override fun isReady(): Boolean {
        return try {
            binderAlive &&
                Shizuku.pingBinder() &&
                !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED &&
                (injectionTarget != null || initializePrivilegedBridge())
        } catch (t: Throwable) {
            Timber.w(t, "Shizuku readiness check failed")
            false
        }
    }

    override fun backendName(): String = if (targetIsUiAutomation) "Shizuku-UiAutomation" else "Shizuku-InputManager"

    @Synchronized
    private fun initializePrivilegedBridge(): Boolean {
        if (injectionTarget != null && injectMethod != null) return true
        return try {
            if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                return false
            }
            if (tryInitUiAutomation() || tryInitInputManager()) {
                binderAlive = true
                true
            } else {
                false
            }
        } catch (t: Throwable) {
            Timber.e(t, "Failed to initialize Shizuku privileged injection bridge")
            false
        }
    }

    private fun tryInitUiAutomation(): Boolean {
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "ui_automation_connection") as? IBinder ?: return false
            val wrappedBinder = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.app.IUiAutomationConnection\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val conn = asInterface.invoke(null, wrappedBinder) ?: return false
            val method = conn.javaClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Boolean::class.javaPrimitiveType
            )
            injectionTarget = conn
            injectMethod = method
            targetIsUiAutomation = true
            Timber.i("ShizukuInjector bound via shell-privileged UiAutomationConnection")
            true
        } catch (t: Throwable) {
            Timber.d(t, "UiAutomationConnection binder unavailable; trying IInputManager")
            false
        }
    }

    private fun tryInitInputManager(): Boolean {
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "input") as? IBinder ?: return false
            val wrappedBinder = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val inputMgr = asInterface.invoke(null, wrappedBinder) ?: return false

            val method = try {
                inputMgr.javaClass.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
            } catch (_: NoSuchMethodException) {
                inputMgr.javaClass.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            }
            injectionTarget = inputMgr
            injectMethod = method
            targetIsUiAutomation = false
            Timber.i("ShizukuInjector bound via ShizukuBinderWrapper(IInputManager)")
            true
        } catch (t: Throwable) {
            Timber.e(t, "IInputManager initialization via Shizuku failed")
            false
        }
    }

    @Synchronized
    override fun down(id: Int, x: Float, y: Float) {
        if (!isReady()) return
        if (pointers.containsKey(id)) {
            up(id)
        }
        val clampedX = clampX(x)
        val clampedY = clampY(y)
        val now = SystemClock.uptimeMillis()
        val pointerId = allocatePointerId(id, toggle = false)
        val state = ActivePointer(
            androidPointerId = pointerId,
            downTime = now,
            logicalX = x,
            logicalY = y,
            physicalX = clampedX,
            physicalY = clampedY,
            toggleBit = false
        )
        val wasEmpty = pointers.isEmpty()
        pointers[id] = state
        val action = if (wasEmpty) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN
        dispatchMultiTouch(action, id)
    }

    @Synchronized
    override fun move(id: Int, x: Float, y: Float) {
        if (!isReady()) return
        val state = pointers[id]
        if (state == null) {
            down(id, x, y)
            return
        }

        val dx = x - state.logicalX
        val dy = y - state.logicalY
        state.logicalX = x
        state.logicalY = y

        val candidateX = state.physicalX + dx
        val candidateY = state.physicalY + dy

        val margin = SAFE_BOUND_MARGIN_PX
        val outOfBounds = candidateX < margin ||
            candidateX > (screenWidth - margin) ||
            candidateY < margin ||
            candidateY > (screenHeight - margin)

        if (outOfBounds) {
            // Recenter state machine: ACTION_UP -> new pointer id -> ACTION_DOWN at screen center
            val upAction = if (pointers.size <= 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP
            dispatchMultiTouch(upAction, id)

            val centerX = screenWidth * 0.5f
            val centerY = screenHeight * 0.5f
            state.toggleBit = !state.toggleBit
            state.androidPointerId = allocatePointerId(id, state.toggleBit)
            state.downTime = SystemClock.uptimeMillis()
            state.physicalX = centerX
            state.physicalY = centerY

            val downAction = if (pointers.size <= 1) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN
            dispatchMultiTouch(downAction, id)

            state.physicalX = clampX(centerX + dx)
            state.physicalY = clampY(centerY + dy)
            dispatchMultiTouch(MotionEvent.ACTION_MOVE, id)
        } else {
            state.physicalX = candidateX
            state.physicalY = candidateY
            dispatchMultiTouch(MotionEvent.ACTION_MOVE, id)
        }
    }

    @Synchronized
    override fun up(id: Int) {
        if (!pointers.containsKey(id)) return
        if (isReady()) {
            val action = if (pointers.size <= 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP
            dispatchMultiTouch(action, id)
        }
        pointers.remove(id)
    }

    override fun pulseDrag(id: Int, startX: Float, startY: Float, dx: Float, dy: Float, durationMs: Long) {
        if (!isReady() || !pulseInProgress.compareAndSet(false, true)) return
        val totalMs = durationMs.coerceIn(8L, 24L)
        val halfMs = (totalMs / 2L).coerceAtLeast(4L)
        val tailMs = (totalMs - halfMs).coerceAtLeast(2L)
        pulseHandler.post {
            try {
                down(id, startX, startY)
                Thread.sleep(halfMs)
                move(id, startX + dx * 0.55f, startY + dy * 0.55f)
                Thread.sleep(tailMs)
                move(id, startX + dx, startY + dy)
            } catch (_: Throwable) {
            } finally {
                try {
                    up(id)
                } catch (_: Throwable) {
                }
                pulseInProgress.set(false)
            }
        }
    }

    private fun allocatePointerId(slotId: Int, toggle: Boolean): Int {
        // Keep synthetic pointer IDs (8..15) outside primary human touchscreen fingers (0..3)
        val base = 8 + (slotId.coerceIn(0, 3)) * 2
        return if (toggle) base + 1 else base
    }

    private fun clampX(x: Float): Float = x.coerceIn(2f, (screenWidth - 2).coerceAtLeast(4).toFloat())
    private fun clampY(y: Float): Float = y.coerceIn(2f, (screenHeight - 2).coerceAtLeast(4).toFloat())

    private fun dispatchMultiTouch(baseAction: Int, targetSlotId: Int) {
        val target = injectionTarget ?: return
        val method = injectMethod ?: return
        val entries = pointers.entries.toList()
        if (entries.isEmpty()) return

        val count = entries.size
        val props = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }
        var actionIndex = 0
        var primaryDownTime = entries.first().value.downTime

        for (i in entries.indices) {
            val entry = entries[i]
            val p = entry.value
            if (entry.key == targetSlotId) {
                actionIndex = i
                if (baseAction == MotionEvent.ACTION_DOWN) {
                    primaryDownTime = p.downTime
                }
            }
            props[i].id = p.androidPointerId
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER
            coords[i].x = p.physicalX
            coords[i].y = p.physicalY
            coords[i].pressure = 1.0f
            coords[i].size = 1.0f
        }

        val finalAction = when (baseAction) {
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_POINTER_UP -> baseAction or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            else -> baseAction
        }

        val eventTime = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(
            primaryDownTime,
            eventTime,
            finalAction,
            count,
            props,
            coords,
            0,
            0,
            1.0f,
            1.0f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )

        try {
            if (targetIsUiAutomation) {
                method.invoke(target, event, false)
            } else {
                when (method.parameterTypes.size) {
                    2 -> method.invoke(target, event, INJECT_INPUT_EVENT_MODE_ASYNC)
                    3 -> method.invoke(target, event, INJECT_INPUT_EVENT_MODE_ASYNC, 0)
                    else -> method.invoke(target, event)
                }
            }
        } catch (t: Throwable) {
            Timber.e(t, "Shizuku injectInputEvent failed")
            if (!Shizuku.pingBinder()) {
                binderAlive = false
                injectionTarget = null
                injectMethod = null
                pointers.clear()
                onBinderDead()
            }
        } finally {
            event.recycle()
        }
    }

    override fun release() {
        pulseHandler.removeCallbacksAndMessages(null)
        val activeIds = pointers.keys.toList()
        for (id in activeIds) {
            up(id)
        }
        pointers.clear()
        pulseInProgress.set(false)
        pulseThread.quitSafely()
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        injectionTarget = null
        injectMethod = null
    }

    companion object {
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
        private const val SAFE_BOUND_MARGIN_PX = 36f

        fun isPermissionGranted(): Boolean {
            return try {
                Shizuku.pingBinder() &&
                    !Shizuku.isPreV11() &&
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
        }
    }
}
