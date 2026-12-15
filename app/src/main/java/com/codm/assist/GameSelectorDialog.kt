package com.codm.assist

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun GameSelectorDialog(
    prefs: Prefs,
    config: AssistConfig,
    onDismiss: () -> Unit,
    onShowMessage: (String) -> Unit,
    onStartAndLaunchGame: () -> Unit
) {
    val context = LocalContext.current

    var packageInput by remember(config.targetPackage) { mutableStateOf(config.targetPackage) }
    var nameInput by remember(config.targetDisplayName) { mutableStateOf(config.targetDisplayName) }
    var selectedPreset by remember(config.targetPreset) { mutableStateOf(config.targetPreset) }
    var onlyInTarget by remember(config.onlyInTargetGame) { mutableStateOf(config.onlyInTargetGame) }
    var searchQuery by remember { mutableStateOf("") }
    var installedApps by remember { mutableStateOf<List<InstalledGameApp>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        installedApps = withContext(Dispatchers.IO) {
            GameHelper.queryLaunchableApps(context)
        }
        loadingApps = false
    }

    val modelPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val cleanPkg = packageInput.trim().ifEmpty { config.targetPackage }
            val result = GameHelper.importOnnxModelForPackage(context, uri, cleanPkg)
            result.onSuccess { path ->
                prefs.selectOrCreateGameProfile(
                    packageName = cleanPkg,
                    displayName = nameInput.trim().ifEmpty { GameHelper.resolveAppLabel(context, cleanPkg) },
                    preset = selectedPreset,
                    onlyInTargetGame = onlyInTarget
                )
                prefs.setCustomModelPath(path)
                onShowMessage("مدل اختصاصی ONNX برای این بازی بارگذاری شد.")
            }.onFailure { err ->
                onShowMessage("خطا در بارگذاری مدل: ${err.message ?: "فایل نامعتبر"}")
            }
        }
    }

    val filteredApps = remember(installedApps, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) installedApps
        else installedApps.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.90f),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.SportsEsports,
                            contentDescription = "انتخاب آدرس بازی",
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "آدرس بازی، پروفایل و اجرای مستقیم",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    TextButton(onClick = onDismiss) {
                        Text("بستن")
                    }
                }

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    // Left column: Manual package entry, preset, foreground lock, ONNX model
                    Column(
                        modifier = Modifier
                            .weight(0.52f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (config.savedProfiles.isNotEmpty()) {
                            Text(
                                text = "پروفایل‌های ذخیره‌شده",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                config.savedProfiles.forEach { prof ->
                                    FilterChip(
                                        selected = prof.packageName == packageInput.trim(),
                                        onClick = {
                                            packageInput = prof.packageName
                                            nameInput = prof.displayName
                                            selectedPreset = prof.preset
                                            onlyInTarget = prof.onlyInTargetGame
                                        },
                                        label = { Text(prof.displayName, maxLines = 1) }
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = packageInput,
                            onValueChange = { packageInput = it },
                            label = { Text("آدرس پکیج بازی (Package Name)") },
                            placeholder = { Text("مثلاً com.activision.callofduty.shooter") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("game_package_input")
                        )

                        OutlinedTextField(
                            value = nameInput,
                            onValueChange = { nameInput = it },
                            label = { Text("نام نمایشی بازی") },
                            placeholder = { Text("مثلاً بازی شخصی من") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("game_name_input")
                        )

                        Text(
                            text = "حالت پیش‌فرض تشخیص برای این بازی",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            GamePreset.entries.forEach { preset ->
                                FilterChip(
                                    selected = selectedPreset == preset,
                                    onClick = { selectedPreset = preset },
                                    label = { Text(preset.labelFa) }
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "فقط داخل این بازی فعال باشد",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "در منوی گوشی یا برنامه‌های دیگر خودکار مکث می‌کند (نیازمند سرویس دسترس‌پذیری).",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                                )
                            }
                            Switch(
                                checked = onlyInTarget,
                                onCheckedChange = { onlyInTarget = it },
                                modifier = Modifier.testTag("only_in_target_game_switch")
                            )
                        }

                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                val modelName = config.customModelPath
                                    .takeIf { it.isNotBlank() && File(it).exists() }
                                    ?.let { File(it).name }
                                Text(
                                    text = if (modelName != null) {
                                        "مدل اختصاصی فعال: $modelName"
                                    } else {
                                        "مدل ONNX اختصاصی تنظیم نشده (تشخیص تصویری هوشمند فعال است)"
                                    },
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = { modelPickerLauncher.launch(arrayOf("*/*")) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("import_onnx_button")
                                    ) {
                                        Icon(Icons.Default.UploadFile, contentDescription = "انتخاب فایل ONNX", modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("انتخاب فایل .onnx")
                                    }
                                    if (modelName != null) {
                                        IconButton(
                                            onClick = {
                                                GameHelper.deleteModelFileIfExists(config.customModelPath)
                                                prefs.setCustomModelPath("")
                                                onShowMessage("مدل اختصاصی حذف شد.")
                                            }
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.DeleteOutline,
                                                contentDescription = "حذف مدل",
                                                tint = MaterialTheme.colorScheme.error
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Text(
                            text = "نکته: اندروید بدون روت اجازه خواندن حافظه رم بازی دیگر را نمی‌دهد؛ با ثبت آدرس بازی، پروفایل سرعت/رنگ/مدل مختص آن ذخیره شده و بازی مستقیماً با دستیار اجرا می‌شود.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                        )
                    }

                    // Right column: Installed apps / games picker
                    Column(
                        modifier = Modifier
                            .weight(0.48f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            label = { Text("جستجو در بازی‌ها و برنامه‌های گوشی") },
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = "جستجو") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("search_installed_games_input")
                        )

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                .padding(6.dp)
                        ) {
                            when {
                                loadingApps -> {
                                    Text(
                                        text = "در حال بارگذاری لیست بازی‌ها...",
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.align(Alignment.Center)
                                    )
                                }

                                filteredApps.isEmpty() -> {
                                    Text(
                                        text = "برنامه‌ای با این نام یافت نشد؛ می‌توانید آدرس پکیج را دستی وارد کنید.",
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier
                                            .align(Alignment.Center)
                                            .padding(12.dp)
                                    )
                                }

                                else -> {
                                    LazyColumn(
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        items(filteredApps, key = { it.packageName }) { app ->
                                            val selected = app.packageName == packageInput.trim()
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(
                                                        if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                                        else MaterialTheme.colorScheme.surface
                                                    )
                                                    .border(
                                                        width = if (selected) 1.dp else 0.dp,
                                                        color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                                        shape = RoundedCornerShape(10.dp)
                                                    )
                                                    .clickable {
                                                        packageInput = app.packageName
                                                        nameInput = app.label
                                                        selectedPreset = if (app.packageName == AssistConfig.DEFAULT_TARGET_PACKAGE) {
                                                            GamePreset.CODM
                                                        } else {
                                                            GamePreset.INDIE_FAST
                                                        }
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                    ) {
                                                        Text(
                                                            text = app.label,
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            fontWeight = FontWeight.SemiBold,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        if (app.isGameCategory) {
                                                            Text(
                                                                text = "بازی",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = MaterialTheme.colorScheme.primary
                                                            )
                                                        }
                                                    }
                                                    Text(
                                                        text = app.packageName,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                                if (selected) {
                                                    Icon(
                                                        imageVector = Icons.Default.CheckCircle,
                                                        contentDescription = "انتخاب‌شده",
                                                        tint = Color(0xFF00E676),
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Bottom Save / Launch actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val cleanPkg = packageInput.trim()
                            if (cleanPkg.isEmpty()) {
                                onShowMessage("لطفاً آدرس پکیج بازی را وارد یا انتخاب کنید.")
                                return@OutlinedButton
                            }
                            val resolvedName = nameInput.trim().ifEmpty { GameHelper.resolveAppLabel(context, cleanPkg) }
                            prefs.selectOrCreateGameProfile(
                                packageName = cleanPkg,
                                displayName = resolvedName,
                                preset = selectedPreset,
                                onlyInTargetGame = onlyInTarget
                            )
                            onShowMessage("پروفایل بازی $resolvedName ذخیره شد.")
                            onDismiss()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("save_game_profile_button")
                    ) {
                        Text("ذخیره آدرس بازی")
                    }

                    Button(
                        onClick = {
                            val cleanPkg = packageInput.trim()
                            if (cleanPkg.isEmpty()) {
                                onShowMessage("لطفاً آدرس پکیج بازی را وارد یا انتخاب کنید.")
                                return@Button
                            }
                            val resolvedName = nameInput.trim().ifEmpty { GameHelper.resolveAppLabel(context, cleanPkg) }
                            prefs.selectOrCreateGameProfile(
                                packageName = cleanPkg,
                                displayName = resolvedName,
                                preset = selectedPreset,
                                onlyInTargetGame = onlyInTarget
                            )
                            onDismiss()
                            onStartAndLaunchGame()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("save_and_launch_game_button")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "اجرای بازی")
                        Spacer(Modifier.width(6.dp))
                        Text("ذخیره + شروع و اجرای بازی", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
