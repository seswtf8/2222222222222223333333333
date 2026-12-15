package com.codm.assist

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.codm.assist.aim.Calibrator
import com.codm.assist.inject.AccessibilityInjector
import com.codm.assist.inject.ShizukuInjector
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Live tuning UI & 300px/300ms horizontal drag calibration screen.
 * All changes persist immediately in SharedPreferences and apply live without restart.
 */
class SettingsActivity : ComponentActivity() {

    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        enableEdgeToEdge()

        setContent {
            CodmAssistTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    SettingsScreen(
                        prefs = prefs,
                        onBack = { finish() }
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

@Composable
private fun SettingsScreen(
    prefs: Prefs,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val config by prefs.config.collectAsStateWithLifecycle()

    val windowManager = remember { context.getSystemService(WindowManager::class.java) }
    val screenBounds = windowManager.currentWindowMetrics.bounds
    val screenW = screenBounds.width().coerceAtLeast(1)
    val screenH = screenBounds.height().coerceAtLeast(1)

    var degreesInput by remember { mutableStateOf("") }
    var isCalibrating by remember { mutableStateOf(false) }

    val showMessage: (String) -> Unit = { msg ->
        scope.launch { snackbarHostState.showSnackbar(msg) }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        contentWindowInsets = WindowInsets.safeDrawing
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp, vertical = 10.dp)
        ) {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("settings_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = "بازگشت",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    Text(
                        text = "تنظیمات زنده و کالیبراسیون",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                }

                OutlinedButton(
                    onClick = {
                        prefs.resetDefaults()
                        showMessage("مقادیر پیش‌فرض بازنشانی شد.")
                    },
                    modifier = Modifier.testTag("settings_reset_button")
                ) {
                    Icon(Icons.Default.Restore, contentDescription = "بازنشانی")
                    Spacer(Modifier.width(6.dp))
                    Text("پیش‌فرض")
                }
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Left column: Aim & Trigger tuning sliders
                Card(
                    modifier = Modifier
                        .weight(0.55f)
                        .fillMaxSize(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            ToggleRow(
                                label = "نشانه خودکار (Aim)",
                                checked = config.aimEnabled,
                                testTag = "switch_aim",
                                onCheckedChange = { prefs.setAimEnabled(it) },
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(12.dp))
                            ToggleRow(
                                label = "شلیک خودکار (Trigger)",
                                checked = config.triggerEnabled,
                                testTag = "switch_trigger",
                                onCheckedChange = { prefs.setTriggerEnabled(it) },
                                modifier = Modifier.weight(1f)
                            )
                        }

                        ToggleRow(
                            label = "تشخیص آزمایشی سیلوئت ایستاده (فقط محیط خلوت)",
                            checked = config.bodyFrameEnabled,
                            testTag = "switch_body_frame",
                            onCheckedChange = { prefs.setBodyFrameEnabled(it) },
                            modifier = Modifier.fillMaxWidth()
                        )

                        SliderRow(
                            title = "ضریب سرعت (Gain)",
                            valueLabel = String.format(Locale.US, "%.2f", config.gain),
                            value = config.gain,
                            range = 0.05f..1.0f,
                            testTag = "slider_gain",
                            onValueChange = { prefs.setGain(it) }
                        )

                        SliderRow(
                            title = "شعاع دید (FOV px)",
                            valueLabel = "${config.fov.toInt()} px",
                            value = config.fov,
                            range = 60f..500f,
                            testTag = "slider_fov",
                            onValueChange = { prefs.setFov(it) }
                        )

                        SliderRow(
                            title = "نرمی حرکت (Smooth)",
                            valueLabel = String.format(Locale.US, "%.2f", config.smooth),
                            value = config.smooth,
                            range = 0.0f..0.90f,
                            testTag = "slider_smooth",
                            onValueChange = { prefs.setSmooth(it) }
                        )

                        SliderRow(
                            title = "شعاع شلیک (Trigger Radius px)",
                            valueLabel = "${config.triggerRadius.toInt()} px",
                            value = config.triggerRadius,
                            range = 4f..40f,
                            testTag = "slider_trigger_radius",
                            onValueChange = { prefs.setTriggerRadius(it) }
                        )

                        SliderRow(
                            title = "تاخیر بین شلیک (Cooldown ms)",
                            valueLabel = "${config.cooldownMs} ms",
                            value = config.cooldownMs.toFloat(),
                            range = 50f..500f,
                            testTag = "slider_cooldown",
                            onValueChange = { prefs.setCooldownMs(it.roundToLong()) }
                        )

                        SliderRow(
                            title = "شفافیت لایه HUD (Opacity)",
                            valueLabel = "${(config.overlayOpacity * 100).toInt()}%",
                            value = config.overlayOpacity,
                            range = 0.2f..1.0f,
                            testTag = "slider_opacity",
                            onValueChange = { prefs.setOverlayOpacity(it) }
                        )

                        SliderRow(
                            title = "فیلتر ضد در و دیوار (آستانه حرکت)",
                            valueLabel = "${config.motionThreshold}",
                            value = config.motionThreshold.toFloat(),
                            range = 14f..55f,
                            testTag = "slider_motion_threshold",
                            onValueChange = { prefs.setMotionThreshold(it.toInt()) }
                        )
                    }
                }

                // Right column: Detector Mode + Calibration
                Card(
                    modifier = Modifier
                        .weight(0.45f)
                        .fillMaxSize(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "حالت تشخیص هدف (Detector Mode)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DetectorMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = config.detectorMode == mode,
                                    onClick = { prefs.setDetectorMode(mode) },
                                    label = { Text(mode.labelFa) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("mode_chip_${mode.storageKey}")
                                )
                            }
                        }

                        Text(
                            text = "نکته: فایل enemy.onnx در حال حاضر خالی است؛ بنابراین حالت MOTION+RED برای جلوگیری از کادر الکی روی در و دیوار، فقط روی هدف‌های در حال حرکت و نشانگر قرمز قفل می‌کند. برای تشخیص دشمن کاملاً ثابت در محیط شلوغ، از صفحه اصلی یک فایل مدل واقعی .onnx وارد کنید.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                        )

                        Text(
                            text = "فیلتر رنگ دشمن (تشخیص غیرقرمز)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            TargetColorMode.entries.forEach { colorMode ->
                                FilterChip(
                                    selected = config.targetColorMode == colorMode,
                                    onClick = { prefs.setTargetColorMode(colorMode) },
                                    label = { Text(colorMode.labelFa) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("color_chip_${colorMode.storageKey}")
                                )
                            }
                        }

                        if (config.targetColorMode == TargetColorMode.CUSTOM_COLOR) {
                            val huePreview = remember(config.customHueDeg) {
                                Color(android.graphics.Color.HSVToColor(floatArrayOf(config.customHueDeg.toFloat(), 0.92f, 0.95f)))
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "رنگ اختصاصی دشمن (${config.customHueDeg}°)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .background(huePreview)
                                        .border(1.5.dp, Color.White, CircleShape)
                                )
                            }
                            val swatches = remember {
                                listOf(
                                    "قرمز" to 0,
                                    "نارنجی" to 25,
                                    "زرد" to 55,
                                    "سبز" to 120,
                                    "آبی" to 220,
                                    "بنفش" to 285
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                swatches.forEach { (label, hue) ->
                                    val swatchColor = Color(android.graphics.Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.92f, 0.95f)))
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant)
                                            .clickable { prefs.setCustomHueDeg(hue) }
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(14.dp)
                                                .clip(CircleShape)
                                                .background(swatchColor)
                                        )
                                        Text(label, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                            Slider(
                                value = config.customHueDeg.toFloat(),
                                onValueChange = { prefs.setCustomHueDeg(it.toInt()) },
                                valueRange = 0f..359f,
                                modifier = Modifier.testTag("slider_custom_hue")
                            )
                        }

                        ToggleRow(
                            label = "فقط داخل بازی (${config.targetDisplayName})",
                            checked = config.onlyInTargetGame,
                            testTag = "switch_only_in_target_game",
                            onCheckedChange = { prefs.setOnlyInTargetGame(it) },
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(Modifier.height(4.dp))

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Tune,
                                contentDescription = "کالیبراسیون",
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "کالیبراسیون حساسیت (300px / 300ms)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        Text(
                            text = "وارد محیط Training Ground شوید، دکمه زیر را بزنید (پس از ۲ ثانیه مکث، یک کشش افقی ۳۰۰ پیکسلی در ۳۰۰ میلی‌ثانیه انجام می‌شود). سپس زاویه چرخش دوربین را بر حسب درجه وارد کنید.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                        )

                        Button(
                            onClick = {
                                if (isCalibrating) return@Button
                                isCalibrating = true
                                scope.launch {
                                    val shizuku = ShizukuInjector(screenW, screenH) {}
                                    val acc = AccessibilityInjector()
                                    val injector = when {
                                        shizuku.isReady() -> shizuku
                                        acc.isReady() -> acc
                                        else -> null
                                    }

                                    if (injector == null) {
                                        isCalibrating = false
                                        shizuku.release()
                                        showMessage("نه Shizuku و نه سرویس دسترس‌پذیری آماده نیست؛ اجرای درگ آزمایشی ممکن نیست.")
                                        return@launch
                                    }

                                    showMessage("۲ ثانیه تا اجرای درگ ۳۰۰ پیکسلی...")
                                    delay(2000L)
                                    val ok = Calibrator().runHorizontalDrag(
                                        injector = injector,
                                        startX = screenW * 0.5f,
                                        startY = screenH * 0.5f
                                    )
                                    shizuku.release()
                                    acc.release()
                                    isCalibrating = false
                                    if (ok) {
                                        showMessage("درگ ۳۰۰ پیکسلی انجام شد. زاویه چرخش را وارد کنید.")
                                    } else {
                                        showMessage("اجرای درگ کالیبراسیون با خطا مواجه شد.")
                                    }
                                }
                            },
                            enabled = !isCalibrating,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("calibration_drag_button")
                        ) {
                            Text(if (isCalibrating) "در حال اجرای درگ..." else "اجرای درگ 300px / 300ms")
                        }

                        OutlinedTextField(
                            value = degreesInput,
                            onValueChange = { degreesInput = it },
                            label = { Text("زاویه چرخش اندازه‌گیری‌شده (درجه)") },
                            placeholder = { Text("مثلاً 45") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("calibration_degrees_input")
                        )

                        Button(
                            onClick = {
                                val deg = degreesInput.trim().toFloatOrNull()
                                if (deg == null || deg <= 1f || deg > 360f) {
                                    showMessage("لطفاً یک زاویه معتبر بین ۱ تا ۳۶۰ درجه وارد کنید.")
                                } else {
                                    val newGain = Calibrator().computeGainFromDegrees(deg, screenW)
                                    prefs.setGain(newGain)
                                    showMessage(
                                        String.format(
                                            Locale.US,
                                            "Gain کالیبره شد و روی %.2f ذخیره گردید.",
                                            newGain
                                        )
                                    )
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("calibration_save_button")
                        ) {
                            Text("محاسبه و ذخیره Gain")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
private fun SliderRow(
    title: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    testTag: String,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            modifier = Modifier.testTag(testTag)
        )
    }
}
