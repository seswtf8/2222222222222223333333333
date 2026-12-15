package com.codm.assist.detect

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import com.codm.assist.DetectorMode
import com.codm.assist.TargetColorMode
import timber.log.Timber
import java.nio.FloatBuffer
import java.util.EnumSet
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class SkeletonInfo(
    val headX: Float,
    val headY: Float,
    val shoulderY: Float,
    val shoulderLeftX: Float,
    val shoulderRightX: Float,
    val hipX: Float,
    val hipY: Float,
    val footLeftX: Float,
    val footRightX: Float,
    val footY: Float
) {
    fun scaled(sx: Float, sy: Float): SkeletonInfo = SkeletonInfo(
        headX = headX * sx,
        headY = headY * sy,
        shoulderY = shoulderY * sy,
        shoulderLeftX = shoulderLeftX * sx,
        shoulderRightX = shoulderRightX * sx,
        hipX = hipX * sx,
        hipY = hipY * sy,
        footLeftX = footLeftX * sx,
        footRightX = footRightX * sx,
        footY = footY * sy
    )
}

data class Detection(
    val box: RectF,
    val confidence: Float,
    val label: String = "enemy",
    val highConfidenceCue: Boolean = false,
    val skeleton: SkeletonInfo? = null
) {
    val centerX: Float get() = box.centerX()
    val centerY: Float get() = box.centerY()
}

enum class ActiveEngine(val label: String) {
    ONNX_NNAPI("FULL-NNAPI"),
    ONNX_XNNPACK("FULL-XNN"),
    HSV_FALLBACK("FALLBACK-RED"),
    CUSTOM_COLOR_HUE("CUSTOM-COLOR"),
    MULTI_CUE_FALLBACK("MOTION+RED")
}

/**
 * Dual-mode enemy detector with anti-wall filtering and humanoid body-frame/skeleton detection:
 * - FULL mode: ONNX Runtime (416x416 RGB NCHW [0..1]), NNAPI with XNNPACK fallback, conf 0.35, NMS IoU 0.45.
 *   Automatically filters COCO class 0 ("person") when a multi-class model is loaded.
 * - SMART-BODY fallback (default):
 *     1) Global camera-pan block-shift compensation: cancels static doors/walls/pillars while tracking
 *        moving enemies of ANY skin color.
 *     2) Humanoid Body-Frame & Skeleton Silhouette detector: segments foreground objects inside FOV and
 *        accepts only anatomical human proportions (head narrower than shoulders, centered head, torso-to-leg
 *        taper or leg split, non-rectangular fill ratio 0.30..0.78) while rejecting flat rectangular doors/walls.
 *     3) CODM red shoulder-LED / nameplate marker seed detection.
 * - FALLBACK-RED mode: Red HSV mask -> 3x3 morphological close -> contour extraction (area 900..40000).
 */
class Detector(context: Context) {

    private val appContext = context.applicationContext
    private val ortEnv: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    private var ortSession: OrtSession? = null
    private var inputName: String? = null
    private var modelAvailable = false
    private var onnxEngine: ActiveEngine = ActiveEngine.MULTI_CUE_FALLBACK
    private var loadError: String? = null

    // Pre-allocated buffers for ONNX inference (416x416)
    private val modelBitmap = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
    private val modelCanvas = Canvas(modelBitmap)
    private val srcRect = Rect()
    private val dstRect = Rect(0, 0, INPUT_SIZE, INPUT_SIZE)
    private val modelPixels = IntArray(INPUT_SIZE * INPUT_SIZE)
    private val inputFloatBuffer: FloatBuffer = FloatBuffer.allocate(3 * INPUT_SIZE * INPUT_SIZE)
    private val inputShape = longArrayOf(1L, 3L, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())

    // Reusable buffers for morphology + BFS connected components
    private var dilateBuf = ByteArray(0)
    private var closedBuf = ByteArray(0)
    private var visitedBuf = ByteArray(0)
    private var bfsQueue = IntArray(4096)

    // Reusable buffers for camera-compensated motion + humanoid body-frame detection (2x2 downsampled)
    private var multiPixels = IntArray(0)
    private var prevLuma = IntArray(0)
    private var currLuma = IntArray(0)
    private var fgMask = ByteArray(0)
    private var fgDilated = ByteArray(0)
    private var bodyMask = ByteArray(0)
    private var prevSampleW = 0
    private var prevSampleH = 0

    private var loadedCustomModelPath: String = ""

    // Reusable buffers for custom hue mask
    private var customColorMask = ByteArray(0)
    private var customColorPixels = IntArray(0)

    init {
        initializeOnnx("")
    }

    fun getActiveEngine(
        requestedMode: DetectorMode,
        colorMode: TargetColorMode = TargetColorMode.ALL_COLORS
    ): ActiveEngine {
        val fallbackEngine = when (colorMode) {
            TargetColorMode.ALL_COLORS -> ActiveEngine.MULTI_CUE_FALLBACK
            TargetColorMode.RED_ONLY -> ActiveEngine.HSV_FALLBACK
            TargetColorMode.CUSTOM_COLOR -> ActiveEngine.CUSTOM_COLOR_HUE
        }
        return when (requestedMode) {
            DetectorMode.FALLBACK -> fallbackEngine
            DetectorMode.FULL, DetectorMode.AUTO -> if (modelAvailable) onnxEngine else fallbackEngine
        }
    }

    fun getLastLoadError(): String? = loadError

    fun reloadModelIfNeeded(customModelPath: String) {
        val clean = customModelPath.trim()
        if (clean == loadedCustomModelPath) return
        initializeOnnx(clean)
    }

    private fun initializeOnnx(customModelPath: String) {
        loadedCustomModelPath = customModelPath
        try {
            ortSession?.close()
        } catch (_: Throwable) {
        }
        ortSession = null
        inputName = null
        modelAvailable = false

        try {
            val modelBytes = if (customModelPath.isNotEmpty()) {
                val f = java.io.File(customModelPath)
                if (f.exists() && f.isFile && f.length() >= 128L) {
                    f.readBytes()
                } else {
                    loadError = "فایل مدل اختصاصی بازی یافت نشد؛ مدل پیش‌فرض بررسی می‌شود."
                    appContext.assets.open(MODEL_ASSET_NAME).use { it.readBytes() }
                }
            } else {
                appContext.assets.open(MODEL_ASSET_NAME).use { it.readBytes() }
            }

            if (modelBytes.size < 128) {
                modelAvailable = false
                loadError = "مدل enemy.onnx خالی است؛ فقط تشخیص حرکت و نشانگر قرمز (MOTION+RED) فعال شد."
                Timber.i("enemy.onnx is empty/placeholder (%d bytes); running in MOTION+RED fallback", modelBytes.size)
                return
            }

            val session = createSessionWithNnapi(modelBytes) ?: createSessionWithXnnpack(modelBytes)
            if (session != null) {
                ortSession = session
                inputName = session.inputNames.firstOrNull()
                modelAvailable = inputName != null
                loadError = if (modelAvailable) null else "ورودی مدل ONNX یافت نشد؛ حالت پشتیبان فعال شد."
            } else {
                modelAvailable = false
                loadError = "راه‌اندازی موتور ONNX ناموفق بود؛ حالت پشتیبان فعال شد."
            }
        } catch (e: Throwable) {
            modelAvailable = false
            loadError = "عدم دسترسی به مدل ONNX (${e.message ?: "خطای ناشناخته"})؛ حالت پشتیبان فعال شد."
            Timber.w(e, "Failed to load ONNX model; falling back to SMART-BODY")
        }
    }

