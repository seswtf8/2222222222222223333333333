package com.codm.assist.assist

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import androidx.core.app.NotificationCompat
import com.codm.assist.MainActivity
import com.codm.assist.Prefs
import com.codm.assist.R
import com.codm.assist.aim.Aimer
import com.codm.assist.capture.ScreenCapture
import com.codm.assist.detect.ColorGate
import com.codm.assist.detect.Detector
import com.codm.assist.inject.AccessibilityInjector
import com.codm.assist.inject.Injector
import com.codm.assist.inject.ShizukuInjector
import com.codm.assist.overlay.BubbleService
import com.codm.assist.overlay.OverlayView
import com.codm.assist.track.Tracker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

data class AssistStatus(
    val running: Boolean = false,
    val paused: Boolean = false,
    val fps: Float = 0f,
    val engineMode: String = "FALLBACK",
    val injectorBackend: String = "Shizuku",
    val warningBannerFa: String? = null,
    val lastErrorFa: String? = null,
    val projectionStoppedNeedsRestart: Boolean = false
)

/**
 * Foreground MediaProjection service driving the 30 Hz Choreographer-aligned main loop
 * on a dedicated HandlerThread:
 * capture -> gate -> detect -> track -> aim -> inject -> overlay.
 */
class AssistService : Service() {

    private lateinit var prefs: Prefs
    private var loopThread: HandlerThread? = null
    private var loopHandler: Handler? = null
    private var choreographer: Choreographer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var screenCapture: ScreenCapture? = null
    private var colorGate: ColorGate? = null
    private var detector: Detector? = null
    private var tracker: Tracker? = null
    private var aimer: Aimer? = null

    private var shizukuInjector: ShizukuInjector? = null
    private var accessibilityInjector: AccessibilityInjector? = null
    @Volatile
    private var activeInjector: Injector? = null
    private var overlayView: OverlayView? = null

    private var isLoopActive = false
    private var lastFrameProcessNs = 0L
    private var fpsFrameCount = 0
    private var fpsWindowStartNs = 0L
    private var measuredFps = 0f

