package com.codm.assist

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codm.assist.assist.AssistService
import com.codm.assist.assist.AssistStatus
import com.codm.assist.inject.AssistAccessibilityService
import com.codm.assist.inject.ShizukuInjector
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import timber.log.Timber

class MainActivity : ComponentActivity() {

    private var projectionResultCode: Int = Activity.RESULT_CANCELED
    private var projectionData: Intent? = null

    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Timber.treeCount == 0) {
            Timber.plant(Timber.DebugTree())
        }
        prefs = Prefs(this)
        enableEdgeToEdge()

        setContent {
            CodmAssistTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    MainScreen(
                        prefs = prefs,
                        hasStoredProjection = { projectionResultCode == Activity.RESULT_OK && projectionData != null },
                        onStoreProjection = { code, data ->
                            projectionResultCode = code
                            projectionData = data
                        },
                        onStartAssistService = {
                            val code = projectionResultCode
                            val data = projectionData
                            if (code == Activity.RESULT_OK && data != null) {
                                val intent = Intent(this, AssistService::class.java).apply {
                                    action = AssistService.ACTION_START
                                    putExtra(AssistService.EXTRA_RESULT_CODE, code)
                                    putExtra(AssistService.EXTRA_RESULT_DATA, data)
                                }
                                ContextCompat.startForegroundService(this, intent)
                                // MediaProjection consent tokens are single-use on Android 14
                                projectionResultCode = Activity.RESULT_CANCELED
                                projectionData = null
                                true
                            } else {
                                false
                            }
                        },
                        onStopAssistService = {
                            val intent = Intent(this, AssistService::class.java).apply {
                                action = AssistService.ACTION_STOP
                            }
                            startService(intent)
                        },
                        onOpenSettings = {
                            startActivity(Intent(this, SettingsActivity::class.java))
                        }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        prefs.release()
        super.onDestroy()
    }
}

private val TacticalColors = darkColorScheme(
    primary = Color(0xFF00E5FF),
    onPrimary = Color(0xFF001F24),
    secondary = Color(0xFF80DEEA),
    background = Color(0xFF0B0F14),
    surface = Color(0xFF131A22),
    surfaceVariant = Color(0xFF1B2430),
    onBackground = Color(0xFFECEFF4),
    onSurface = Color(0xFFECEFF4),
    error = Color(0xFFFF5252)
)

@Composable
fun CodmAssistTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TacticalColors,
        content = content
    )
}

enum class PermissionStep(
    val index: Int,
    val titleFa: String,
    val explanationFa: String,
    val whyNeededFa: String,
    val icon: ImageVector
) {
    OVERLAY(
        index = 0,
        titleFa = "۱. مجوز نمایش روی سایر برنامه‌ها (Overlay)",
        explanationFa = "برای نمایش دایره میدان دید (FOV)، کادرهای فیروزه‌ای هدف و حباب شناور کنترل روی صفحه بازی لازم است.",
        whyNeededFa = "چرا لازم است؟ بدون این مجوز هیچ لایه راهنما یا دکمه شناوری روی بازی نمایش داده نمی‌شود.",
        icon = Icons.Default.Layers
    ),
    ACCESSIBILITY(
        index = 1,
        titleFa = "۲. سرویس دسترس‌پذیری (Accessibility)",
        explanationFa = "سرویس دسترس‌پذیری به عنوان مسیر پشتیبان شبیه‌سازی لمس عمل می‌کند تا هنگام قطع شدن Shizuku، برنامه بدون توقف ادامه دهد.",
        whyNeededFa = "چرا لازم است؟ در نبود Shizuku یا هنگام خطای آن، تنها راه تزریق لمس بدون روت همین سرویس است.",
        icon = Icons.Default.TouchApp
    ),
    SHIZUKU(
        index = 2,
        titleFa = "۳. Shizuku و اشکال‌زدایی بی‌سیم (Wireless Debugging)",
        explanationFa = "برنامه از طریق Shizuku رویدادهای لمسی واقعی (MotionEvent) را با تأخیر بسیار کم ارسال می‌کند. ابتدا Wireless Debugging را فعال کرده، Shizuku را جفت (Pair) و اجرا کنید و سپس دسترسی را بدهید.",
        whyNeededFa = "چرا لازم است؟ برای هدف‌گیری روان ۳۰ هرتز و شلیک هم‌زمان بدون روت، مجوز سطح شل Shizuku الزامی است.",
        icon = Icons.Default.Security
    ),
    MEDIA_PROJECTION(
        index = 3,
        titleFa = "۴. مجوز ضبط صفحه (MediaProjection)",
        explanationFa = "برای خواندن فریم‌های تصویر بازی (حداکثر ۳۰ فریم و عرض ۱۲۸۰ پیکسل) جهت تشخیص هدف روی دستگاه بدون ارسال به اینترنت استفاده می‌شود.",
        whyNeededFa = "چرا لازم است؟ بدون دسترسی به تصویر صفحه، تشخیص هدف و ردیابی امکان‌پذیر نیست.",
        icon = Icons.Default.Cast
    ),
    BATTERY(
        index = 4,
        titleFa = "۵. معافیت بهینه‌سازی باتری (Battery Optimization)",
        explanationFa = "به سیستم اجازه می‌دهد سرویس پیش‌زمینه پردازش تصویر را در حین اجرای سنگین بازی محدود یا متوقف نکند.",
        whyNeededFa = "چرا لازم است؟ مدیریت باتری تهاجمی اندروید باعث قطع شدن ناگهانی سرویس هنگام بازی می‌شود.",
        icon = Icons.Default.BatteryChargingFull
    )
}

