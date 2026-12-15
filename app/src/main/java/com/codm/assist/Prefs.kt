package com.codm.assist

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class DetectorMode(val storageKey: String, val labelFa: String) {
    AUTO("auto", "خودکار (ONNX / پشتیبان)"),
    FULL("full", "فقط مدل ONNX"),
    FALLBACK("fallback", "فقط تشخیص تصویری (پشتیبان)");

    companion object {
        fun fromKey(key: String?): DetectorMode =
            entries.firstOrNull { it.storageKey == key } ?: AUTO
    }
}

enum class TargetColorMode(val storageKey: String, val labelFa: String) {
    ALL_COLORS("all_colors", "هوشمند: همه رنگ‌ها (ضد در و دیوار)"),
    RED_ONLY("red_only", "فقط رنگ قرمز (تارگت تمرینی)"),
    CUSTOM_COLOR("custom_color", "رنگ اختصاصی بازی (Custom Color)");

    companion object {
        fun fromKey(key: String?): TargetColorMode =
            entries.firstOrNull { it.storageKey == key } ?: ALL_COLORS
    }
}

enum class GamePreset(val storageKey: String, val labelFa: String) {
    CODM("codm", "کالاف دیوتی (CODM استاندارد)"),
    CUSTOM_SKIN_COLOR("custom_skin", "بازی شخصی (اسکین/نوار رنگی)"),
    INDIE_FAST("indie_fast", "بازی شخصی (حرکت سریع)");

    companion object {
        fun fromKey(key: String?): GamePreset =
            entries.firstOrNull { it.storageKey == key } ?: CODM
    }
}

data class GameProfile(
    val packageName: String,
    val displayName: String,
    val preset: GamePreset = GamePreset.CODM,
    val gain: Float = AssistConfig.DEFAULT_GAIN,
    val fov: Float = AssistConfig.DEFAULT_FOV,
    val smooth: Float = AssistConfig.DEFAULT_SMOOTH,
    val triggerRadius: Float = AssistConfig.DEFAULT_TRIGGER_RADIUS,
    val cooldownMs: Long = AssistConfig.DEFAULT_COOLDOWN_MS,
    val targetColorMode: TargetColorMode = TargetColorMode.ALL_COLORS,
    val customHueDeg: Int = AssistConfig.DEFAULT_CUSTOM_HUE_DEG,
    val bodyFrameEnabled: Boolean = false,
    val motionThreshold: Int = AssistConfig.DEFAULT_MOTION_THRESHOLD,
    val onlyInTargetGame: Boolean = false,
    val customModelPath: String = ""
)

data class AssistConfig(
    val gain: Float = DEFAULT_GAIN,
    val fov: Float = DEFAULT_FOV,
    val smooth: Float = DEFAULT_SMOOTH,
    val triggerRadius: Float = DEFAULT_TRIGGER_RADIUS,
    val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    val aimEnabled: Boolean = true,
    val triggerEnabled: Boolean = true,
    val detectorMode: DetectorMode = DetectorMode.AUTO,
    val targetColorMode: TargetColorMode = TargetColorMode.ALL_COLORS,
    val customHueDeg: Int = DEFAULT_CUSTOM_HUE_DEG,
    val bodyFrameEnabled: Boolean = false,
    val motionThreshold: Int = DEFAULT_MOTION_THRESHOLD,
    val overlayOpacity: Float = DEFAULT_OVERLAY_OPACITY,
    val fireX: Float = -1f,
    val fireY: Float = -1f,
    val assistActive: Boolean = true,
    val targetPackage: String = DEFAULT_TARGET_PACKAGE,
    val targetDisplayName: String = DEFAULT_TARGET_NAME,
    val targetPreset: GamePreset = GamePreset.CODM,
    val onlyInTargetGame: Boolean = false,
    val customModelPath: String = "",
    val savedProfiles: List<GameProfile> = emptyList()
) {
    companion object {
        const val DEFAULT_GAIN = 0.2f
        const val DEFAULT_FOV = 220f
        const val DEFAULT_SMOOTH = 0.5f
        const val DEFAULT_TRIGGER_RADIUS = 12f
        const val DEFAULT_COOLDOWN_MS = 120L
        const val DEFAULT_MOTION_THRESHOLD = 26
        const val DEFAULT_OVERLAY_OPACITY = 0.706f
        const val DEFAULT_CUSTOM_HUE_DEG = 55
        const val DEFAULT_TARGET_PACKAGE = "com.activision.callofduty.shooter"
        const val DEFAULT_TARGET_NAME = "Call of Duty: Mobile"
    }
}

