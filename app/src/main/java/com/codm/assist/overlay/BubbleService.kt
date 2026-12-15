package com.codm.assist.overlay

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.codm.assist.Prefs
import com.codm.assist.SettingsActivity
import com.codm.assist.TargetColorMode
import com.codm.assist.assist.AssistService
import timber.log.Timber
import kotlin.math.abs

/**
 * Draggable floating hamburger/assist bubble + quick-menu overlay:
 * - Tap bubble: opens/closes the floating quick menu (Pause/Resume, Aim, Trigger, Color Mode, Full Settings, Stop).
 * - Long-press bubble: directly opens SettingsActivity.
 * - Uses PendingIntent + ActivityOptions (MODE_BACKGROUND_ACTIVITY_START_ALLOWED) on Android 14+
 *   so background-launch restrictions never block opening SettingsActivity over the game.
 */
class BubbleService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: Prefs
    private var bubbleContainer: FrameLayout? = null
    private var menuContainer: LinearLayout? = null
    private var menuParams: WindowManager.LayoutParams? = null
    private var iconView: ImageView? = null
    private var bubbleBg: GradientDrawable? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var menuOpen = false

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = Prefs(this)
        createBubbleView()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        updateBubbleVisual(prefs.current().assistActive)
        return START_NOT_STICKY
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBubbleView() {
        if (bubbleContainer != null) return

        val sizePx = dp(52f)
        val paddingPx = dp(12f)

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(225, 11, 15, 20))
            setStroke(dp(2f), Color.parseColor("#00E5FF"))
        }
        bubbleBg = bg

        val icon = ImageView(this).apply {
            setImageDrawable(HamburgerDrawable(Color.parseColor("#00E5FF")))
            contentDescription = "منوی شناور CODM Assist"
        }
        iconView = icon

        val container = FrameLayout(this).apply {
            background = bg
            setPadding(paddingPx, paddingPx, paddingPx, paddingPx)
            addView(
                icon,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(24f)
            y = dp(110f)
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var isDragging = false
        var longPressTriggered = false

        val longPressRunnable = Runnable {
            if (!isDragging) {
                longPressTriggered = true
                closeMenu()
                openSettingsSafely()
            }
        }

        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    isDragging = false
                    longPressTriggered = false
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (isDragging) {
                        params.x = initialX + dx
                        params.y = initialY + dy
                        windowManager.updateViewLayout(container, params)
                        if (menuOpen) {
                            syncMenuPosition()
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!isDragging && !longPressTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                        toggleMenu()
                    }
                    true
                }

                else -> false
            }
        }

        bubbleParams = params
        bubbleContainer = container
        windowManager.addView(container, params)
        updateBubbleVisual(prefs.current().assistActive)
    }

    private fun toggleMenu() {
        if (menuOpen) {
            closeMenu()
        } else {
            openMenu()
        }
    }

    private fun openMenu() {
        if (menuOpen) return
        val bParams = bubbleParams ?: return

        val panelBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14f).toFloat()
            setColor(Color.argb(238, 15, 21, 28))
            setStroke(dp(1.5f), Color.parseColor("#00E5FF"))
        }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = panelBg
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        val title = TextView(this).apply {
            text = "منوی سریع CODM Assist"
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 13f
            setPadding(0, 0, 0, dp(6f))
        }
        panel.addView(title)

        fun rebuildMenuItems() {
            // Remove everything after title
            while (panel.childCount > 1) {
                panel.removeViewAt(1)
            }
            val cfg = prefs.current()

            panel.addView(
                makeMenuButton(
                    text = "اجرای بازی: ${cfg.targetDisplayName}",
                    accentColor = "#00E676",
                    bgHex = "#102A22"
                ) {
                    closeMenu()
                    if (!com.codm.assist.GameHelper.launchGame(this, cfg.targetPackage, fromBackgroundService = true)) {
                        Toast.makeText(
                            this,
                            "بازی ${cfg.targetPackage} یافت نشد یا قابل اجرا نیست.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            )

            panel.addView(
                makeMenuButton(
                    text = if (cfg.assistActive) "وضعیت دستیار: فعال (مکث)" else "وضعیت دستیار: مکث (فعال‌سازی)",
                    accentColor = if (cfg.assistActive) "#00E676" else "#FFB300"
                ) {
                    val next = !prefs.current().assistActive
                    prefs.setAssistActive(next)
                    updateBubbleVisual(next)
                    rebuildMenuItems()
                }
            )

            panel.addView(
                makeMenuButton(
                    text = if (cfg.aimEnabled) "نشانه خودکار (Aim): روشن" else "نشانه خودکار (Aim): خاموش",
                    accentColor = if (cfg.aimEnabled) "#00E5FF" else "#90A4AE"
                ) {
                    prefs.setAimEnabled(!prefs.current().aimEnabled)
                    rebuildMenuItems()
                }
            )

            panel.addView(
                makeMenuButton(
                    text = if (cfg.triggerEnabled) "شلیک خودکار (Trigger): روشن" else "شلیک خودکار (Trigger): خاموش",
                    accentColor = if (cfg.triggerEnabled) "#00E5FF" else "#90A4AE"
                ) {
                    prefs.setTriggerEnabled(!prefs.current().triggerEnabled)
                    rebuildMenuItems()
                }
            )

            val colorLabel = when (cfg.targetColorMode) {
                TargetColorMode.ALL_COLORS -> "تشخیص: همه رنگ‌ها"
                TargetColorMode.RED_ONLY -> "تشخیص: فقط قرمز"
                TargetColorMode.CUSTOM_COLOR -> "تشخیص: رنگ اختصاصی (${cfg.customHueDeg}°)"
            }
            panel.addView(
                makeMenuButton(
                    text = colorLabel,
                    accentColor = "#80DEEA"
                ) {
                    val modes = TargetColorMode.entries
                    val nextMode = modes[(cfg.targetColorMode.ordinal + 1) % modes.size]
                    prefs.setTargetColorMode(nextMode)
                    rebuildMenuItems()
                }
            )

            panel.addView(
                makeMenuButton(
                    text = if (cfg.bodyFrameEnabled) "سیلوئت ایستاده (آزمایشی): روشن" else "سیلوئت ایستاده (آزمایشی): خاموش",
                    accentColor = if (cfg.bodyFrameEnabled) "#00E5FF" else "#90A4AE"
                ) {
                    prefs.setBodyFrameEnabled(!prefs.current().bodyFrameEnabled)
                    rebuildMenuItems()
                }
            )

            panel.addView(
                makeMenuButton(
                    text = if (cfg.onlyInTargetGame) "قفل روی پکیج بازی: روشن" else "قفل روی پکیج بازی: خاموش",
                    accentColor = if (cfg.onlyInTargetGame) "#FFD54F" else "#90A4AE"
                ) {
                    prefs.setOnlyInTargetGame(!prefs.current().onlyInTargetGame)
                    rebuildMenuItems()
                }
            )

            panel.addView(
                makeMenuButton(
                    text = "تنظیمات کامل و کالیبراسیون",
                    accentColor = "#FFFFFF",
                    bgHex = "#0D47A1"
                ) {
                    closeMenu()
                    openSettingsSafely()
                }
            )

            panel.addView(
                makeMenuButton(
                    text = "توقف کامل سرویس",
                    accentColor = "#FF8A80",
                    bgHex = "#3E1B1B"
                ) {
                    closeMenu()
                    startService(Intent(this, AssistService::class.java).setAction(AssistService.ACTION_STOP))
                }
            )

            panel.addView(
                makeMenuButton(
                    text = "بستن منو",
                    accentColor = "#B0BEC5"
                ) {
                    closeMenu()
                }
            )
        }

        rebuildMenuItems()

        val mParams = WindowManager.LayoutParams(
            dp(230f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bParams.x + dp(60f)
            y = bParams.y
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        menuContainer = panel
        menuParams = mParams
        windowManager.addView(panel, mParams)
        menuOpen = true
    }

    private fun makeMenuButton(
        text: String,
        accentColor: String,
        bgHex: String = "#1B2430",
        onClick: () -> Unit
    ): Button {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8f).toFloat()
            setColor(Color.parseColor(bgHex))
        }
        return Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.parseColor(accentColor))
            background = bg
            minHeight = dp(38f)
            minimumHeight = dp(38f)
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(5f)
            }
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun syncMenuPosition() {
        val bParams = bubbleParams ?: return
        val mParams = menuParams ?: return
        val panel = menuContainer ?: return
        mParams.x = bParams.x + dp(60f)
        mParams.y = bParams.y
        try {
            windowManager.updateViewLayout(panel, mParams)
        } catch (_: Throwable) {
        }
    }

    private fun closeMenu() {
        menuContainer?.let {
            try {
                windowManager.removeViewImmediate(it)
            } catch (_: Throwable) {
            }
        }
        menuContainer = null
        menuParams = null
        menuOpen = false
    }

    private fun openSettingsSafely() {
        val settingsIntent = Intent(this, SettingsActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    2001,
                    settingsIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val opts = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                pi.send(this, 0, null, null, null, null, opts.toBundle())
            } else {
                startActivity(settingsIntent)
            }
        } catch (t: Throwable) {
            Timber.w(t, "PendingIntent settings launch failed, falling back to startActivity")
            try {
                startActivity(settingsIntent)
            } catch (e: Throwable) {
                Timber.e(e, "Failed to open SettingsActivity from BubbleService")
                Toast.makeText(
                    this,
                    "باز کردن تنظیمات از روی بازی مسدود شد؛ از برنامه اصلی وارد تنظیمات شوید.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun updateBubbleVisual(active: Boolean) {
        val accent = if (active) Color.parseColor("#00E5FF") else Color.parseColor("#78909C")
        bubbleBg?.setStroke(dp(2f), accent)
        iconView?.setImageDrawable(HamburgerDrawable(accent))
    }

    private fun dp(value: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        resources.displayMetrics
    ).toInt()

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        closeMenu()
        bubbleContainer?.let {
            try {
                windowManager.removeViewImmediate(it)
            } catch (_: Throwable) {
            }
        }
        bubbleContainer = null
        prefs.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private class HamburgerDrawable(color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            strokeWidth = 5f
            strokeCap = Paint.Cap.ROUND
            style = Paint.Style.STROKE
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val left = b.left + w * 0.16f
            val right = b.right - w * 0.16f
            canvas.drawLine(left, b.top + h * 0.28f, right, b.top + h * 0.28f, paint)
            canvas.drawLine(left, b.top + h * 0.50f, right, b.top + h * 0.50f, paint)
            canvas.drawLine(left, b.top + h * 0.72f, right, b.top + h * 0.72f, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        private const val LONG_PRESS_MS = 500L
    }
}