data class PermissionSnapshot(
    val overlayGranted: Boolean = false,
    val accessibilityGranted: Boolean = false,
    val shizukuGranted: Boolean = false,
    val shizukuRunning: Boolean = false,
    val shizukuInstalled: Boolean = false,
    val projectionGranted: Boolean = false,
    val batteryExempt: Boolean = false
) {
    fun isStepGranted(step: PermissionStep): Boolean = when (step) {
        PermissionStep.OVERLAY -> overlayGranted
        PermissionStep.ACCESSIBILITY -> accessibilityGranted
        PermissionStep.SHIZUKU -> shizukuGranted
        PermissionStep.MEDIA_PROJECTION -> projectionGranted
        PermissionStep.BATTERY -> batteryExempt
    }

    fun firstMissingStep(): PermissionStep? = PermissionStep.entries.firstOrNull { !isStepGranted(it) }

    fun missingNamesFa(): List<String> = PermissionStep.entries
        .filter { !isStepGranted(it) }
        .map { it.titleFa }

    val allGranted: Boolean get() = firstMissingStep() == null
}

private fun checkPermissions(
    context: Context,
    hasProjectionConsent: Boolean
): PermissionSnapshot {
    val overlay = Settings.canDrawOverlays(context)
    val accessibility = AssistAccessibilityService.isConnected() || isAccessibilityEnabledInSettings(context)
    val shizukuInstalled = isPackageInstalled(context, "moe.shizuku.privileged.api")
    val shizukuRunning = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }
    val shizukuGranted = shizukuRunning && ShizukuInjector.isPermissionGranted()
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val battery = pm.isIgnoringBatteryOptimizations(context.packageName)

    return PermissionSnapshot(
        overlayGranted = overlay,
        accessibilityGranted = accessibility,
        shizukuGranted = shizukuGranted,
        shizukuRunning = shizukuRunning,
        shizukuInstalled = shizukuInstalled,
        projectionGranted = hasProjectionConsent,
        batteryExempt = battery
    )
}

private fun isAccessibilityEnabledInSettings(context: Context): Boolean {
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    return enabled.contains(context.packageName)
}

private fun isPackageInstalled(context: Context, packageName: String): Boolean {
    return try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}