    private var lastAimPulseMs = 0L
    private var warningBanner: String? = null
    private var lastObservedForegroundPkg: String? = null

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isLoopActive) return

            // Hard cap at 30 FPS (33.33ms interval with 1.5ms jitter margin for 60Hz/120Hz displays)
            if (lastFrameProcessNs == 0L || (frameTimeNanos - lastFrameProcessNs) >= FRAME_INTERVAL_NS) {
                lastFrameProcessNs = frameTimeNanos
                processTick(frameTimeNanos)
            }

            if (isLoopActive) {
                choreographer?.postFrameCallback(this)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopPipeline(projectionStopped = false, errorMessage = null)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_PAUSE -> {
                val nextActive = !prefs.current().assistActive
                prefs.setAssistActive(nextActive)
                updateNotification()
                return START_STICKY
            }

            ACTION_START, null -> {
                val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    ?: Activity.RESULT_CANCELED
                @Suppress("DEPRECATION")
                val data: Intent? = intent?.getParcelableExtra(EXTRA_RESULT_DATA)

                if (resultCode != Activity.RESULT_OK || data == null) {
                    val err = "مجوز ضبط صفحه (MediaProjection) دریافت نشد."
                    _status.value = _status.value.copy(running = false, lastErrorFa = err)
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForegroundCompat()
                startPipeline(resultCode, data)
                return START_STICKY
            }

            else -> return START_NOT_STICKY
        }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startPipeline(resultCode: Int, data: Intent) {
        stopPipeline(projectionStopped = false, errorMessage = null)

        val thread = HandlerThread("CodmAssistLoop", android.os.Process.THREAD_PRIORITY_DISPLAY).apply {
            start()
        }
        loopThread = thread
        val handler = Handler(thread.looper)
        loopHandler = handler

        val capture = ScreenCapture(this, handler) { stopReason ->
            mainHandler.post {
                stopPipeline(projectionStopped = true, errorMessage = stopReason)
                stopSelf()
            }
        }

        if (!capture.start(resultCode, data)) {
            val err = "راه‌اندازی VirtualDisplay برای ضبط صفحه ناموفق بود."
            _status.value = _status.value.copy(
                running = false,
                lastErrorFa = err,
                projectionStoppedNeedsRestart = true
            )
            capture.release()
            stopSelf()
            return
        }

        screenCapture = capture
        colorGate = ColorGate()
        detector = Detector(this)
        tracker = Tracker()
        aimer = Aimer()

        val accInjector = AccessibilityInjector()
        accessibilityInjector = accInjector

        val shizuku = ShizukuInjector(capture.realWidth, capture.realHeight) {
            handleShizukuDeath()
        }
        shizukuInjector = shizuku

        activeInjector = if (shizuku.isReady()) {
            warningBanner = null
            shizuku
        } else if (accInjector.isReady()) {
            warningBanner = "Shizuku متصل نیست؛ حالت پشتیبان دسترس‌پذیری فعال شد."
            accInjector
        } else {
            warningBanner = "هشدار: هیچ موتور لمسی (Shizuku یا دسترس‌پذیری) آماده نیست."
            shizuku
        }

        val overlay = OverlayView(this)
        overlayView = overlay
        try {
            overlay.attach()
        } catch (t: Throwable) {
            Timber.e(t, "Failed to attach OverlayView")
            _status.value = _status.value.copy(
                running = false,
                lastErrorFa = "نمایش لایه روی صفحه ناموفق بود: ${t.message ?: "خطای مجوز"}"
            )
            stopPipeline(projectionStopped = false, errorMessage = null)
            stopSelf()
            return
        }

        try {
            startService(Intent(this, BubbleService::class.java))
        } catch (t: Throwable) {
            Timber.w(t, "Could not start BubbleService")
        }

        isLoopActive = true
        lastFrameProcessNs = 0L
        fpsFrameCount = 0
        fpsWindowStartNs = SystemClock.elapsedRealtimeNanos()
        measuredFps = 0f

        handler.post {
            choreographer = Choreographer.getInstance()
            choreographer?.postFrameCallback(frameCallback)
        }

        val det = detector!!
        val config = prefs.current()
        det.reloadModelIfNeeded(config.customModelPath)
        _status.value = AssistStatus(
            running = true,
            paused = !config.assistActive,
            fps = 0f,
            engineMode = det.getActiveEngine(config.detectorMode, config.targetColorMode).label,
            injectorBackend = activeInjector?.backendName() ?: "None",
            warningBannerFa = warningBanner,
            lastErrorFa = det.getLastLoadError(),
            projectionStoppedNeedsRestart = false
        )
        updateNotification()
        Timber.i("AssistService pipeline started")
    }

    private fun handleShizukuDeath() {
        Timber.w("Shizuku died during AssistService session; degrading to AccessibilityInjector")
        val fallback = accessibilityInjector
        if (fallback != null && fallback.isReady()) {
            activeInjector = fallback
            warningBanner = "Shizuku قطع شد؛ به حالت پشتیبان دسترس‌پذیری منتقل شد."
        } else {
            warningBanner = "Shizuku قطع شد و سرویس دسترس‌پذیری فعال نیست!"
        }
        lastAimPulseMs = 0L
        _status.value = _status.value.copy(
            injectorBackend = activeInjector?.backendName() ?: "Unavailable",
            warningBannerFa = warningBanner,
            lastErrorFa = warningBanner
        )
    }

    private fun processTick(frameTimeNanos: Long) {
        val capture = screenCapture ?: return
        val gate = colorGate ?: return
        val det = detector ?: return
        val trk = tracker ?: return
        val aim = aimer ?: return
        val overlay = overlayView ?: return

        val fgPkg = com.codm.assist.inject.AssistAccessibilityService.currentForegroundPackage
        if (!fgPkg.isNullOrBlank() && fgPkg != lastObservedForegroundPkg) {
            lastObservedForegroundPkg = fgPkg
            prefs.switchToSavedProfileIfPresent(fgPkg)
        }
        val cfg = prefs.current()
        det.reloadModelIfNeeded(cfg.customModelPath)

        // Update FPS window every 500ms
        fpsFrameCount++
        val elapsedFpsNs = frameTimeNanos - fpsWindowStartNs
        if (elapsedFpsNs >= 500_000_000L) {
            measuredFps = (fpsFrameCount * 1_000_000_000f) / elapsedFpsNs.toFloat()
            fpsFrameCount = 0
            fpsWindowStartNs = frameTimeNanos
        }

        val bitmap = capture.acquireFrame() ?: return

        val engineLabel = det.getActiveEngine(cfg.detectorMode, cfg.targetColorMode).label
        val backendLabel = activeInjector?.backendName() ?: "None"
        val outsideTargetGame = cfg.onlyInTargetGame &&
            com.codm.assist.inject.AssistAccessibilityService.isConnected() &&
            !fgPkg.isNullOrBlank() &&
            fgPkg != cfg.targetPackage

        if (!cfg.assistActive || outsideTargetGame) {
            releaseActivePointers()
            trk.reset()
            aim.resetSmoothAndTrigger()
            val standbyWarning = if (outsideTargetGame) {
                "آماده‌باش: منتظر ورود به ${cfg.targetDisplayName}"
            } else {
                warningBanner
            }
            overlay.updateState(
                OverlayView.HudState(
                    fovRadiusPx = cfg.fov,
                    gain = cfg.gain,
                    fps = measuredFps,
                    modeLabel = engineLabel,
                    backendLabel = backendLabel,
                    opacity = cfg.overlayOpacity,
                    paused = true,
                    warningText = standbyWarning
                )
            )
            publishRunningStatus(paused = true, engineLabel = engineLabel, backendLabel = backendLabel)
            return
        }

        val gateResult = if (cfg.targetColorMode == com.codm.assist.TargetColorMode.CUSTOM_COLOR) {
            null
        } else {
            gate.evaluate(bitmap)
        }
        val detections = if (
            cfg.targetColorMode == com.codm.assist.TargetColorMode.ALL_COLORS ||
            cfg.targetColorMode == com.codm.assist.TargetColorMode.CUSTOM_COLOR ||
            (gateResult != null && gateResult.redArea >= Detector.RED_SEED_MIN_AREA)
        ) {
            det.detect(
                captureBitmap = bitmap,
                gateResult = gateResult,
                scaleX = capture.scaleX,
                scaleY = capture.scaleY,
                requestedMode = cfg.detectorMode,
                colorMode = cfg.targetColorMode,
                fovRadiusRealPx = cfg.fov,
                motionThreshold = cfg.motionThreshold,
                bodyFrameEnabled = cfg.bodyFrameEnabled,
                customHueDeg = cfg.customHueDeg,
                customModelPath = cfg.customModelPath
            )
        } else {
            emptyList()
        }

        val tracks = trk.update(detections, frameTimeNanos)
        val centerX = capture.realWidth * 0.5f
        val centerY = capture.realHeight * 0.5f
        val nowMs = SystemClock.uptimeMillis()

        val aimOut = aim.step(tracks, centerX, centerY, cfg, nowMs)
        val injector = activeInjector

        if (injector != null && injector.isReady()) {
            val stepX = aimOut.stepX
            val stepY = aimOut.stepY
            if (stepX != null && stepY != null &&
                aimOut.errorPx >= AIM_SETTLE_DEADZONE_PX &&
                (nowMs - lastAimPulseMs) >= AIM_PULSE_COOLDOWN_MS
            ) {
                val mag = kotlin.math.hypot(stepX, stepY)
                if (mag >= MIN_AIM_PULSE_STEP_PX) {
                    val scale = if (mag > MAX_AIM_PULSE_STEP_PX) MAX_AIM_PULSE_STEP_PX / mag else 1f
                    val dx = stepX * scale
                    val dy = stepY * scale
                    // Pulse in CODM's clean right-side camera drag zone and lift cleanly in 12ms
                    // so the player's own Aim & Fire fingers are never blocked or cancelled.
                    val anchorX = capture.realWidth * 0.68f
                    val anchorY = capture.realHeight * 0.42f
                    injector.pulseDrag(Injector.SLOT_AIM, anchorX, anchorY, dx, dy, AIM_PULSE_DURATION_MS)
                    lastAimPulseMs = nowMs
                }
            }

            if (aimOut.shouldFire && (nowMs - lastAimPulseMs) >= AIM_PULSE_DURATION_MS + 4L) {
                val fireX = if (cfg.fireX >= 0f) cfg.fireX else capture.realWidth * 0.84f
                val fireY = if (cfg.fireY >= 0f) cfg.fireY else capture.realHeight * 0.72f
                injector.down(Injector.SLOT_FIRE, fireX, fireY)
                loopHandler?.postDelayed({
                    if (isLoopActive) {
                        activeInjector?.up(Injector.SLOT_FIRE)
                    }
                }, FIRE_HOLD_MS)
            }
        }

        overlay.updateState(
            OverlayView.HudState(
                fovRadiusPx = cfg.fov,
                gain = cfg.gain,
                fps = measuredFps,
                modeLabel = engineLabel,
                backendLabel = backendLabel,
                opacity = cfg.overlayOpacity,
                paused = false,
                tracks = tracks,
                selectedTargetX = if (aimOut.target != null) aimOut.targetX else null,
                selectedTargetY = if (aimOut.target != null) aimOut.targetY else null,
                warningText = warningBanner
            )
        )

        publishRunningStatus(paused = false, engineLabel = engineLabel, backendLabel = backendLabel)
    }

    private fun publishRunningStatus(paused: Boolean, engineLabel: String, backendLabel: String) {
        _status.value = _status.value.copy(
            running = true,
            paused = paused,
            fps = measuredFps,
            engineMode = engineLabel,
            injectorBackend = backendLabel,
            warningBannerFa = warningBanner
        )
    }

    private fun releaseActivePointers() {
        val injector = activeInjector ?: return
        injector.up(Injector.SLOT_AIM)
        injector.up(Injector.SLOT_FIRE)
    }

    private fun stopPipeline(projectionStopped: Boolean, errorMessage: String?) {
        isLoopActive = false
        loopHandler?.removeCallbacksAndMessages(null)
        choreographer?.let { ch ->
            loopHandler?.post { ch.removeFrameCallback(frameCallback) }
        }
        choreographer = null

        releaseActivePointers()

        shizukuInjector?.release()
        shizukuInjector = null
        accessibilityInjector?.release()
        accessibilityInjector = null
        activeInjector = null

        overlayView?.detach()
        overlayView = null

        try {
            stopService(Intent(this, BubbleService::class.java))
        } catch (_: Throwable) {
        }

        detector?.release()
        detector = null
        tracker?.reset()
        tracker = null
        aimer = null
        colorGate = null

        screenCapture?.release()
        screenCapture = null

        loopThread?.quitSafely()
        loopThread = null
        loopHandler = null

        _status.value = AssistStatus(
            running = false,
            paused = false,
            fps = 0f,
            engineMode = "FALLBACK",
            injectorBackend = "None",
            warningBannerFa = null,
            lastErrorFa = errorMessage,
            projectionStoppedNeedsRestart = projectionStopped
        )
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AssistService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, AssistService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val paused = !prefs.current().assistActive
        val toggleLabel = if (paused) getString(R.string.action_start) else "مکث"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(
                if (paused) "دستیار موقتاً متوقف شده است"
                else getString(R.string.notification_text)
            )
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, toggleLabel, toggleIntent)
            .addAction(0, getString(R.string.action_stop), stopIntent)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onDestroy() {
        stopPipeline(projectionStopped = false, errorMessage = null)
        prefs.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.codm.assist.ACTION_START"
        const val ACTION_STOP = "com.codm.assist.ACTION_STOP"
        const val ACTION_TOGGLE_PAUSE = "com.codm.assist.ACTION_TOGGLE_PAUSE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "codm_assist_fgs"
        private const val NOTIFICATION_ID = 1001
        private const val FRAME_INTERVAL_NS = 31_800_000L // ~30 Hz cap
        private const val FIRE_HOLD_MS = 35L
        private const val AIM_PULSE_DURATION_MS = 12L
        private const val AIM_PULSE_COOLDOWN_MS = 44L
        private const val AIM_SETTLE_DEADZONE_PX = 8f
        private const val MIN_AIM_PULSE_STEP_PX = 2.5f
        private const val MAX_AIM_PULSE_STEP_PX = 42f

        private val _status = MutableStateFlow(AssistStatus())
        val status: StateFlow<AssistStatus> = _status.asStateFlow()

        fun clearError() {
            _status.value = _status.value.copy(lastErrorFa = null)
        }
    }
}