    private fun createSessionWithNnapi(modelBytes: ByteArray): OrtSession? {
        return try {
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                addNnapi(EnumSet.of(NNAPIFlags.USE_FP16))
            }
            val session = ortEnv.createSession(modelBytes, opts)
            onnxEngine = ActiveEngine.ONNX_NNAPI
            Timber.i("ONNX Runtime session initialized with NNAPI provider")
            session
        } catch (t: Throwable) {
            Timber.w(t, "NNAPI execution provider unavailable; falling back to XNNPACK")
            null
        }
    }

    private fun createSessionWithXnnpack(modelBytes: ByteArray): OrtSession? {
        return try {
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                addXnnpack(mapOf("intra_op_num_threads" to "2"))
            }
            val session = ortEnv.createSession(modelBytes, opts)
            onnxEngine = ActiveEngine.ONNX_XNNPACK
            Timber.i("ONNX Runtime session initialized with XNNPACK provider")
            session
        } catch (t: Throwable) {
            Timber.e(t, "XNNPACK execution provider initialization failed")
            null
        }
    }

    fun detect(
        captureBitmap: Bitmap,
        gateResult: ColorGate.GateResult?,
        scaleX: Float,
        scaleY: Float,
        requestedMode: DetectorMode,
        colorMode: TargetColorMode = TargetColorMode.ALL_COLORS,
        fovRadiusRealPx: Float = 220f,
        motionThreshold: Int = DEFAULT_MOTION_THRESHOLD,
        bodyFrameEnabled: Boolean = false,
        customHueDeg: Int = 55,
        customModelPath: String = ""
    ): List<Detection> {
        reloadModelIfNeeded(customModelPath)
        val engine = getActiveEngine(requestedMode, colorMode)

        val captureDetections = when (engine) {
            ActiveEngine.ONNX_NNAPI, ActiveEngine.ONNX_XNNPACK -> {
                if (colorMode == TargetColorMode.RED_ONLY && gateResult != null && !gateResult.passed) {
                    emptyList()
                } else if (ortSession != null) {
                    runOnnxInference(captureBitmap)
                } else {
                    emptyList()
                }
            }

            ActiveEngine.HSV_FALLBACK -> {
                if (gateResult == null || gateResult.redArea < RED_SEED_MIN_AREA) {
                    emptyList()
                } else {
                    val fovCapture = (fovRadiusRealPx / max(scaleX, 0.5f)) * 1.2f
                    runRedOnlyEnemyDetection(captureBitmap, gateResult, fovCapture)
                }
            }

            ActiveEngine.CUSTOM_COLOR_HUE -> {
                val fovCapture = (fovRadiusRealPx / max(scaleX, 0.5f)) * 1.2f
                runCustomHueBitmap(
                    bitmap = captureBitmap,
                    targetHueDeg = customHueDeg,
                    fovCaptureRadius = fovCapture
                )
            }

            ActiveEngine.MULTI_CUE_FALLBACK -> {
                val fovCapture = (fovRadiusRealPx / max(scaleX, 0.5f)) * 1.2f
                runMultiColorFallback(
                    bitmap = captureBitmap,
                    gateResult = gateResult,
                    fovCaptureRadius = fovCapture,
                    motionThreshold = motionThreshold,
                    bodyFrameEnabled = bodyFrameEnabled
                )
            }
        }

        if (captureDetections.isEmpty()) return emptyList()

        return captureDetections.map { det ->
            Detection(
                box = RectF(
                    det.box.left * scaleX,
                    det.box.top * scaleY,
                    det.box.right * scaleX,
                    det.box.bottom * scaleY
                ),
                confidence = det.confidence,
                label = det.label,
                highConfidenceCue = det.highConfidenceCue,
                skeleton = det.skeleton?.scaled(scaleX, scaleY)
            )
        }
    }

    fun runCustomHueBitmap(
        bitmap: Bitmap,
        targetHueDeg: Int,
        fovCaptureRadius: Float = 0f
    ): List<Detection> {
        val w = bitmap.width
        val h = bitmap.height
        val total = w * h
        if (w < 16 || h < 16) return emptyList()
        if (customColorPixels.size < total) customColorPixels = IntArray(total)
        bitmap.getPixels(customColorPixels, 0, w, 0, 0, w, h)
        return runCustomHueOnPixels(customColorPixels, w, h, targetHueDeg, fovCaptureRadius)
    }

    fun runCustomHueOnPixels(
        pixels: IntArray,
        w: Int,
        h: Int,
        targetHueDeg: Int,
        fovCaptureRadius: Float = 0f
    ): List<Detection> {
        val total = w * h
        if (total <= 0 || w < 16 || h < 16) return emptyList()
        if (customColorMask.size < total) customColorMask = ByteArray(total)

        val hueNorm = ((targetHueDeg % 360) + 360) % 360
        var matchedPixels = 0
        for (i in 0 until total) {
            val argb = pixels[i]
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF

            // Skip exact cyan overlay HUD strokes (#00E5FF)
            val isExactOverlayStroke = r < 14 && abs(g - 229) <= 18 && abs(b - 255) <= 18
            val match = !isExactOverlayStroke && matchesCustomHue(r, g, b, hueNorm)
            customColorMask[i] = if (match) 1 else 0
            if (match) matchedPixels++
        }

        if (matchedPixels < CUSTOM_COLOR_MIN_AREA) return emptyList()

        if (dilateBuf.size < total) dilateBuf = ByteArray(total)
        if (closedBuf.size < total) closedBuf = ByteArray(total)

        dilateBuf.fill(0, 0, total)
        for (y in 1 until h - 1) {
            val rowOffset = y * w
            for (x in 1 until w - 1) {
                val idx = rowOffset + x
                if (customColorMask[idx].toInt() != 0 ||
                    customColorMask[idx - 1].toInt() != 0 || customColorMask[idx + 1].toInt() != 0 ||
                    customColorMask[idx - w].toInt() != 0 || customColorMask[idx + w].toInt() != 0
                ) {
                    dilateBuf[idx] = 1
                }
            }
        }

        val blobs = runContourBfs(dilateBuf, w, h, CUSTOM_COLOR_MIN_AREA, FALLBACK_MAX_AREA)
        if (blobs.isEmpty()) return emptyList()

        val centerX = w * 0.5f
        val centerY = h * 0.5f
        val out = ArrayList<Detection>(blobs.size)
        for (b in blobs) {
            val bwRaw = b.box.width()
            val bhRaw = b.box.height()
            val area = bwRaw * bhRaw
            val box = if (area >= 480f) {
                b.box
            } else {
                val bw = max(bwRaw * 2.4f, 36f)
                val bh = max(bhRaw * 3.6f, 68f)
                val cx = b.box.centerX()
                val top = (b.box.top - bh * 0.08f).coerceAtLeast(0f)
                RectF(
                    (cx - bw * 0.5f).coerceAtLeast(0f),
                    top,
                    (cx + bw * 0.5f).coerceAtMost(w.toFloat()),
                    (top + bh).coerceAtMost(h.toFloat())
                )
            }

            if (fovCaptureRadius > 0f &&
                hypot(box.centerX() - centerX, box.centerY() - centerY) > fovCaptureRadius
            ) {
                continue
            }

            out.add(
                Detection(
                    box = box,
                    confidence = b.confidence,
                    label = "enemy_custom_color",
                    highConfidenceCue = true
                )
            )
        }
        return applyNms(out, NMS_IOU_THRESHOLD)
    }

    private fun matchesCustomHue(r: Int, g: Int, b: Int, targetHueDeg: Int): Boolean {
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        if (maxC < CUSTOM_COLOR_MIN_V) return false
        val delta = maxC - minC
        if (delta == 0) return false
        if (delta * 255 < CUSTOM_COLOR_MIN_S * maxC) return false

        val hueFloat = when (maxC) {
            r -> 60f * (((g - b).toFloat() / delta.toFloat()).let { if (it < 0f) it + 6f else it })
            g -> 60f * (((b - r).toFloat() / delta.toFloat()) + 2f)
            else -> 60f * (((r - g).toFloat() / delta.toFloat()) + 4f)
        }
        val hueDeg = ((hueFloat.toInt() % 360) + 360) % 360
        val rawDiff = abs(hueDeg - targetHueDeg)
        val circularDiff = min(rawDiff, 360 - rawDiff)
        return circularDiff <= CUSTOM_COLOR_HUE_TOLERANCE_DEG
    }

    fun runRedOnlyEnemyDetection(
        bitmap: Bitmap,
        gateResult: ColorGate.GateResult,
        fovCaptureRadius: Float = 0f
    ): List<Detection> {
        val w = bitmap.width
        val h = bitmap.height
        val total = w * h
        if (w < 32 || h < 32 || total <= 0) return emptyList()

        if (multiPixels.size < total) multiPixels = IntArray(total)
        bitmap.getPixels(multiPixels, 0, w, 0, 0, w, h)

        val sw = w / 2
        val sh = h / 2
        val sTotal = sw * sh
        if (sw < 16 || sh < 16) return emptyList()
        if (currLuma.size < sTotal) currLuma = IntArray(sTotal)

        for (sy in 0 until sh) {
            val rowSrc = (sy * 2) * w
            val rowDst = sy * sw
            for (sx in 0 until sw) {
                val p = multiPixels[rowSrc + sx * 2]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                currLuma[rowDst + sx] = (r * 77 + g * 150 + b * 29) ushr 8
            }
        }

        val centerX = w * 0.5f
        val centerY = h * 0.5f
        val markerHits = extractRedMarkerTargets(
            mask = gateResult.mask,
            w = w,
            h = h,
            lumaDs = currLuma,
            sw = sw,
            sh = sh,
            fovCaptureRadius = fovCaptureRadius,
            centerX = centerX,
            centerY = centerY
        )

        if (markerHits.isNotEmpty() || !gateResult.passed) {
            return applyNms(markerHits, NMS_IOU_THRESHOLD)
        }

        // Also support full-body red training targets when no small soldier LED markers matched
        val largeTargets = runFallbackContours(gateResult.mask, gateResult.width, gateResult.height)
            .filter { det ->
                val b = det.box
                val aspect = b.height() / b.width().coerceAtLeast(1f)
                val inWeaponCorner = b.centerX() > w * 0.56f && b.bottom > h * 0.52f
                val inHudEdge = b.top < h * 0.12f || b.bottom > h * 0.84f
                val insideFov = fovCaptureRadius <= 0f ||
                    hypot(b.centerX() - centerX, b.centerY() - centerY) <= fovCaptureRadius
                !inWeaponCorner && !inHudEdge && insideFov &&
                    aspect in 1.25f..3.6f && b.width() <= w * 0.18f && b.height() <= h * 0.60f
            }
        return applyNms(largeTargets, NMS_IOU_THRESHOLD)
    }

    fun runMultiColorFallback(
        bitmap: Bitmap,
        gateResult: ColorGate.GateResult? = null,
        fovCaptureRadius: Float = 0f,
        motionThreshold: Int = DEFAULT_MOTION_THRESHOLD,
        bodyFrameEnabled: Boolean = false
    ): List<Detection> {
        val w = bitmap.width
        val h = bitmap.height
        val total = w * h
        if (w < 32 || h < 32) return emptyList()

        if (multiPixels.size < total) {
            multiPixels = IntArray(total)
        }
        bitmap.getPixels(multiPixels, 0, w, 0, 0, w, h)

        return runMultiColorOnPixels(
            pixels = multiPixels,
            w = w,
            h = h,
            gateResult = gateResult,
            fovCaptureRadius = fovCaptureRadius,
            motionThreshold = motionThreshold,
            bodyFrameEnabled = bodyFrameEnabled
        )
    }

    fun runMultiColorOnPixels(
        pixels: IntArray,
        w: Int,
        h: Int,
        gateResult: ColorGate.GateResult? = null,
        fovCaptureRadius: Float = 0f,
        motionThreshold: Int = DEFAULT_MOTION_THRESHOLD,
        bodyFrameEnabled: Boolean = false
    ): List<Detection> {
        val results = ArrayList<Detection>()
        val centerX = w * 0.5f
        val centerY = h * 0.5f

        val sw = w / 2
        val sh = h / 2
        val sTotal = sw * sh
        if (sw < 24 || sh < 24) return emptyList()

        if (currLuma.size < sTotal) currLuma = IntArray(sTotal)
        if (prevLuma.size < sTotal) prevLuma = IntArray(sTotal)
        if (fgMask.size < sTotal) fgMask = ByteArray(sTotal)
        if (fgDilated.size < sTotal) fgDilated = ByteArray(sTotal)
        if (bodyMask.size < sTotal) bodyMask = ByteArray(sTotal)

        val hasPrev = (prevSampleW == sw && prevSampleH == sh)

        for (sy in 0 until sh) {
            val rowSrc = (sy * 2) * w
            val rowDst = sy * sw
            for (sx in 0 until sw) {
                val p = pixels[rowSrc + sx * 2]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF

                val isCyanHud = r < 40 && g > 170 && b > 190
                currLuma[rowDst + sx] = if (isCyanHud && hasPrev) {
                    prevLuma[rowDst + sx]
                } else {
                    (r * 77 + g * 150 + b * 29) ushr 8
                }
            }
        }

        // 1. Red marker seeds (CODM shoulder lights / nameplate bars on any skin color)
        if (gateResult != null && gateResult.redArea >= RED_SEED_MIN_AREA) {
            val markerDetections = extractRedMarkerTargets(
                mask = gateResult.mask,
                w = w,
                h = h,
                lumaDs = currLuma,
                sw = sw,
                sh = sh,
                fovCaptureRadius = fovCaptureRadius,
                centerX = centerX,
                centerY = centerY
            )
            results.addAll(markerDetections)
        }

        // 2. Humanoid Body-Frame & Skeleton Silhouette detection (works even when enemy stands still!)
        if (bodyFrameEnabled) {
            val bodyDetections = detectHumanoidBodyFrames(
                lumaDs = currLuma,
                sw = sw,
                sh = sh,
                fovCaptureRadius = fovCaptureRadius,
                centerX = centerX,
                centerY = centerY
            )
            results.addAll(bodyDetections)
        }

        // 3. Global Camera Pan Compensation + Motion Residual
        if (hasPrev) {
            val shift = estimateGlobalShift(prevLuma, currLuma, sw, sh)
            val globalDx = shift.first
            val globalDy = shift.second
            val avgBgError = shift.third

            if (abs(globalDx) <= 2 && abs(globalDy) <= 1 && avgBgError <= MAX_GLOBAL_ALIGNMENT_ERR) {
                fgMask.fill(0, 0, sTotal)

                val marginX = max(12, abs(globalDx) + 3)
                val marginY = max(10, abs(globalDy) + 3)
                val roiLeft = max((sw * 0.12f).toInt(), marginX)
                val roiRight = min((sw * 0.88f).toInt(), sw - marginX - 1)
                val roiTop = max((sh * 0.12f).toInt(), marginY)
                val roiBottom = min((sh * 0.84f).toInt(), sh - marginY - 1)

                val effectiveThresh = motionThreshold + (abs(globalDx) + abs(globalDy)) * 2
                var fgCount = 0

                for (sy in roiTop until roiBottom) {
                    val dstRow = sy * sw
                    val srcY = sy - globalDy
                    for (sx in roiLeft until roiRight) {
                        val c = currLuma[dstRow + sx]
                        val srcX = sx - globalDx
                        val pAligned = prevLuma[srcY * sw + srcX]
                        val residual = abs(c - pAligned)

                        if (residual >= effectiveThresh) {
                            val minNeighborDiff = min5x5NeighborDiff(c, prevLuma, srcX, srcY, sw)
                            if (minNeighborDiff >= effectiveThresh) {
                                fgMask[dstRow + sx] = 1
                                fgCount++
                            }
                        }
                    }
                }

                val roiArea = ((roiRight - roiLeft) * (roiBottom - roiTop)).coerceAtLeast(1)
                // If >12% of the playfield triggered motion, it is 3D camera parallax/shake, not a soldier
                if (fgCount <= roiArea * 0.12f) {
                    dilate3x3(fgMask, fgDilated, sw, sh, roiLeft, roiRight, roiTop, roiBottom)

                    val motionBlobs = runContourBfs(
                        mask = fgDilated,
                        width = sw,
                        height = sh,
                        minArea = MULTI_MIN_AREA_DS,
                        maxArea = MULTI_MAX_AREA_DS
                    )

                    val motionOut = ArrayList<Detection>(motionBlobs.size)
                    for (blob in motionBlobs) {
                        val fullBox = RectF(
                            blob.box.left * 2f,
                            blob.box.top * 2f,
                            blob.box.right * 2f,
                            blob.box.bottom * 2f
                        )
                        // Reject player's own first-person weapon/arm/gloves in lower-right foreground
                        if ((fullBox.centerX() > w * 0.56f && fullBox.bottom > h * 0.52f) ||
                            (fullBox.right >= w * 0.64f && fullBox.bottom >= h * 0.78f)
                        ) {
                            continue
                        }
                        if (fovCaptureRadius > 0f &&
                            hypot(fullBox.centerX() - centerX, fullBox.centerY() - centerY) > fovCaptureRadius
                        ) {
                            continue
                        }

                        val bw = fullBox.width()
                        val bh = fullBox.height()
                        val aspect = bh / bw.coerceAtLeast(1f)
                        if (bw < 18f || bh < 36f || bw > w * 0.22f || bh > h * 0.66f || aspect !in 1.25f..3.6f) {
                            continue
                        }
                        if (isArchitecturalWallOrDoor(currLuma, sw, sh, blob.box)) continue
                        if (!hasContrastEnvelope(currLuma, sw, sh, blob.box)) continue

                        motionOut.add(
                            Detection(
                                box = fullBox,
                                confidence = blob.confidence,
                                label = "enemy_motion",
                                highConfidenceCue = false
                            )
                        )
                    }

                    if (motionOut.size <= 2) {
                        results.addAll(motionOut)
                    } else {
                        results.addAll(motionOut.sortedByDescending { it.confidence }.take(2))
                    }
                }
            }
        }

        System.arraycopy(currLuma, 0, prevLuma, 0, sTotal)
        prevSampleW = sw
        prevSampleH = sh

        return applyNms(results, NMS_IOU_THRESHOLD)
    }

    /**
     * Detects stationary or moving human-shaped character silhouettes (front & back views) inside FOV:
     * - Multi-scale horizontal surround contrast (R=10, 22, 40 ds-px) + camo micro-texture bridging
     *   so camouflaged uniforms against mixed sky/building/sand backgrounds stay intact.
     * - 3x3 morphological closing (dilate -> erode) to seal internal camo spots while preserving leg gaps.
     * - Anatomical skeleton verification (narrower head, shoulders/torso, leg split or taper).
     * - Excludes the player's own first-person weapon/hands anchored at the bottom-right corner.
     */
    private fun detectHumanoidBodyFrames(
        lumaDs: IntArray,
        sw: Int,
        sh: Int,
        fovCaptureRadius: Float,
        centerX: Float,
        centerY: Float
    ): List<Detection> {
        val sTotal = sw * sh
        bodyMask.fill(0, 0, sTotal)
        if (dilateBuf.size < sTotal) dilateBuf = ByteArray(sTotal)
        if (closedBuf.size < sTotal) closedBuf = ByteArray(sTotal)

        val playLeft = (sw * 0.10f).toInt().coerceAtLeast(10)
        val playRight = (sw * 0.90f).toInt().coerceAtMost(sw - 11)
        val playTop = (sh * 0.10f).toInt().coerceAtLeast(4)
        val playBottom = (sh * 0.88f).toInt().coerceAtMost(sh - 5)

        val roiLeft: Int
        val roiRight: Int
        val roiTop: Int
        val roiBottom: Int

        if (fovCaptureRadius > 0f) {
            val rDs = (fovCaptureRadius * 0.5f).toInt()
            val cxDs = (centerX * 0.5f).toInt()
            val cyDs = (centerY * 0.5f).toInt()
            roiLeft = max(playLeft, cxDs - rDs)
            roiRight = min(playRight, cxDs + rDs)
            roiTop = max(playTop, cyDs - rDs)
            roiBottom = min(playBottom, cyDs + rDs)
        } else {
            roiLeft = playLeft
            roiRight = playRight
            roiTop = playTop
            roiBottom = playBottom
        }

        if (roiRight <= roiLeft + 8 || roiBottom <= roiTop + 12) return emptyList()

        // Multi-scale bilateral horizontal surround + camo edge-texture bridge
        for (sy in roiTop until roiBottom) {
            val row = sy * sw
            for (sx in roiLeft until roiRight) {
                val idx = row + sx
                val c = lumaDs[idx]

                var isFg = false
                var bridgeEligible = false

                // Scale 1 (R=10 ds-px = 20px): distant/small targets & head
                if (sx >= 10 && sx + 10 < sw) {
                    val dL = abs(c - lumaDs[idx - 10])
                    val dR = abs(c - lumaDs[idx + 10])
                    val m = max(dL, dR)
                    val mn = min(dL, dR)
                    if ((dL >= BODY_CONTRAST_THRESHOLD && dR >= BODY_CONTRAST_THRESHOLD) ||
                        (m >= 34 && mn >= 12)
                    ) {
                        isFg = true
                    } else if (m >= 16 && mn >= 10) {
                        bridgeEligible = true
                    }
                }

                // Scale 2 (R=22 ds-px = 44px): medium-range enemy torso
                if (!isFg && sx >= 22 && sx + 22 < sw) {
                    val dL = abs(c - lumaDs[idx - 22])
                    val dR = abs(c - lumaDs[idx + 22])
                    val m = max(dL, dR)
                    val mn = min(dL, dR)
                    if ((dL >= BODY_CONTRAST_THRESHOLD && dR >= BODY_CONTRAST_THRESHOLD) ||
                        (m >= 34 && mn >= 12)
                    ) {
                        isFg = true
                    } else if (m >= 16 && mn >= 10) {
                        bridgeEligible = true
                    }
                }

                // Scale 3 (R=40 ds-px = 80px): close-range enemy torso (front/back in CODM)
                if (!isFg && sx >= 40 && sx + 40 < sw) {
                    val dL = abs(c - lumaDs[idx - 40])
                    val dR = abs(c - lumaDs[idx + 40])
                    val m = max(dL, dR)
                    val mn = min(dL, dR)
                    if ((dL >= BODY_CONTRAST_THRESHOLD && dR >= BODY_CONTRAST_THRESHOLD) ||
                        (m >= 36 && mn >= 14)
                    ) {
                        isFg = true
                    } else if (m >= 18 && mn >= 10) {
                        bridgeEligible = true
                    }
                }

                // Camo/gear texture bridge: preserves torso connectivity across mid-tone camo patches
                // while never filling background gaps (requires bilateral surround diff >= 10)
                if (!isFg && bridgeEligible) {
                    val grad = abs(c - lumaDs[idx - 1]) +
                        abs(c - lumaDs[idx + 1]) +
                        abs(c - lumaDs[idx - sw]) +
                        abs(c - lumaDs[idx + sw])
                    if (grad >= 28) {
                        isFg = true
                    }
                }

                if (isFg) {
                    bodyMask[idx] = 1
                }
            }
        }

        // 3x3 morphological closing (dilate -> erode) seals internal camo holes while keeping leg split open
        dilate3x3(bodyMask, dilateBuf, sw, sh, roiLeft, roiRight, roiTop, roiBottom)
        erode3x3(dilateBuf, closedBuf, sw, sh, roiLeft, roiRight, roiTop, roiBottom)

        val candidates = runContourBfs(
            mask = closedBuf,
            width = sw,
            height = sh,
            minArea = BODY_MIN_AREA_DS,
            maxArea = BODY_MAX_AREA_DS
        )
        if (candidates.isEmpty()) return emptyList()

        val minHumanW = max(10, (sw * 0.03f).toInt())
        val maxHumanW = (sw * 0.22f).toInt().coerceAtLeast(minHumanW + 8)
        val minHumanH = max(22, (sh * 0.14f).toInt())
        val maxHumanH = (sh * 0.68f).toInt().coerceAtLeast(minHumanH + 12)

        val out = ArrayList<Detection>()
        for (cand in candidates) {
            val left = cand.box.left.toInt().coerceIn(0, sw - 1)
            val right = cand.box.right.toInt().coerceIn(left + 1, sw)
            val top = cand.box.top.toInt().coerceIn(0, sh - 1)
            val bottom = cand.box.bottom.toInt().coerceIn(top + 1, sh)

            // Reject player's own first-person weapon & hands in lower-right foreground
            if (right >= (sw * 0.64f).toInt() && bottom >= (sh * 0.82f).toInt()) continue

            val bw = right - left
            val bh = bottom - top
            val aspect = bh.toFloat() / bw.toFloat().coerceAtLeast(1f)
            if (bw !in minHumanW..maxHumanW || bh !in minHumanH..maxHumanH || aspect !in 0.95f..4.2f) continue

            val skeleton = verifyHumanoidSkeleton(closedBuf, sw, left, top, right, bottom) ?: continue

            val fullBox = RectF(
                left * 2f,
                top * 2f,
                right * 2f,
                bottom * 2f
            )
            if (fovCaptureRadius > 0f &&
                hypot(fullBox.centerX() - centerX, fullBox.centerY() - centerY) > fovCaptureRadius
            ) {
                continue
            }

            out.add(
                Detection(
                    box = fullBox,
                    confidence = 0.82f,
                    label = "enemy_body",
                    highConfidenceCue = false,
                    skeleton = skeleton.scaled(2f, 2f)
                )
            )
        }
        return if (out.size <= 2) out else out.sortedByDescending { it.box.width() * it.box.height() }.take(2)
    }

    /**
     * Verifies anatomical skeleton profile on a binary foreground silhouette:
     * Rejects rectangular doors, windows, and pillars via head/shoulder/leg geometry + fill density.
     */
    private fun verifyHumanoidSkeleton(
        mask: ByteArray,
        sw: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ): SkeletonInfo? {
        val bw = right - left
        val bh = bottom - top
        if (bw < 8 || bh < 16) return null

        val rowWidths = IntArray(bh)
        val rowCounts = IntArray(bh)
        val rowCenters = FloatArray(bh)
        var totalFg = 0

        for (ry in 0 until bh) {
            val rowOffset = (top + ry) * sw
            var minX = right
            var maxX = left - 1
            var count = 0
            for (x in left until right) {
                if (mask[rowOffset + x].toInt() != 0) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    count++
                }
            }
            if (count > 0 && maxX >= minX) {
                rowWidths[ry] = maxX - minX + 1
                rowCounts[ry] = count
                rowCenters[ry] = (minX + maxX) * 0.5f
                totalFg += count
            }
        }

        // Fill density check: doors/pillars fill >0.82 of bounding box; humans (including aimed weapon) fill ~0.20..0.78
        val fillRatio = totalFg.toFloat() / (bw * bh).toFloat()
        if (fillRatio < 0.20f || fillRatio > 0.78f) return null

        val headEnd = (bh * 0.22f).toInt().coerceAtLeast(2)
        val shoulderStart = headEnd
        val shoulderEnd = (bh * 0.45f).toInt().coerceAtLeast(shoulderStart + 2)
        val legStart = (bh * 0.62f).toInt().coerceAtMost(bh - 2)

        var headW = 0f
        var headCx = 0f
        var headN = 0
        for (r in 0 until headEnd) {
            if (rowWidths[r] > 0) {
                headW += rowWidths[r]
                headCx += rowCenters[r]
                headN++
            }
        }
        if (headN == 0) return null
        headW /= headN
        headCx /= headN

        var maxShoulderW = 0
        var shoulderRow = shoulderStart
        var shoulderCxSum = 0f
        var shoulderN = 0
        for (r in shoulderStart until shoulderEnd) {
            val w = rowWidths[r]
            if (w > maxShoulderW) {
                maxShoulderW = w
                shoulderRow = r
            }
            if (w > 0) {
                shoulderCxSum += rowCenters[r]
                shoulderN++
            }
        }
        if (shoulderN == 0 || maxShoulderW < 6) return null
        val shoulderCx = shoulderCxSum / shoulderN

        // 1. Head must be distinctly narrower than shoulders (rejects rectangular doors/pillars!)
        val headShoulderRatio = headW / maxShoulderW.toFloat()
        if (headShoulderRatio < 0.14f || headShoulderRatio > 0.75f) return null

        // 2. Head must be aligned above shoulders/torso (tolerates side-extended weapon barrel)
        if (abs(headCx - shoulderCx) > maxShoulderW * 0.46f) return null

        // 3. Lower body must taper OR show a two-leg gap
        var legW = 0f
        var legN = 0
        var splitRows = 0
        for (r in legStart until bh) {
            val w = rowWidths[r]
            if (w > 0) {
                legW += w
                legN++
                if (rowCounts[r] <= w * 0.80f) {
                    splitRows++
                }
            }
        }
        if (legN == 0) return null
        legW /= legN
        val hasLegSplit = splitRows >= 2
        val hasTaper = legW <= maxShoulderW * 0.90f
        if (!hasLegSplit && !hasTaper) return null

        val shoulderHalf = maxShoulderW * 0.5f
        val hipY = top + bh * 0.56f
        val footSpan = legW.coerceAtLeast(4f) * 0.36f
        return SkeletonInfo(
            headX = headCx,
            headY = top + bh * 0.11f,
            shoulderY = (top + shoulderRow).toFloat(),
            shoulderLeftX = shoulderCx - shoulderHalf,
            shoulderRightX = shoulderCx + shoulderHalf,
            hipX = shoulderCx,
            hipY = hipY,
            footLeftX = shoulderCx - footSpan,
            footRightX = shoulderCx + footSpan,
            footY = top + bh * 0.94f
        )
    }

    private fun defaultSkeletonForBox(box: RectF): SkeletonInfo {
        val cx = box.centerX()
        val w = box.width()
        val h = box.height()
        return SkeletonInfo(
            headX = cx,
            headY = box.top + h * 0.12f,
            shoulderY = box.top + h * 0.28f,
            shoulderLeftX = cx - w * 0.38f,
            shoulderRightX = cx + w * 0.38f,
            hipX = cx,
            hipY = box.top + h * 0.56f,
            footLeftX = cx - w * 0.24f,
            footRightX = cx + w * 0.24f,
            footY = box.bottom - h * 0.06f
        )
    }

    private fun estimateGlobalShift(
        prev: IntArray,
        curr: IntArray,
        sw: Int,
        sh: Int
    ): Triple<Int, Int, Int> {
        val left = (sw * 0.18f).toInt().coerceAtLeast(12)
        val right = (sw * 0.82f).toInt().coerceAtMost(sw - 13)
        val top = (sh * 0.18f).toInt().coerceAtLeast(8)
        val bottom = (sh * 0.80f).toInt().coerceAtMost(sh - 9)
        if (right <= left || bottom <= top) return Triple(0, 0, 999)

        val stepX = max(8, (right - left) / 10)
        val stepY = max(6, (bottom - top) / 8)

        var bestDx = 0
        var bestDy = 0
        var bestErr: Int

        val zeroErr = sampleTrimmedZeroShiftError(prev, curr, sw, left, right, top, bottom, stepX, stepY)
        if (zeroErr <= 6) {
            return Triple(0, 0, zeroErr)
        }
        bestErr = sampleShiftError(prev, curr, sw, left, right, top, bottom, stepX, stepY, 0, 0)

        for (dy in -4..4 step 2) {
            for (dx in -10..10 step 2) {
                if (dx == 0 && dy == 0) continue
                val err = sampleShiftError(prev, curr, sw, left, right, top, bottom, stepX, stepY, dx, dy)
                if (err < bestErr) {
                    bestErr = err
                    bestDx = dx
                    bestDy = dy
                }
            }
        }

        val cDx = bestDx
        val cDy = bestDy
        for (dy in (cDy - 1)..(cDy + 1)) {
            for (dx in (cDx - 1)..(cDx + 1)) {
                if (dx == cDx && dy == cDy) continue
                val err = sampleShiftError(prev, curr, sw, left, right, top, bottom, stepX, stepY, dx, dy)
                if (err < bestErr) {
                    bestErr = err
                    bestDx = dx
                    bestDy = dy
                }
            }
        }

        return Triple(bestDx, bestDy, bestErr)
    }

    private fun sampleShiftError(
        prev: IntArray,
        curr: IntArray,
        sw: Int,
        left: Int,
        right: Int,
        top: Int,
        bottom: Int,
        stepX: Int,
        stepY: Int,
        dx: Int,
        dy: Int
    ): Int {
        var sum = 0
        var count = 0
        var y = top
        while (y < bottom) {
            val cRow = y * sw
            val pRow = (y - dy) * sw
            var x = left
            while (x < right) {
                sum += abs(curr[cRow + x] - prev[pRow + (x - dx)])
                count++
                x += stepX
            }
            y += stepY
        }
        return if (count > 0) sum / count else 999
    }

    private fun sampleTrimmedZeroShiftError(
        prev: IntArray,
        curr: IntArray,
        sw: Int,
        left: Int,
        right: Int,
        top: Int,
        bottom: Int,
        stepX: Int,
        stepY: Int
    ): Int {
        val diffs = IntArray(160)
        var count = 0
        var y = top
        while (y < bottom) {
            val cRow = y * sw
            var x = left
            while (x < right) {
                if (count < diffs.size) {
                    diffs[count] = abs(curr[cRow + x] - prev[cRow + x])
                    count++
                }
                x += stepX
            }
            y += stepY
        }
        if (count == 0) return 999
        diffs.sort(0, count)
        val keep = ((count * 4) / 5).coerceAtLeast(1)
        var sum = 0
        for (i in 0 until keep) {
            sum += diffs[i]
        }
        return sum / keep
    }

    private fun min5x5NeighborDiff(c: Int, prev: IntArray, centerX: Int, centerY: Int, sw: Int): Int {
        var m = Int.MAX_VALUE
        for (dy in -2..2) {
            val row = (centerY + dy) * sw
            for (dx in -2..2) {
                val d = abs(c - prev[row + centerX + dx])
                if (d < m) m = d
                if (m == 0) return 0
            }
        }
        return m
    }

    private fun hasContrastEnvelope(lumaDs: IntArray, sw: Int, sh: Int, boxDs: RectF): Boolean {
        val left = boxDs.left.toInt().coerceIn(2, sw - 3)
        val right = boxDs.right.toInt().coerceIn(left + 1, sw - 2)
        val top = boxDs.top.toInt().coerceIn(2, sh - 3)
        val bottom = boxDs.bottom.toInt().coerceIn(top + 1, sh - 2)
        val bw = right - left
        val bh = bottom - top
        val flankW = max(3, (bw * 0.45f).toInt())

        val lStart = (left - flankW - 2).coerceAtLeast(1)
        val lEnd = (left - 2).coerceAtLeast(lStart + 1)
        val rStart = (right + 2).coerceAtMost(sw - 2)
        val rEnd = (right + flankW + 2).coerceAtMost(sw - 1)

        var bodySum = 0L
        var bodyN = 0
        var leftSum = 0L
        var leftN = 0
        var rightSum = 0L
        var rightN = 0
        val yFrom = top + (bh * 0.15f).toInt()
        val yTo = (bottom - (bh * 0.15f).toInt()).coerceAtLeast(yFrom + 1)

        for (y in yFrom until yTo step 2) {
            val row = y * sw
            for (x in left until right step 2) {
                bodySum += lumaDs[row + x]
                bodyN++
            }
            for (x in lStart until lEnd step 2) {
                leftSum += lumaDs[row + x]
                leftN++
            }
            for (x in rStart until rEnd step 2) {
                rightSum += lumaDs[row + x]
                rightN++
            }
        }
        if (bodyN < 4 || leftN < 3 || rightN < 3) return false
        val bodyMean = bodySum.toFloat() / bodyN
        val leftMean = leftSum.toFloat() / leftN
        val rightMean = rightSum.toFloat() / rightN
        val darkerThanBoth = (leftMean - bodyMean >= 10f) && (rightMean - bodyMean >= 10f)
        val brighterThanBoth = (bodyMean - leftMean >= 10f) && (bodyMean - rightMean >= 10f)
        if (darkerThanBoth || brighterThanBoth) return true

        // Partial-overlap motion sliver: when an enemy strafes by less than their full body width,
        // one flank sits inside the enemy's own overlapping torso while the leading flank sees background.
        // Step up to one soldier-width past the overlapping flank and verify same-sign background contrast.
        if (bw <= 24) {
            val stepSpan = max(bw + 4, 18)
            val rightDarkBg = rightMean - bodyMean >= 14f && abs(leftMean - bodyMean) <= 22f
            val rightBrightBg = bodyMean - rightMean >= 14f && abs(leftMean - bodyMean) <= 22f
            if (rightDarkBg || rightBrightBg) {
                val flStart = (left - stepSpan - flankW).coerceAtLeast(1)
                val flEnd = (left - stepSpan).coerceAtLeast(flStart + 1)
                var flSum = 0L
                var flN = 0
                for (y in yFrom until yTo step 2) {
                    val row = y * sw
                    for (x in flStart until flEnd step 2) {
                        flSum += lumaDs[row + x]
                        flN++
                    }
                }
                if (flN >= 3) {
                    val flMean = flSum.toFloat() / flN
                    if (rightDarkBg && (flMean - bodyMean >= 12f)) return true
                    if (rightBrightBg && (bodyMean - flMean >= 12f)) return true
                }
            }

            val leftDarkBg = leftMean - bodyMean >= 14f && abs(rightMean - bodyMean) <= 22f
            val leftBrightBg = bodyMean - leftMean >= 14f && abs(rightMean - bodyMean) <= 22f
            if (leftDarkBg || leftBrightBg) {
                val frStart = (right + stepSpan).coerceAtMost(sw - 2)
                val frEnd = (right + stepSpan + flankW).coerceAtMost(sw - 1)
                var frSum = 0L
                var frN = 0
                for (y in yFrom until yTo step 2) {
                    val row = y * sw
                    for (x in frStart until frEnd step 2) {
                        frSum += lumaDs[row + x]
                        frN++
                    }
                }
                if (frN >= 3) {
                    val frMean = frSum.toFloat() / frN
                    if (leftDarkBg && (frMean - bodyMean >= 12f)) return true
                    if (leftBrightBg && (bodyMean - frMean >= 12f)) return true
                }
            }
        }
        return false
    }

    private fun dilate3x3(
        src: ByteArray,
        dst: ByteArray,
        w: Int,
        h: Int,
        roiLeft: Int,
        roiRight: Int,
        roiTop: Int,
        roiBottom: Int
    ) {
        dst.fill(0, 0, w * h)
        val xStart = roiLeft.coerceAtLeast(1)
        val xEnd = roiRight.coerceAtMost(w - 2)
        val yStart = roiTop.coerceAtLeast(1)
        val yEnd = roiBottom.coerceAtMost(h - 2)
        for (y in yStart..yEnd) {
            val row = y * w
            for (x in xStart..xEnd) {
                val idx = row + x
                if (src[idx].toInt() != 0 ||
                    src[idx - 1].toInt() != 0 || src[idx + 1].toInt() != 0 ||
                    src[idx - w].toInt() != 0 || src[idx + w].toInt() != 0
                ) {
                    dst[idx] = 1
                }
            }
        }
    }

    private fun erode3x3(
        src: ByteArray,
        dst: ByteArray,
        w: Int,
        h: Int,
        roiLeft: Int,
        roiRight: Int,
        roiTop: Int,
        roiBottom: Int
    ) {
        dst.fill(0, 0, w * h)
        val xStart = roiLeft.coerceAtLeast(1)
        val xEnd = roiRight.coerceAtMost(w - 2)
        val yStart = roiTop.coerceAtLeast(1)
        val yEnd = roiBottom.coerceAtMost(h - 2)
        for (y in yStart..yEnd) {
            val row = y * w
            for (x in xStart..xEnd) {
                val idx = row + x
                if (src[idx].toInt() != 0 &&
                    src[idx - 1].toInt() != 0 && src[idx + 1].toInt() != 0 &&
                    src[idx - w].toInt() != 0 && src[idx + w].toInt() != 0
                ) {
                    dst[idx] = 1
                }
            }
        }
    }

    private fun isArchitecturalWallOrDoor(lumaDs: IntArray, sw: Int, sh: Int, boxDs: RectF): Boolean {
        val left = boxDs.left.toInt().coerceIn(1, sw - 2)
        val right = boxDs.right.toInt().coerceIn(left + 1, sw - 1)
        val top = boxDs.top.toInt().coerceIn(1, sh - 2)
        val bottom = boxDs.bottom.toInt().coerceIn(top + 1, sh - 1)

        val bw = right - left
        val bh = bottom - top
        if (bw < 4 || bh < 6) return true

        var sum = 0L
        var sumSq = 0L
        var n = 0
        for (y in top until bottom step 2) {
            val row = y * sw
            for (x in left until right step 2) {
                val v = lumaDs[row + x].toLong()
                sum += v
                sumSq += v * v
                n++
            }
        }
        if (n < 4) return true
        val mean = sum.toDouble() / n
        val variance = (sumSq.toDouble() / n) - (mean * mean)
        return variance < 28.0
    }

    private fun extractRedMarkerTargets(
        mask: ByteArray,
        w: Int,
        h: Int,
        lumaDs: IntArray,
        sw: Int,
        sh: Int,
        fovCaptureRadius: Float,
        centerX: Float,
        centerY: Float
    ): List<Detection> {
        val rawBlobs = runContourBfs(
            mask = mask,
            width = w,
            height = h,
            minArea = RED_SEED_MIN_AREA,
            maxArea = FALLBACK_MAX_AREA
        )
        if (rawBlobs.isEmpty()) return emptyList()

        // Cluster nearby red shoulder-LED + visor markers belonging to the same soldier
        val clustered = ArrayList<RectF>()
        val used = BooleanArray(rawBlobs.size)
        val mergeDistX = w * 0.08f
        val mergeDistY = h * 0.10f
        for (i in rawBlobs.indices) {
            if (used[i]) continue
            used[i] = true
            val merged = RectF(rawBlobs[i].box)
            for (j in i + 1 until rawBlobs.size) {
                if (used[j]) continue
                val other = rawBlobs[j].box
                if (abs(other.centerX() - merged.centerX()) <= mergeDistX &&
                    abs(other.centerY() - merged.centerY()) <= mergeDistY
                ) {
                    merged.union(other)
                    used[j] = true
                }
            }
            clustered.add(merged)
        }

        val out = ArrayList<Detection>(clustered.size)
        for (boxRaw in clustered) {
            // Reject red HUD bars/icons near screen borders and player's own right-hand weapon/arm
            if (boxRaw.top < h * 0.12f || boxRaw.bottom > h * 0.84f) continue
            if (boxRaw.left < w * 0.06f || boxRaw.right > w * 0.92f) continue
            if ((boxRaw.centerX() > w * 0.56f && boxRaw.bottom > h * 0.48f) ||
                (boxRaw.right > w * 0.64f && boxRaw.bottom > h * 0.78f)
            ) {
                continue
            }

            val bwRaw = boxRaw.width()
            val bhRaw = boxRaw.height()
            val area = bwRaw * bhRaw

            // Reject wide painted wall stripes, red ground target discs, and large non-human banners
            if (bwRaw > w * 0.10f || bhRaw > h * 0.14f) continue
            if (bwRaw > bhRaw * 2.1f && bwRaw > w * 0.032f) continue

            val candidateBox = if (area >= FALLBACK_MIN_AREA && bhRaw >= h * 0.16f) {
                boxRaw
            } else {
                val bw = max(bwRaw * 1.45f, h * 0.07f).coerceAtMost(w * 0.16f)
                val bh = max(bhRaw * 3.4f, h * 0.19f).coerceAtMost(h * 0.52f)
                val cx = boxRaw.centerX()
                val top = (boxRaw.top - bh * 0.10f).coerceAtLeast(0f)
                val left = (cx - bw * 0.5f).coerceAtLeast(0f)
                val right = (cx + bw * 0.5f).coerceAtMost(w.toFloat())
                val bottom = (top + bh).coerceAtMost(h.toFloat())
                RectF(left, top, right, bottom)
            }

            if (fovCaptureRadius > 0f &&
                hypot(candidateBox.centerX() - centerX, candidateBox.centerY() - centerY) > fovCaptureRadius
            ) {
                continue
            }

            // CRITICAL: Verify there is an actual isolated vertical soldier body underneath the red LED/visor,
            // rejecting red stripes on "01" concrete barriers, wall step-edges, and ground target props.
            val verifiedBox = findVerifiedSoldierBoxBelowRedSeed(mask, w, h, lumaDs, sw, sh, boxRaw, candidateBox)
                ?: continue

            out.add(
                Detection(
                    box = verifiedBox,
                    confidence = if (area >= FALLBACK_MIN_AREA) 0.90f else 0.87f,
                    label = if (area >= FALLBACK_MIN_AREA) "enemy_red" else "enemy_marker",
                    highConfidenceCue = true
                )
            )
        }
        return out
    }

    /**
     * Checks whether a compact red marker (shoulder LED or visor) sits on a real isolated vertical soldier body
     * rather than a painted wall stripe, wall step-edge/corner, tank decal, or ground target disc.
     * Returns the torso-centered bounding box if verified, or null otherwise.
     */
    private fun findVerifiedSoldierBoxBelowRedSeed(
        redMask: ByteArray,
        w: Int,
        h: Int,
        lumaDs: IntArray,
        sw: Int,
        sh: Int,
        seedFull: RectF,
        candidateFull: RectF
    ): RectF? {
        val torsoTopDs = ((seedFull.bottom + 2f) * 0.5f).toInt().coerceIn(1, sh - 6)
        val torsoBottomDs = (candidateFull.bottom * 0.5f).toInt().coerceIn(torsoTopDs + 5, sh - 2)
        val bodyHalfWDs = max(5, (candidateFull.width() * 0.24f).toInt())
        val cxBaseDs = (seedFull.centerX() * 0.5f).toInt().coerceIn(bodyHalfWDs + 2, sw - bodyHalfWDs - 3)

        // Check red saturation ratio inside candidate box (enemies are armored/camo, not >26% solid red)
        val cL = candidateFull.left.toInt().coerceIn(0, w - 1)
        val cR = candidateFull.right.toInt().coerceIn(cL + 1, w)
        val cT = candidateFull.top.toInt().coerceIn(0, h - 1)
        val cB = candidateFull.bottom.toInt().coerceIn(cT + 1, h)
        var redCount = 0
        var totalSampled = 0
        for (y in cT until cB step 2) {
            val row = y * w
            for (x in cL until cR step 2) {
                if (redMask[row + x].toInt() != 0) redCount++
                totalSampled++
            }
        }
        if (totalSampled > 0 && (redCount.toFloat() / totalSampled.toFloat()) > 0.26f) {
            return null
        }

        // 1. Immediate under-seed check: red stripes painted on bright white concrete ("01" barrier) or sand
        // sit directly on bright uniform surface rather than dark/textured soldier armor.
        val underTopDs = (seedFull.bottom * 0.5f).toInt().coerceIn(1, sh - 4)
        val underBottomDs = (underTopDs + 6).coerceAtMost(sh - 1)
        val underLeftDs = (cxBaseDs - 3).coerceAtLeast(1)
        val underRightDs = (cxBaseDs + 3).coerceAtMost(sw - 2)
        var underSum = 0L
        var underN = 0
        for (y in underTopDs until underBottomDs) {
            val row = y * sw
            for (x in underLeftDs..underRightDs) {
                underSum += lumaDs[row + x]
                underN++
            }
        }
        if (underN > 0 && (underSum.toFloat() / underN) > 155f) {
            return null
        }

        // Try centered torso column and left/right shoulder-offset torso columns (front visor vs back shoulder LED)
        val maxShoulderShift = bodyHalfWDs * 2
        val shiftOffsets = intArrayOf(0, -bodyHalfWDs, bodyHalfWDs, -maxShoulderShift, maxShoulderShift)
        val flankW = max(6, bodyHalfWDs)

        for (dx in shiftOffsets) {
            val tLeft = (cxBaseDs + dx - bodyHalfWDs).coerceIn(1, sw - 4)
            val tRight = (cxBaseDs + dx + bodyHalfWDs).coerceIn(tLeft + 2, sw - 2)
            val lFlankStart = (tLeft - flankW - 4).coerceAtLeast(1)
            val lFlankEnd = (tLeft - 4).coerceAtLeast(lFlankStart + 1)
            val rFlankStart = (tRight + 4).coerceAtMost(sw - 2)
            val rFlankEnd = (tRight + flankW + 4).coerceAtMost(sw - 1)

            var torsoSum = 0L
            var torsoSq = 0L
            var torsoGradSum = 0L
            var torsoN = 0
            var leftSum = 0L
            var leftN = 0
            var rightSum = 0L
            var rightN = 0

            for (y in torsoTopDs until torsoBottomDs step 2) {
                val row = y * sw
                for (x in tLeft until tRight step 2) {
                    val v = lumaDs[row + x]
                    torsoSum += v
                    torsoSq += v.toLong() * v.toLong()
                    if (x + 1 < sw && y + 1 < sh) {
                        torsoGradSum += abs(v - lumaDs[row + x + 1]) + abs(v - lumaDs[row + sw + x])
                    }
                    torsoN++
                }
                for (x in lFlankStart until lFlankEnd step 2) {
                    leftSum += lumaDs[row + x]
                    leftN++
                }
                for (x in rFlankStart until rFlankEnd step 2) {
                    rightSum += lumaDs[row + x]
                    rightN++
                }
            }

            if (torsoN < 6 || leftN < 4 || rightN < 4) continue
            val torsoMean = torsoSum.toFloat() / torsoN
            val torsoVar = (torsoSq.toDouble() / torsoN) - (torsoMean * torsoMean)
            val avgGrad = torsoGradSum.toFloat() / torsoN
            val leftMean = leftSum.toFloat() / leftN
            val rightMean = rightSum.toFloat() / rightN

            // CRITICAL SAME-SIGN CHECK:
            // A real soldier stands in front of background, so torso must be consistently darker than BOTH flanks
            // OR consistently brighter than BOTH flanks — never a wall corner/edge gradient (left > torso > right).
            val darkerThanBoth = (leftMean - torsoMean >= 14f) && (rightMean - torsoMean >= 14f)
            val brighterThanBoth = (torsoMean - leftMean >= 16f) && (torsoMean - rightMean >= 16f)
            val sameSignTexturedDark = torsoMean <= 115f && avgGrad >= 13f &&
                (leftMean - torsoMean >= 10f) && (rightMean - torsoMean >= 10f)

            if ((darkerThanBoth || brighterThanBoth || sameSignTexturedDark) && torsoVar >= 35.0) {
                // 2. Top-of-head clearance check: standing soldiers end below the sky/upper background;
                // continuous vertical poles, crane beams, and wall seams continue dark upward.
                val headClearBottomDs = ((candidateFull.top * 0.5f).toInt() - 3).coerceAtLeast(1)
                val headClearTopDs = (headClearBottomDs - max(6, (torsoBottomDs - torsoTopDs) / 4)).coerceAtLeast(0)
                if (headClearBottomDs > headClearTopDs + 1) {
                    var aboveSum = 0L
                    var aboveN = 0
                    for (y in headClearTopDs until headClearBottomDs step 2) {
                        val row = y * sw
                        for (x in tLeft until tRight step 2) {
                            aboveSum += lumaDs[row + x]
                            aboveN++
                        }
                    }
                    if (aboveN >= 4) {
                        val aboveMean = aboveSum.toFloat() / aboveN
                        val avgFlank = (leftMean + rightMean) * 0.5f
                        val endsAtHead = if (torsoMean < avgFlank) {
                            aboveMean >= torsoMean + 14f || abs(aboveMean - avgFlank) <= abs(torsoMean - avgFlank) * 0.65f
                        } else {
                            aboveMean <= torsoMean - 14f || abs(aboveMean - avgFlank) <= abs(torsoMean - avgFlank) * 0.65f
                        }
                        if (!endsAtHead) continue
                    }
                }

                val shiftFullX = dx * 2f
                val shiftedL = (candidateFull.left + shiftFullX).coerceIn(0f, w.toFloat() - candidateFull.width())
                val shiftedR = (shiftedL + candidateFull.width()).coerceAtMost(w.toFloat())
                val adjustedLeft = min(shiftedL, seedFull.left - 4f).coerceAtLeast(0f)
                val adjustedRight = max(shiftedR, seedFull.right + 4f).coerceAtMost(w.toFloat())
                return RectF(
                    adjustedLeft,
                    candidateFull.top,
                    adjustedRight,
                    candidateFull.bottom
                )
            }
        }
        return null
    }

    private fun runOnnxInference(bitmap: Bitmap): List<Detection> {
        val session = ortSession ?: return emptyList()
        val name = inputName ?: return emptyList()

        srcRect.set(0, 0, bitmap.width, bitmap.height)
        modelCanvas.drawBitmap(bitmap, srcRect, dstRect, null)
        modelBitmap.getPixels(modelPixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

        val planeSize = INPUT_SIZE * INPUT_SIZE
        val arr = inputFloatBuffer.array()
        for (i in 0 until planeSize) {
            val p = modelPixels[i]
            arr[i] = ((p ushr 16) and 0xFF) / 255f
            arr[planeSize + i] = ((p ushr 8) and 0xFF) / 255f
            arr[2 * planeSize + i] = (p and 0xFF) / 255f
        }
        inputFloatBuffer.rewind()

        return try {
            OnnxTensor.createTensor(ortEnv, inputFloatBuffer, inputShape).use { tensor ->
                session.run(mapOf(name to tensor)).use { result ->
                    val rawValue = result[0].value
                    val candidates = parseOnnxOutput(rawValue, bitmap.width.toFloat(), bitmap.height.toFloat())
                    applyNms(candidates, NMS_IOU_THRESHOLD)
                }
            }
        } catch (t: Throwable) {
            Timber.e(t, "ONNX inference failed")
            emptyList()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseOnnxOutput(
        output: Any?,
        captureWidth: Float,
        captureHeight: Float
    ): List<Detection> {
        val batch = output as? Array<*> ?: return emptyList()
        val matrix = batch.firstOrNull() as? Array<FloatArray> ?: return emptyList()
        if (matrix.isEmpty()) return emptyList()

        val scaleToCaptureX = captureWidth / INPUT_SIZE.toFloat()
        val scaleToCaptureY = captureHeight / INPUT_SIZE.toFloat()
        val detections = ArrayList<Detection>()

        val rows = matrix.size
        val cols = matrix[0].size

        if (rows in 5..120 && cols > rows) {
            val numBoxes = cols
            val numClasses = rows - 4
            val classLimit = if (numClasses >= 20) 1 else numClasses
            for (i in 0 until numBoxes) {
                var bestScore = 0f
                for (c in 0 until classLimit) {
                    val s = matrix[4 + c][i]
                    if (s > bestScore) bestScore = s
                }
                if (bestScore >= CONF_THRESHOLD) {
                    addScaledBox(
                        detections,
                        matrix[0][i], matrix[1][i], matrix[2][i], matrix[3][i],
                        bestScore, scaleToCaptureX, scaleToCaptureY, captureWidth, captureHeight
                    )
                }
            }
        } else if (cols >= 5) {
            val numClasses = cols - 5
            val classLimit = if (numClasses >= 20) 1 else numClasses
            for (r in 0 until rows) {
                val row = matrix[r]
                val objConf = row[4]
                if (objConf < CONF_THRESHOLD) continue
                var bestClass = 1f
                if (classLimit > 0) {
                    bestClass = 0f
                    for (c in 0 until classLimit) {
                        if (row[5 + c] > bestClass) bestClass = row[5 + c]
                    }
                }
                val score = objConf * bestClass
                if (score >= CONF_THRESHOLD) {
                    addScaledBox(
                        detections,
                        row[0], row[1], row[2], row[3],
                        score, scaleToCaptureX, scaleToCaptureY, captureWidth, captureHeight
                    )
                }
            }
        }

        return detections
    }

    private fun addScaledBox(
        out: MutableList<Detection>,
        cxModel: Float,
        cyModel: Float,
        wModel: Float,
        hModel: Float,
        score: Float,
        sx: Float,
        sy: Float,
        maxW: Float,
        maxH: Float
    ) {
        val isNorm = cxModel <= 1.5f && cyModel <= 1.5f && wModel <= 1.5f && hModel <= 1.5f
        val mult = if (isNorm) INPUT_SIZE.toFloat() else 1f
        val left = ((cxModel - wModel * 0.5f) * mult * sx).coerceIn(0f, maxW)
        val top = ((cyModel - hModel * 0.5f) * mult * sy).coerceIn(0f, maxH)
        val right = ((cxModel + wModel * 0.5f) * mult * sx).coerceIn(0f, maxW)
        val bottom = ((cyModel + hModel * 0.5f) * mult * sy).coerceIn(0f, maxH)
        if (right - left > 4f && bottom - top > 4f) {
            val box = RectF(left, top, right, bottom)
            out.add(
                Detection(
                    box = box,
                    confidence = score,
                    label = "onnx_person",
                    highConfidenceCue = true,
                    skeleton = defaultSkeletonForBox(box)
                )
            )
        }
    }

    private fun applyNms(boxes: List<Detection>, iouThreshold: Float): List<Detection> {
        if (boxes.size <= 1) return boxes
        val sorted = boxes.sortedByDescending { it.confidence }
        val kept = ArrayList<Detection>(sorted.size)
        val suppressed = BooleanArray(sorted.size)

        for (i in sorted.indices) {
            if (suppressed[i]) continue
            val current = sorted[i]
            kept.add(current)
            for (j in i + 1 until sorted.size) {
                if (!suppressed[j] && computeIoU(current.box, sorted[j].box) > iouThreshold) {
                    suppressed[j] = true
                }
            }
        }
        return kept
    }

    fun runFallbackContours(mask: ByteArray, width: Int, height: Int): List<Detection> {
        val total = width * height
        if (total <= 0 || width < 3 || height < 3) return emptyList()

        if (dilateBuf.size < total) dilateBuf = ByteArray(total)
        if (closedBuf.size < total) closedBuf = ByteArray(total)

        dilateBuf.fill(0, 0, total)
        for (y in 1 until height - 1) {
            val rowOffset = y * width
            for (x in 1 until width - 1) {
                val idx = rowOffset + x
                if (mask[idx].toInt() != 0 ||
                    mask[idx - 1].toInt() != 0 || mask[idx + 1].toInt() != 0 ||
                    mask[idx - width].toInt() != 0 || mask[idx + width].toInt() != 0 ||
                    mask[idx - width - 1].toInt() != 0 || mask[idx - width + 1].toInt() != 0 ||
                    mask[idx + width - 1].toInt() != 0 || mask[idx + width + 1].toInt() != 0
                ) {
                    dilateBuf[idx] = 1
                }
            }
        }

        closedBuf.fill(0, 0, total)
        for (y in 1 until height - 1) {
            val rowOffset = y * width
            for (x in 1 until width - 1) {
                val idx = rowOffset + x
                if (dilateBuf[idx].toInt() != 0 &&
                    dilateBuf[idx - 1].toInt() != 0 && dilateBuf[idx + 1].toInt() != 0 &&
                    dilateBuf[idx - width].toInt() != 0 && dilateBuf[idx + width].toInt() != 0 &&
                    dilateBuf[idx - width - 1].toInt() != 0 && dilateBuf[idx - width + 1].toInt() != 0 &&
                    dilateBuf[idx + width - 1].toInt() != 0 && dilateBuf[idx + width + 1].toInt() != 0
                ) {
                    closedBuf[idx] = 1
                }
            }
        }

        return runContourBfs(closedBuf, width, height, FALLBACK_MIN_AREA, FALLBACK_MAX_AREA)
            .map { it.copy(highConfidenceCue = true, skeleton = defaultSkeletonForBox(it.box)) }
    }

    private fun runContourBfs(
        mask: ByteArray,
        width: Int,
        height: Int,
        minArea: Int,
        maxArea: Int
    ): List<Detection> {
        val total = width * height
        if (total <= 0 || width < 3 || height < 3) return emptyList()
        if (visitedBuf.size < total) visitedBuf = ByteArray(total)
        visitedBuf.fill(0, 0, total)

        val detections = ArrayList<Detection>()
        for (y in 1 until height - 1) {
            val rowOffset = y * width
            for (x in 1 until width - 1) {
                val startIdx = rowOffset + x
                if (mask[startIdx].toInt() == 0 || visitedBuf[startIdx].toInt() != 0) continue

                var head = 0
                var tail = 0
                visitedBuf[startIdx] = 1
                bfsQueue[tail++] = startIdx

                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                var pixelArea = 0

                while (head < tail) {
                    val cur = bfsQueue[head++]
                    pixelArea++
                    val cy = cur / width
                    val cx = cur - cy * width

                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    val leftIdx = cur - 1
                    if (cx > 0 && mask[leftIdx].toInt() != 0 && visitedBuf[leftIdx].toInt() == 0) {
                        visitedBuf[leftIdx] = 1
                        tail = enqueuePixel(tail, leftIdx)
                    }
                    val rightIdx = cur + 1
                    if (cx + 1 < width && mask[rightIdx].toInt() != 0 && visitedBuf[rightIdx].toInt() == 0) {
                        visitedBuf[rightIdx] = 1
                        tail = enqueuePixel(tail, rightIdx)
                    }
                    val upIdx = cur - width
                    if (cy > 0 && mask[upIdx].toInt() != 0 && visitedBuf[upIdx].toInt() == 0) {
                        visitedBuf[upIdx] = 1
                        tail = enqueuePixel(tail, upIdx)
                    }
                    val downIdx = cur + width
                    if (cy + 1 < height && mask[downIdx].toInt() != 0 && visitedBuf[downIdx].toInt() == 0) {
                        visitedBuf[downIdx] = 1
                        tail = enqueuePixel(tail, downIdx)
                    }
                }

                val bboxArea = (maxX - minX + 1) * (maxY - minY + 1)
                if (pixelArea in minArea..maxArea ||
                    (pixelArea >= minArea / 2 && bboxArea in minArea..maxArea)
                ) {
                    val conf = (pixelArea.toFloat() / bboxArea.coerceAtLeast(1).toFloat()).coerceIn(0.35f, 0.99f)
                    detections.add(
                        Detection(
                            box = RectF(
                                minX.toFloat(),
                                minY.toFloat(),
                                (maxX + 1).toFloat(),
                                (maxY + 1).toFloat()
                            ),
                            confidence = conf,
                            label = "enemy_hsv"
                        )
                    )
                }
            }
        }
        return detections
    }

    private fun enqueuePixel(tail: Int, idx: Int): Int {
        if (tail >= bfsQueue.size) {
            bfsQueue = bfsQueue.copyOf(bfsQueue.size * 2)
        }
        bfsQueue[tail] = idx
        return tail + 1
    }

    fun release() {
        try {
            ortSession?.close()
        } catch (t: Throwable) {
            Timber.w(t, "Error closing OrtSession")
        } finally {
            ortSession = null
        }
        if (!modelBitmap.isRecycled) {
            modelBitmap.recycle()
        }
    }

    companion object {
        const val MODEL_ASSET_NAME = "enemy.onnx"
        const val INPUT_SIZE = 416
        const val CONF_THRESHOLD = 0.35f
        const val NMS_IOU_THRESHOLD = 0.45f
        const val FALLBACK_MIN_AREA = 900
        const val FALLBACK_MAX_AREA = 40000
        const val DEFAULT_MOTION_THRESHOLD = 26
        const val RED_SEED_MIN_AREA = 20
        private const val MULTI_MIN_AREA_DS = 120
        private const val MULTI_MAX_AREA_DS = 9500
        private const val BODY_MIN_AREA_DS = 90
        private const val BODY_MAX_AREA_DS = 7500
        private const val BODY_CONTRAST_THRESHOLD = 24
        private const val MAX_GLOBAL_ALIGNMENT_ERR = 12
        private const val CUSTOM_COLOR_MIN_AREA = 64
        private const val CUSTOM_COLOR_MIN_S = 90
        private const val CUSTOM_COLOR_MIN_V = 70
        private const val CUSTOM_COLOR_HUE_TOLERANCE_DEG = 20

        fun computeIoU(a: RectF, b: RectF): Float {
            val interLeft = max(a.left, b.left)
            val interTop = max(a.top, b.top)
            val interRight = min(a.right, b.right)
            val interBottom = min(a.bottom, b.bottom)
            val interW = max(0f, interRight - interLeft)
            val interH = max(0f, interBottom - interTop)
            val interArea = interW * interH
            if (interArea <= 0f) return 0f
            val areaA = max(0f, a.width()) * max(0f, a.height())
            val areaB = max(0f, b.width()) * max(0f, b.height())
            val union = areaA + areaB - interArea
            return if (union > 0f) interArea / union else 0f
        }
    }
}
