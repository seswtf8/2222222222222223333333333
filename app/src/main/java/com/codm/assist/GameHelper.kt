package com.codm.assist

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import timber.log.Timber
import java.io.File

data class InstalledGameApp(
    val packageName: String,
    val label: String,
    val isGameCategory: Boolean,
    val icon: Drawable?
)

object GameHelper {

    fun queryLaunchableApps(context: Context): List<InstalledGameApp> {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(mainIntent, 0)
        }

        val seen = HashSet<String>()
        val items = ArrayList<InstalledGameApp>(resolveInfos.size)
        for (ri in resolveInfos) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == context.packageName || !seen.add(pkg)) continue
            val appInfo = ri.activityInfo.applicationInfo
            val isGame = (appInfo.category == ApplicationInfo.CATEGORY_GAME) ||
                @Suppress("DEPRECATION") ((appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0)
            val label = ri.loadLabel(pm).toString().takeIf { it.isNotBlank() } ?: pkg
            val icon = try {
                ri.loadIcon(pm)
            } catch (_: Throwable) {
                null
            }
            items.add(
                InstalledGameApp(
                    packageName = pkg,
                    label = label,
                    isGameCategory = isGame,
                    icon = icon
                )
            )
        }

        return items.sortedWith(
            compareByDescending<InstalledGameApp> { it.isGameCategory }
                .thenBy { it.label.lowercase() }
        )
    }

    fun resolveAppLabel(context: Context, packageName: String): String {
        val clean = packageName.trim()
        if (clean.isEmpty()) return ""
        return try {
            val pm = context.packageManager
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(clean, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(clean, 0)
            }
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: Throwable) {
            clean
        }
    }

    fun isLaunchableInstalled(context: Context, packageName: String): Boolean {
        val clean = packageName.trim()
        if (clean.isEmpty()) return false
        return try {
            context.packageManager.getLaunchIntentForPackage(clean) != null
        } catch (_: Throwable) {
            false
        }
    }

    fun launchGame(context: Context, packageName: String, fromBackgroundService: Boolean = false): Boolean {
        val clean = packageName.trim()
        if (clean.isEmpty()) return false
        val launchIntent = context.packageManager.getLaunchIntentForPackage(clean)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        } ?: return false

        return try {
            if (fromBackgroundService && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    context,
                    clean.hashCode(),
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val opts = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                pi.send(context, 0, null, null, null, null, opts.toBundle())
            } else {
                context.startActivity(launchIntent)
            }
            true
        } catch (t: Throwable) {
            Timber.w(t, "Failed to launch game package=%s", clean)
            false
        }
    }

    fun importOnnxModelForPackage(
        context: Context,
        sourceUri: Uri,
        packageName: String
    ): Result<String> {
        return try {
            val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
            val safeName = packageName.trim()
                .ifEmpty { "custom_game" }
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val destFile = File(modelsDir, "$safeName.onnx")

            val inputStream = context.contentResolver.openInputStream(sourceUri)
                ?: return Result.failure(IllegalStateException("فایل انتخاب‌شده قابل خواندن نیست."))

            inputStream.use { input ->
                destFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            if (destFile.length() < 128L) {
                destFile.delete()
                return Result.failure(IllegalArgumentException("حجم فایل مدل ONNX بسیار کم یا نامعتبر است."))
            }

            Result.success(destFile.absolutePath)
        } catch (t: Throwable) {
            Timber.e(t, "Failed to import ONNX model")
            Result.failure(t)
        }
    }

    fun deleteModelFileIfExists(path: String?) {
        if (path.isNullOrBlank()) return
        try {
            val file = File(path)
            if (file.exists()) {
                file.delete()
            }
        } catch (_: Throwable) {
        }
    }
}