@SuppressLint("BatteryLife")
@Composable
private fun MainScreen(
    prefs: Prefs,
    hasStoredProjection: () -> Boolean,
    onStoreProjection: (Int, Intent?) -> Unit,
    onStartAssistService: () -> Boolean,
    onStopAssistService: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val serviceStatus by AssistService.status.collectAsStateWithLifecycle()
    val config by prefs.config.collectAsStateWithLifecycle()

    var perms by remember { mutableStateOf(checkPermissions(context, hasStoredProjection())) }
    var wizardStepIndex by remember { mutableIntStateOf(0) }
    var showWizard by remember { mutableStateOf(!perms.allGranted) }
    var pendingAutoStartAfterProjection by remember { mutableStateOf(false) }
    var pendingLaunchAfterProjection by remember { mutableStateOf(false) }
    var showGameDialog by remember { mutableStateOf(false) }

    val refreshPermissions = {
        perms = checkPermissions(context, hasStoredProjection())
    }

    val showSnackbar: (String) -> Unit = { message ->
        scope.launch {
            snackbarHostState.showSnackbar(message)
        }
    }

    val launchSelectedGame: () -> Unit = {
        val pkg = prefs.current().targetPackage
        if (!GameHelper.launchGame(context, pkg, fromBackgroundService = false)) {
            showSnackbar("بازی $pkg روی گوشی یافت نشد یا قابل اجرا نیست.")
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            showSnackbar("مجوز اعلان رد شد؛ نوار وضعیت سرویس ممکن است نمایش داده نشود.")
        }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            onStoreProjection(result.resultCode, result.data)
            refreshPermissions()
            if (pendingAutoStartAfterProjection) {
                val shouldLaunch = pendingLaunchAfterProjection
                pendingAutoStartAfterProjection = false
                pendingLaunchAfterProjection = false
                if (!onStartAssistService()) {
                    showSnackbar("خطا در شروع سرویس ضبط صفحه.")
                } else if (shouldLaunch) {
                    launchSelectedGame()
                }
            } else {
                showSnackbar("مجوز ضبط صفحه با موفقیت ثبت شد.")
            }
        } else {
            pendingAutoStartAfterProjection = false
            pendingLaunchAfterProjection = false
            showSnackbar("کاربر مجوز ضبط صفحه (MediaProjection) را رد کرد.")
        }
    }

    val genericSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshPermissions()
    }

    // Listen to Shizuku permission result & lifecycle resume
    DisposableEffect(lifecycleOwner) {
        val shizukuListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            refreshPermissions()
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                showSnackbar("مجوز Shizuku تأیید شد.")
            } else {
                showSnackbar("مجوز Shizuku رد شد.")
            }
        }
        val binderListener = Shizuku.OnBinderReceivedListener { refreshPermissions() }

        Shizuku.addRequestPermissionResultListener(shizukuListener)
        Shizuku.addBinderReceivedListener(binderListener)

        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        onDispose {
            Shizuku.removeRequestPermissionResultListener(shizukuListener)
            Shizuku.removeBinderReceivedListener(binderListener)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Request notification permission once on Android 13+
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    // Surface service errors as Persian Snackbars
    LaunchedEffect(serviceStatus.lastErrorFa) {
        val err = serviceStatus.lastErrorFa
        if (!err.isNullOrBlank()) {
            snackbarHostState.showSnackbar(err)
            AssistService.clearError()
        }
    }

    if (showWizard && wizardStepIndex > 0) {
        BackHandler {
            wizardStepIndex--
        }
    }

    val requestMediaProjection: () -> Unit = {
        try {
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (t: Throwable) {
            showSnackbar("خطا در درخواست ضبط صفحه: ${t.message ?: "نامشخص"}")
        }
    }

    val startAssist: (Boolean) -> Unit = { launchGameAfter ->
        refreshPermissions()
        val missing = perms.firstMissingStep()
        if (missing != null) {
            val missingNames = perms.missingNamesFa().joinToString("، ")
            showSnackbar("شروع ممکن نیست؛ مجوز(های) ناقص: $missingNames")
            wizardStepIndex = missing.index
            showWizard = true
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (!onStartAssistService()) {
                showSnackbar("توکن ضبط صفحه منقضی شده است؛ لطفاً دوباره تأیید کنید.")
                pendingAutoStartAfterProjection = true
                pendingLaunchAfterProjection = launchGameAfter
                requestMediaProjection()
            } else if (launchGameAfter) {
                launchSelectedGame()
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        contentWindowInsets = WindowInsets.safeDrawing
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            if (showWizard) {
                OnboardingWizardView(
                    step = PermissionStep.entries[wizardStepIndex],
                    perms = perms,
                    onRefresh = refreshPermissions,
                    onGrantStep = { step ->
                        when (step) {
                            PermissionStep.OVERLAY -> {
                                try {
                                    val intent = Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                    genericSettingsLauncher.launch(intent)
                                } catch (t: Throwable) {
                                    showSnackbar("باز کردن تنظیمات Overlay ناموفق بود: ${t.message}")
                                }
                            }

                            PermissionStep.ACCESSIBILITY -> {
                                try {
                                    genericSettingsLauncher.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                } catch (t: Throwable) {
                                    showSnackbar("باز کردن تنظیمات دسترس‌پذیری ناموفق بود: ${t.message}")
                                }
                            }

                            PermissionStep.SHIZUKU -> {
                                when {
                                    perms.shizukuRunning && !perms.shizukuGranted -> {
                                        try {
                                            Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
                                        } catch (t: Throwable) {
                                            showSnackbar("خطا در درخواست مجوز Shizuku: ${t.message}")
                                        }
                                    }

                                    perms.shizukuInstalled -> {
                                        val launchIntent = context.packageManager
                                            .getLaunchIntentForPackage("moe.shizuku.privileged.api")
                                        if (launchIntent != null) {
                                            genericSettingsLauncher.launch(launchIntent)
                                        } else {
                                            showSnackbar("اپلیکیشن Shizuku باز نشد؛ از بخش Developer Options اشکال‌زدایی بی‌سیم را فعال کنید.")
                                        }
                                    }

                                    else -> {
                                        showSnackbar("اپلیکیشن Shizuku نصب نیست. ابتدا Shizuku را نصب و با Wireless Debugging جفت کنید.")
                                        try {
                                            genericSettingsLauncher.launch(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                                        } catch (_: Throwable) {
                                        }
                                    }
                                }
                            }

                            PermissionStep.MEDIA_PROJECTION -> {
                                requestMediaProjection()
                            }

                            PermissionStep.BATTERY -> {
                                try {
                                    val intent = Intent(
                                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                    genericSettingsLauncher.launch(intent)
                                } catch (_: Throwable) {
                                    try {
                                        genericSettingsLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                    } catch (t: Throwable) {
                                        showSnackbar("باز کردن تنظیمات باتری ناموفق بود: ${t.message}")
                                    }
                                }
                            }
                        }
                    },
                    onPrevious = { if (wizardStepIndex > 0) wizardStepIndex-- },
                    onNext = {
                        if (wizardStepIndex < PermissionStep.entries.lastIndex) {
                            wizardStepIndex++
                        } else {
                            refreshPermissions()
                            val missing = perms.firstMissingStep()
                            if (missing != null) {
                                showSnackbar("هنوز مجوز ناقص دارید: ${missing.titleFa}")
                                wizardStepIndex = missing.index
                            } else {
                                showWizard = false
                            }
                        }
                    },
                    onGoDashboard = { showWizard = false },
                    onOpenSettings = onOpenSettings
                )
            } else {
                DashboardView(
                    perms = perms,
                    status = serviceStatus,
                    config = config,
                    onStartOnly = { startAssist(false) },
                    onStartAndLaunchGame = { startAssist(true) },
                    onLaunchGameOnly = launchSelectedGame,
                    onStop = onStopAssistService,
                    onRestartProjection = {
                        pendingAutoStartAfterProjection = true
                        pendingLaunchAfterProjection = false
                        requestMediaProjection()
                    },
                    onOpenWizard = {
                        wizardStepIndex = perms.firstMissingStep()?.index ?: 0
                        showWizard = true
                    },
                    onOpenGameSelector = { showGameDialog = true },
                    onOpenSettings = onOpenSettings,
                    onRefresh = refreshPermissions
                )
            }

            if (showGameDialog) {
                GameSelectorDialog(
                    prefs = prefs,
                    config = config,
                    onDismiss = { showGameDialog = false },
                    onShowMessage = showSnackbar,
                    onStartAndLaunchGame = {
                        if (serviceStatus.running) {
                            launchSelectedGame()
                        } else {
                            startAssist(true)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun OnboardingWizardView(
    step: PermissionStep,
    perms: PermissionSnapshot,
    onRefresh: () -> Unit,
    onGrantStep: (PermissionStep) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onGoDashboard: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val isGranted = perms.isStepGranted(step)
    val scroll = rememberScrollState()

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Left rail: 5-step progress checklist
        Card(
            modifier = Modifier
                .weight(0.36f)
                .fillMaxSize(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "راه‌اندازی مجوزهای CODM Assist",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "هر ۵ مجوز برای شروع الزامی است",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                )
                Spacer(Modifier.height(4.dp))

                PermissionStep.entries.forEach { item ->
                    val ok = perms.isStepGranted(item)
                    val selected = item == step
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (selected) MaterialTheme.colorScheme.surfaceVariant
                                else Color.Transparent
                            )
                            .border(
                                width = if (selected) 1.dp else 0.dp,
                                color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (ok) Icons.Default.CheckCircle else item.icon,
                            contentDescription = item.titleFa,
                            tint = if (ok) Color(0xFF00E676) else if (selected) MaterialTheme.colorScheme.primary else Color(0xFF90A4AE),
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = item.titleFa,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1
                        )
                    }
                }

                Spacer(Modifier.weight(1f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onGoDashboard,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("wizard_dashboard_button")
                    ) {
                        Text("داشبورد")
                    }
                    FilledTonalButton(
                        onClick = onOpenSettings,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("wizard_settings_button")
                    ) {
                        Text("تنظیمات")
                    }
                }
            }
        }

        // Right pane: Current permission step detail
        Card(
            modifier = Modifier
                .weight(0.64f)
                .fillMaxSize(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp)
                    .verticalScroll(scroll),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = step.icon,
                                contentDescription = step.titleFa,
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        Column {
                            Text(
                                text = step.titleFa,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (isGranted) "وضعیت: فعال و تأیید شده" else "وضعیت: در انتظار فعال‌سازی",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (isGranted) Color(0xFF00E676) else Color(0xFFFFB300)
                            )
                        }
                    }

                    Text(
                        text = step.explanationFa,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = step.whyNeededFa,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.padding(12.dp)
                        )
                    }

                    if (step == PermissionStep.SHIZUKU) {
                        val shizukuStatusText = when {
                            perms.shizukuGranted -> "سرویس Shizuku متصل و مجوز تأیید شده است."
                            perms.shizukuRunning -> "سرویس Shizuku در حال اجراست؛ دکمه زیر را برای تأیید مجوز بزنید."
                            perms.shizukuInstalled -> "Shizuku نصب است اما فعال نیست. آن را باز کرده و با Wireless Debugging استارت بزنید."
                            else -> "اپلیکیشن Shizuku یافت نشد. ابتدا آن را نصب و جفت کنید."
                        }
                        Text(
                            text = shizukuStatusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFFCA28)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (step.index > 0) {
                        OutlinedButton(
                            onClick = onPrevious,
                            modifier = Modifier.testTag("wizard_prev_button")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "مرحله قبل")
                            Spacer(Modifier.width(6.dp))
                            Text("قبلی")
                        }
                    }

                    Button(
                        onClick = { onGrantStep(step) },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("wizard_grant_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isGranted) Color(0xFF00C853) else MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Text(
                            text = if (isGranted) "تأیید شده (بررسی مجدد)" else "اعطای مجوز / باز کردن تنظیمات",
                            fontWeight = FontWeight.Bold
                        )
                    }

                    FilledTonalButton(
                        onClick = onRefresh,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("wizard_refresh_button")
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "بررسی وضعیت")
                    }

                    Button(
                        onClick = onNext,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("wizard_next_button")
                    ) {
                        Text(if (step.index == PermissionStep.entries.lastIndex) "پایان و ورود" else "بعدی")
                        Spacer(Modifier.width(6.dp))
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "مرحله بعد")
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardView(
    perms: PermissionSnapshot,
    status: AssistStatus,
    config: AssistConfig,
    onStartOnly: () -> Unit,
    onStartAndLaunchGame: () -> Unit,
    onLaunchGameOnly: () -> Unit,
    onStop: () -> Unit,
    onRestartProjection: () -> Unit,
    onOpenWizard: () -> Unit,
    onOpenGameSelector: () -> Unit,
    onOpenSettings: () -> Unit,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
    val isGameInstalled = remember(config.targetPackage) {
        GameHelper.isLaunchableInstalled(context, config.targetPackage)
    }

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Left column: Control + Target Game Card + Start/Launch/Stop
        Card(
            modifier = Modifier
                .weight(0.48f)
                .fillMaxSize(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "CODM Assist",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        FilledTonalButton(
                            onClick = onOpenSettings,
                            modifier = Modifier.testTag("open_settings_button")
                        ) {
                            Icon(Icons.Default.Settings, contentDescription = "تنظیمات")
                            Spacer(Modifier.width(6.dp))
                            Text("تنظیمات")
                        }
                    }

                    Text(
                        text = "پردازش کاملاً محلی روی گوشی • بدون روت • حداکثر ۳۰ فریم",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )

                    // Target Game Profile & Address Card
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.SportsEsports,
                                        contentDescription = "بازی هدف",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = config.targetDisplayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = if (isGameInstalled) "نصب‌شده" else "نصب نیست",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isGameInstalled) Color(0xFF00E676) else Color(0xFFFFCA28)
                                    )
                                }
                                Text(
                                    text = "آدرس: ${config.targetPackage}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                )
                                Text(
                                    text = "پروفایل: ${config.targetPreset.labelFa}" +
                                        if (config.onlyInTargetGame) " • قفل خودکار روی بازی" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = onOpenGameSelector,
                                modifier = Modifier.testTag("select_game_button")
                            ) {
                                Text("انتخاب بازی")
                            }
                        }
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = if (status.running) "وضعیت سرویس: در حال اجرا" else "وضعیت سرویس: متوقف",
                                fontWeight = FontWeight.Bold,
                                color = if (status.running) Color(0xFF00E676) else Color(0xFFFFB300)
                            )
                            Text(
                                text = "موتور تشخیص: ${status.engineMode} | تزریق: ${status.injectorBackend}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = "نرخ فریم: ${"%.1f".format(status.fps)} FPS | Gain: ${"%.2f".format(config.gain)} | FOV: ${config.fov.toInt()}px",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    if (status.projectionStoppedNeedsRestart && !status.running) {
                        Surface(
                            color = Color(0x33FFC107),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "ضبط صفحه قطع شد. برای ادامه دوباره مجوز ضبط صفحه را صادر کنید.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFFFFD54F)
                                )
                                Button(
                                    onClick = onRestartProjection,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("restart_projection_cta")
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = "راه‌اندازی مجدد")
                                    Spacer(Modifier.width(6.dp))
                                    Text("راه‌اندازی مجدد ضبط صفحه")
                                }
                            }
                        }
                    }

                    if (!status.warningBannerFa.isNullOrBlank()) {
                        Surface(
                            color = Color(0x33FF5252),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = status.warningBannerFa,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFFF8A80),
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (!status.running) {
                        Button(
                            onClick = onStartAndLaunchGame,
                            modifier = Modifier
                                .weight(1.35f)
                                .height(50.dp)
                                .testTag("start_and_launch_game_button")
                        ) {
                            Icon(Icons.Default.SportsEsports, contentDescription = "شروع و اجرای بازی")
                            Spacer(Modifier.width(6.dp))
                            Text("شروع و اجرای بازی", fontWeight = FontWeight.Bold)
                        }

                        FilledTonalButton(
                            onClick = onStartOnly,
                            modifier = Modifier
                                .weight(0.85f)
                                .height(50.dp)
                                .testTag("start_service_button")
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "فقط شروع")
                            Spacer(Modifier.width(4.dp))
                            Text("شروع")
                        }
                    } else {
                        Button(
                            onClick = onLaunchGameOnly,
                            modifier = Modifier
                                .weight(1.2f)
                                .height(50.dp)
                                .testTag("launch_game_button")
                        ) {
                            Icon(Icons.Default.SportsEsports, contentDescription = "اجرای بازی")
                            Spacer(Modifier.width(6.dp))
                            Text("اجرای بازی", fontWeight = FontWeight.Bold)
                        }

                        Button(
                            onClick = onStop,
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier
                                .weight(0.8f)
                                .height(50.dp)
                                .testTag("stop_service_button")
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = "توقف")
                            Spacer(Modifier.width(4.dp))
                            Text("توقف", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // Right column: 5 Permission status checklist
        Card(
            modifier = Modifier
                .weight(0.52f)
                .fillMaxSize(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "وضعیت ۵ مجوز الزامی",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onRefresh,
                                modifier = Modifier.testTag("refresh_permissions_button")
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = "بررسی مجدد", modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("بررسی")
                            }
                            FilledTonalButton(
                                onClick = onOpenWizard,
                                modifier = Modifier.testTag("open_wizard_button")
                            ) {
                                Text("ویزارد مراحل")
                            }
                        }
                    }

                    PermissionStep.entries.forEach { item ->
                        val ok = perms.isStepGranted(item)
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = if (ok) Icons.Default.CheckCircle else Icons.Default.ErrorOutline,
                                        contentDescription = item.titleFa,
                                        tint = if (ok) Color(0xFF00E676) else Color(0xFFFF5252),
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Text(
                                        text = item.titleFa,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                                Text(
                                    text = if (ok) "تأیید" else "ناقص",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (ok) Color(0xFF00E676) else Color(0xFFFF5252)
                                )
                            }
                        }
                    }
                }

                Text(
                    text = if (perms.allGranted) {
                        "همه مجوزها آماده است. دکمه «شروع دستیار» را بزنید و وارد بازی شوید."
                    } else {
                        "هشدار: تا زمانی که هر یک از مجوزهای بالا ناقص باشد، شروع دستیار مسدود است."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (perms.allGranted) Color(0xFF00E676) else Color(0xFFFFCA28)
                )
            }
        }
    }
}

private const val SHIZUKU_REQUEST_CODE = 10042