class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(readConfig())
    val config: StateFlow<AssistConfig> = _config.asStateFlow()

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        _config.value = readConfig()
    }

    init {
        migrateLegacyPrefsIfNeeded()
        sp.registerOnSharedPreferenceChangeListener(listener)
        _config.value = readConfig()
    }

    private fun migrateLegacyPrefsIfNeeded() {
        val version = sp.getInt(KEY_PREFS_VERSION, 1)
        if (version < CURRENT_PREFS_VERSION) {
            val profiles = parseProfiles(sp.getString(KEY_GAME_PROFILES_JSON, null))
                .map { it.copy(bodyFrameEnabled = false) }
            sp.edit()
                .putInt(KEY_PREFS_VERSION, CURRENT_PREFS_VERSION)
                .putBoolean(KEY_BODY_FRAME_ENABLED, false)
                .putString(KEY_GAME_PROFILES_JSON, serializeProfiles(profiles))
                .apply()
        }
    }

    fun current(): AssistConfig = _config.value

    private fun readConfig(): AssistConfig {
        val pkg = sp.getString(KEY_TARGET_PACKAGE, AssistConfig.DEFAULT_TARGET_PACKAGE)
            ?.trim()
            ?.ifEmpty { AssistConfig.DEFAULT_TARGET_PACKAGE }
            ?: AssistConfig.DEFAULT_TARGET_PACKAGE
        val name = sp.getString(KEY_TARGET_NAME, AssistConfig.DEFAULT_TARGET_NAME)
            ?.trim()
            ?.ifEmpty { pkg }
            ?: AssistConfig.DEFAULT_TARGET_NAME
        val profiles = parseProfiles(sp.getString(KEY_GAME_PROFILES_JSON, null))

        return AssistConfig(
            gain = sp.getFloat(KEY_GAIN, AssistConfig.DEFAULT_GAIN).coerceIn(0.02f, 2.0f),
            fov = sp.getFloat(KEY_FOV, AssistConfig.DEFAULT_FOV).coerceIn(40f, 600f),
            smooth = sp.getFloat(KEY_SMOOTH, AssistConfig.DEFAULT_SMOOTH).coerceIn(0f, 0.95f),
            triggerRadius = sp.getFloat(KEY_TRIGGER_RADIUS, AssistConfig.DEFAULT_TRIGGER_RADIUS).coerceIn(4f, 60f),
            cooldownMs = sp.getLong(KEY_COOLDOWN_MS, AssistConfig.DEFAULT_COOLDOWN_MS).coerceIn(30L, 1000L),
            aimEnabled = sp.getBoolean(KEY_AIM_ENABLED, true),
            triggerEnabled = sp.getBoolean(KEY_TRIGGER_ENABLED, true),
            detectorMode = DetectorMode.fromKey(sp.getString(KEY_DETECTOR_MODE, DetectorMode.AUTO.storageKey)),
            targetColorMode = TargetColorMode.fromKey(sp.getString(KEY_TARGET_COLOR_MODE, TargetColorMode.ALL_COLORS.storageKey)),
            customHueDeg = sp.getInt(KEY_CUSTOM_HUE_DEG, AssistConfig.DEFAULT_CUSTOM_HUE_DEG).coerceIn(0, 359),
            bodyFrameEnabled = sp.getBoolean(KEY_BODY_FRAME_ENABLED, false),
            motionThreshold = sp.getInt(KEY_MOTION_THRESHOLD, AssistConfig.DEFAULT_MOTION_THRESHOLD).coerceIn(14, 55),
            overlayOpacity = sp.getFloat(KEY_OVERLAY_OPACITY, AssistConfig.DEFAULT_OVERLAY_OPACITY).coerceIn(0.15f, 1.0f),
            fireX = sp.getFloat(KEY_FIRE_X, -1f),
            fireY = sp.getFloat(KEY_FIRE_Y, -1f),
            assistActive = sp.getBoolean(KEY_ASSIST_ACTIVE, true),
            targetPackage = pkg,
            targetDisplayName = name,
            targetPreset = GamePreset.fromKey(sp.getString(KEY_TARGET_PRESET, GamePreset.CODM.storageKey)),
            onlyInTargetGame = sp.getBoolean(KEY_ONLY_IN_TARGET_GAME, false),
            customModelPath = sp.getString(KEY_CUSTOM_MODEL_PATH, "") ?: "",
            savedProfiles = profiles
        )
    }

    fun setGain(value: Float) {
        val v = value.coerceIn(0.02f, 2.0f)
        sp.edit().putFloat(KEY_GAIN, v).apply()
        syncCurrentToActiveProfile()
    }

    fun setFov(value: Float) {
        val v = value.coerceIn(40f, 600f)
        sp.edit().putFloat(KEY_FOV, v).apply()
        syncCurrentToActiveProfile()
    }

    fun setSmooth(value: Float) {
        val v = value.coerceIn(0f, 0.95f)
        sp.edit().putFloat(KEY_SMOOTH, v).apply()
        syncCurrentToActiveProfile()
    }

    fun setTriggerRadius(value: Float) {
        val v = value.coerceIn(4f, 60f)
        sp.edit().putFloat(KEY_TRIGGER_RADIUS, v).apply()
        syncCurrentToActiveProfile()
    }

    fun setCooldownMs(value: Long) {
        val v = value.coerceIn(30L, 1000L)
        sp.edit().putLong(KEY_COOLDOWN_MS, v).apply()
        syncCurrentToActiveProfile()
    }

    fun setAimEnabled(enabled: Boolean) {
        sp.edit().putBoolean(KEY_AIM_ENABLED, enabled).apply()
    }

    fun setTriggerEnabled(enabled: Boolean) {
        sp.edit().putBoolean(KEY_TRIGGER_ENABLED, enabled).apply()
    }

    fun setDetectorMode(mode: DetectorMode) {
        sp.edit().putString(KEY_DETECTOR_MODE, mode.storageKey).apply()
    }

    fun setTargetColorMode(mode: TargetColorMode) {
        sp.edit().putString(KEY_TARGET_COLOR_MODE, mode.storageKey).apply()
        syncCurrentToActiveProfile()
    }

    fun setCustomHueDeg(hueDeg: Int) {
        sp.edit().putInt(KEY_CUSTOM_HUE_DEG, hueDeg.coerceIn(0, 359)).apply()
        syncCurrentToActiveProfile()
    }

    fun setBodyFrameEnabled(enabled: Boolean) {
        sp.edit().putBoolean(KEY_BODY_FRAME_ENABLED, enabled).apply()
        syncCurrentToActiveProfile()
    }

    fun setMotionThreshold(threshold: Int) {
        sp.edit().putInt(KEY_MOTION_THRESHOLD, threshold.coerceIn(14, 55)).apply()
        syncCurrentToActiveProfile()
    }

    fun setOverlayOpacity(opacity: Float) {
        sp.edit().putFloat(KEY_OVERLAY_OPACITY, opacity.coerceIn(0.15f, 1.0f)).apply()
    }

    fun setFireButtonPosition(x: Float, y: Float) {
        sp.edit()
            .putFloat(KEY_FIRE_X, x)
            .putFloat(KEY_FIRE_Y, y)
            .apply()
    }

    fun setAssistActive(active: Boolean) {
        sp.edit().putBoolean(KEY_ASSIST_ACTIVE, active).apply()
    }

    fun setOnlyInTargetGame(enabled: Boolean) {
        sp.edit().putBoolean(KEY_ONLY_IN_TARGET_GAME, enabled).apply()
        syncCurrentToActiveProfile()
    }

    fun setCustomModelPath(path: String) {
        sp.edit().putString(KEY_CUSTOM_MODEL_PATH, path).apply()
        syncCurrentToActiveProfile()
    }

    /**
     * Selects or creates a per-game profile by packageName and loads its tuning values into live config.
     */
    fun selectOrCreateGameProfile(
        packageName: String,
        displayName: String,
        preset: GamePreset? = null,
        onlyInTargetGame: Boolean? = null
    ) {
        val cleanPkg = packageName.trim().ifEmpty { AssistConfig.DEFAULT_TARGET_PACKAGE }
        val cleanName = displayName.trim().ifEmpty { cleanPkg }
        val existingList = parseProfiles(sp.getString(KEY_GAME_PROFILES_JSON, null)).toMutableList()
        val existing = existingList.firstOrNull { it.packageName == cleanPkg }

        val resolvedPreset = preset ?: existing?.preset ?: if (cleanPkg == AssistConfig.DEFAULT_TARGET_PACKAGE) {
            GamePreset.CODM
        } else {
            GamePreset.INDIE_FAST
        }

        val profileToApply = if (existing != null && preset == null) {
            existing.copy(
                displayName = cleanName,
                onlyInTargetGame = onlyInTargetGame ?: existing.onlyInTargetGame
            )
        } else {
            val base = presetDefaults(cleanPkg, cleanName, resolvedPreset)
            if (existing != null) {
                base.copy(
                    onlyInTargetGame = onlyInTargetGame ?: existing.onlyInTargetGame,
                    customModelPath = existing.customModelPath
                )
            } else {
                base.copy(onlyInTargetGame = onlyInTargetGame ?: false)
            }
        }

        upsertProfileAndApply(existingList, profileToApply)
    }

    fun switchToSavedProfileIfPresent(packageName: String): Boolean {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty() || cleanPkg == current().targetPackage) return false
        val profiles = parseProfiles(sp.getString(KEY_GAME_PROFILES_JSON, null))
        val match = profiles.firstOrNull { it.packageName == cleanPkg } ?: return false
        applyProfileToPrefs(match, profiles)
        return true
    }

    private fun presetDefaults(pkg: String, name: String, preset: GamePreset): GameProfile = when (preset) {
        GamePreset.CODM -> GameProfile(
            packageName = pkg,
            displayName = name,
            preset = preset,
            gain = 0.2f,
            fov = 220f,
            smooth = 0.5f,
            triggerRadius = 12f,
            cooldownMs = 120L,
            targetColorMode = TargetColorMode.ALL_COLORS,
            customHueDeg = 55,
            bodyFrameEnabled = false,
            motionThreshold = 26
        )

        GamePreset.CUSTOM_SKIN_COLOR -> GameProfile(
            packageName = pkg,
            displayName = name,
            preset = preset,
            gain = 0.24f,
            fov = 250f,
            smooth = 0.42f,
            triggerRadius = 15f,
            cooldownMs = 110L,
            targetColorMode = TargetColorMode.CUSTOM_COLOR,
            customHueDeg = current().customHueDeg,
            bodyFrameEnabled = false,
            motionThreshold = 22
        )

        GamePreset.INDIE_FAST -> GameProfile(
            packageName = pkg,
            displayName = name,
            preset = preset,
            gain = 0.26f,
            fov = 260f,
            smooth = 0.38f,
            triggerRadius = 16f,
            cooldownMs = 100L,
            targetColorMode = TargetColorMode.ALL_COLORS,
            customHueDeg = 55,
            bodyFrameEnabled = false,
            motionThreshold = 20
        )
    }

    private fun syncCurrentToActiveProfile() {
        val cfg = readConfig()
        val list = cfg.savedProfiles.toMutableList()
        val existingIdx = list.indexOfFirst { it.packageName == cfg.targetPackage }
        val updated = GameProfile(
            packageName = cfg.targetPackage,
            displayName = cfg.targetDisplayName,
            preset = cfg.targetPreset,
            gain = cfg.gain,
            fov = cfg.fov,
            smooth = cfg.smooth,
            triggerRadius = cfg.triggerRadius,
            cooldownMs = cfg.cooldownMs,
            targetColorMode = cfg.targetColorMode,
            customHueDeg = cfg.customHueDeg,
            bodyFrameEnabled = cfg.bodyFrameEnabled,
            motionThreshold = cfg.motionThreshold,
            onlyInTargetGame = cfg.onlyInTargetGame,
            customModelPath = cfg.customModelPath
        )
        if (existingIdx >= 0) {
            list[existingIdx] = updated
        } else {
            list.add(0, updated)
        }
        sp.edit().putString(KEY_GAME_PROFILES_JSON, serializeProfiles(list)).apply()
    }

    private fun upsertProfileAndApply(
        list: MutableList<GameProfile>,
        profile: GameProfile
    ) {
        list.removeAll { it.packageName == profile.packageName }
        list.add(0, profile)
        if (list.size > MAX_SAVED_PROFILES) {
            list.subList(MAX_SAVED_PROFILES, list.size).clear()
        }
        applyProfileToPrefs(profile, list)
    }

    private fun applyProfileToPrefs(profile: GameProfile, profiles: List<GameProfile>) {
        sp.edit()
            .putString(KEY_TARGET_PACKAGE, profile.packageName)
            .putString(KEY_TARGET_NAME, profile.displayName)
            .putString(KEY_TARGET_PRESET, profile.preset.storageKey)
            .putFloat(KEY_GAIN, profile.gain.coerceIn(0.02f, 2.0f))
            .putFloat(KEY_FOV, profile.fov.coerceIn(40f, 600f))
            .putFloat(KEY_SMOOTH, profile.smooth.coerceIn(0f, 0.95f))
            .putFloat(KEY_TRIGGER_RADIUS, profile.triggerRadius.coerceIn(4f, 60f))
            .putLong(KEY_COOLDOWN_MS, profile.cooldownMs.coerceIn(30L, 1000L))
            .putString(KEY_TARGET_COLOR_MODE, profile.targetColorMode.storageKey)
            .putInt(KEY_CUSTOM_HUE_DEG, profile.customHueDeg.coerceIn(0, 359))
            .putBoolean(KEY_BODY_FRAME_ENABLED, profile.bodyFrameEnabled)
            .putInt(KEY_MOTION_THRESHOLD, profile.motionThreshold.coerceIn(14, 55))
            .putBoolean(KEY_ONLY_IN_TARGET_GAME, profile.onlyInTargetGame)
            .putString(KEY_CUSTOM_MODEL_PATH, profile.customModelPath)
            .putString(KEY_GAME_PROFILES_JSON, serializeProfiles(profiles))
            .apply()
    }

    fun resetDefaults() {
        sp.edit()
            .putFloat(KEY_GAIN, AssistConfig.DEFAULT_GAIN)
            .putFloat(KEY_FOV, AssistConfig.DEFAULT_FOV)
            .putFloat(KEY_SMOOTH, AssistConfig.DEFAULT_SMOOTH)
            .putFloat(KEY_TRIGGER_RADIUS, AssistConfig.DEFAULT_TRIGGER_RADIUS)
            .putLong(KEY_COOLDOWN_MS, AssistConfig.DEFAULT_COOLDOWN_MS)
            .putBoolean(KEY_AIM_ENABLED, true)
            .putBoolean(KEY_TRIGGER_ENABLED, true)
            .putString(KEY_DETECTOR_MODE, DetectorMode.AUTO.storageKey)
            .putString(KEY_TARGET_COLOR_MODE, TargetColorMode.ALL_COLORS.storageKey)
            .putInt(KEY_CUSTOM_HUE_DEG, AssistConfig.DEFAULT_CUSTOM_HUE_DEG)
            .putBoolean(KEY_BODY_FRAME_ENABLED, false)
            .putInt(KEY_MOTION_THRESHOLD, AssistConfig.DEFAULT_MOTION_THRESHOLD)
            .putFloat(KEY_OVERLAY_OPACITY, AssistConfig.DEFAULT_OVERLAY_OPACITY)
            .apply()
        syncCurrentToActiveProfile()
    }

    fun release() {
        sp.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private fun parseProfiles(json: String?): List<GameProfile> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            val out = ArrayList<GameProfile>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val pkg = obj.optString("pkg").trim()
                if (pkg.isEmpty()) continue
                out.add(
                    GameProfile(
                        packageName = pkg,
                        displayName = obj.optString("name", pkg).ifBlank { pkg },
                        preset = GamePreset.fromKey(obj.optString("preset")),
                        gain = obj.optDouble("gain", AssistConfig.DEFAULT_GAIN.toDouble()).toFloat(),
                        fov = obj.optDouble("fov", AssistConfig.DEFAULT_FOV.toDouble()).toFloat(),
                        smooth = obj.optDouble("smooth", AssistConfig.DEFAULT_SMOOTH.toDouble()).toFloat(),
                        triggerRadius = obj.optDouble("tr", AssistConfig.DEFAULT_TRIGGER_RADIUS.toDouble()).toFloat(),
                        cooldownMs = obj.optLong("cd", AssistConfig.DEFAULT_COOLDOWN_MS),
                        targetColorMode = TargetColorMode.fromKey(obj.optString("cm")),
                        customHueDeg = obj.optInt("hue", AssistConfig.DEFAULT_CUSTOM_HUE_DEG),
                        bodyFrameEnabled = obj.optBoolean("bf", false),
                        motionThreshold = obj.optInt("mt", AssistConfig.DEFAULT_MOTION_THRESHOLD),
                        onlyInTargetGame = obj.optBoolean("only", false),
                        customModelPath = obj.optString("model", "")
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun serializeProfiles(profiles: List<GameProfile>): String {
        val arr = JSONArray()
        for (p in profiles) {
            val obj = JSONObject()
            obj.put("pkg", p.packageName)
            obj.put("name", p.displayName)
            obj.put("preset", p.preset.storageKey)
            obj.put("gain", p.gain.toDouble())
            obj.put("fov", p.fov.toDouble())
            obj.put("smooth", p.smooth.toDouble())
            obj.put("tr", p.triggerRadius.toDouble())
            obj.put("cd", p.cooldownMs)
            obj.put("cm", p.targetColorMode.storageKey)
            obj.put("hue", p.customHueDeg)
            obj.put("bf", p.bodyFrameEnabled)
            obj.put("mt", p.motionThreshold)
            obj.put("only", p.onlyInTargetGame)
            obj.put("model", p.customModelPath)
            arr.put(obj)
        }
        return arr.toString()
    }

    companion object {
        private const val PREFS_NAME = "codm_assist_prefs"
        private const val MAX_SAVED_PROFILES = 10
        private const val KEY_GAIN = "gain"
        private const val KEY_FOV = "fov"
        private const val KEY_SMOOTH = "smooth"
        private const val KEY_TRIGGER_RADIUS = "trigger_radius"
        private const val KEY_COOLDOWN_MS = "cooldown_ms"
        private const val KEY_AIM_ENABLED = "aim_enabled"
        private const val KEY_TRIGGER_ENABLED = "trigger_enabled"
        private const val KEY_DETECTOR_MODE = "detector_mode"
        private const val KEY_TARGET_COLOR_MODE = "target_color_mode"
        private const val KEY_CUSTOM_HUE_DEG = "custom_hue_deg"
        private const val KEY_BODY_FRAME_ENABLED = "body_frame_enabled"
        private const val KEY_MOTION_THRESHOLD = "motion_threshold"
        private const val KEY_OVERLAY_OPACITY = "overlay_opacity"
        private const val KEY_FIRE_X = "fire_x"
        private const val KEY_FIRE_Y = "fire_y"
        private const val KEY_ASSIST_ACTIVE = "assist_active"
        private const val KEY_TARGET_PACKAGE = "target_package"
        private const val KEY_TARGET_NAME = "target_display_name"
        private const val KEY_TARGET_PRESET = "target_preset"
        private const val KEY_ONLY_IN_TARGET_GAME = "only_in_target_game"
        private const val KEY_CUSTOM_MODEL_PATH = "custom_model_path"
        private const val KEY_GAME_PROFILES_JSON = "game_profiles_json"
        private const val KEY_PREFS_VERSION = "prefs_schema_version"
        private const val CURRENT_PREFS_VERSION = 2
    }
}
