package com.codm.assist.capture

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.view.WindowManager
import timber.log.Timber
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Manages MediaProjection -> VirtualDisplay -> ImageReader (RGBA_8888, maxImages=2).
 * Capture width is capped at 1280px preserving aspect ratio.
 * Always calls acquireLatestImage() and closes the Image in a finally block,
 * reusing a single mutable Bitmap + Canvas so memory remains flat over long runs.
 */
class ScreenCapture(
    private val context: Context,
    private val callbackHandler: Handler,
    private val onProjectionStopped: (String) -> Unit
) {
    private val projectionManager =
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var reusableBitmap: Bitmap? = null
    private var reusableCanvas: Canvas? = null
    private var rowScratchBitmap: Bitmap? = null
    private val srcRect = Rect()
    private val dstRect = Rect()

    var realWidth: Int = 1920
        private set
    var realHeight: Int = 1080
        private set
    var captureWidth: Int = 1280
        private set
    var captureHeight: Int = 720
        private set
    var scaleX: Float = 1f
        private set
    var scaleY: Float = 1f
        private set

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Timber.w("MediaProjection stopped by system or user")
            release()
            onProjectionStopped("ضبط صفحه (MediaProjection) توسط سیستم یا کاربر متوقف شد.")
        }
    }

    fun start(resultCode: Int, data: Intent): Boolean {
        release()
        val projection = try {
            projectionManager.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            Timber.e(t, "Failed to obtain MediaProjection")
            return false
        } ?: return false

        val bounds = windowManager.currentWindowMetrics.bounds
        val w = bounds.width().coerceAtLeast(1)
        val h = bounds.height().coerceAtLeast(1)
        // Ensure landscape dimensions match current display
        realWidth = w
        realHeight = h

        val densityDpi = context.resources.displayMetrics.densityDpi
        captureWidth = min(realWidth, MAX_CAPTURE_WIDTH).coerceAtLeast(1)
        val aspectRatio = realHeight.toFloat() / realWidth.toFloat()
        captureHeight = (captureWidth * aspectRatio).roundToInt().coerceAtLeast(1)

        scaleX = realWidth.toFloat() / captureWidth.toFloat()
        scaleY = realHeight.toFloat() / captureHeight.toFloat()

        reusableBitmap = Bitmap.createBitmap(captureWidth, captureHeight, Bitmap.Config.ARGB_8888)
        reusableCanvas = Canvas(reusableBitmap!!)
        dstRect.set(0, 0, captureWidth, captureHeight)

        imageReader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            PixelFormat.RGBA_8888,
            MAX_IMAGES
        )

        projection.registerCallback(projectionCallback, callbackHandler)

        virtualDisplay = projection.createVirtualDisplay(
            VIRTUAL_DISPLAY_NAME,
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            callbackHandler
        )

        mediaProjection = projection
        Timber.i(
            "ScreenCapture started: real=%dx%d, capture=%dx%d, scale=(%.3f, %.3f)",
            realWidth, realHeight, captureWidth, captureHeight, scaleX, scaleY
        )
        return true
    }

    /**
     * Acquires the latest frame into the reused mutable Bitmap.
     * Returns null if no new image is available.
     */
    fun acquireFrame(): Bitmap? {
        val reader = imageReader ?: return null
        val targetBitmap = reusableBitmap ?: return null
        val targetCanvas = reusableCanvas ?: return null

        val image = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            Timber.w(t, "acquireLatestImage failed")
            return null
        } ?: return null

        try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * captureWidth

            if (rowPadding <= 0) {
                buffer.rewind()
                targetBitmap.copyPixelsFromBuffer(buffer)
            } else {
                val paddedWidth = captureWidth + rowPadding / pixelStride
                var scratch = rowScratchBitmap
                if (scratch == null || scratch.isRecycled || scratch.width != paddedWidth || scratch.height != captureHeight) {
                    scratch?.recycle()
                    scratch = Bitmap.createBitmap(paddedWidth, captureHeight, Bitmap.Config.ARGB_8888)
                    rowScratchBitmap = scratch
                }
                buffer.rewind()
                scratch.copyPixelsFromBuffer(buffer)
                srcRect.set(0, 0, captureWidth, captureHeight)
                targetCanvas.drawBitmap(scratch, srcRect, dstRect, null)
            }
            return targetBitmap
        } catch (t: Throwable) {
            Timber.e(t, "Failed copying ImageReader frame into bitmap")
            return null
        } finally {
            image.close()
        }
    }

    fun release() {
        try {
            virtualDisplay?.release()
        } catch (t: Throwable) {
            Timber.w(t, "Error releasing VirtualDisplay")
        } finally {
            virtualDisplay = null
        }

        try {
            imageReader?.close()
        } catch (t: Throwable) {
            Timber.w(t, "Error closing ImageReader")
        } finally {
            imageReader = null
        }

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (t: Throwable) {
            Timber.w(t, "Error stopping MediaProjection")
        } finally {
            mediaProjection = null
        }

        rowScratchBitmap?.let {
            if (!it.isRecycled) it.recycle()
        }
        rowScratchBitmap = null

        reusableBitmap?.let {
            if (!it.isRecycled) it.recycle()
        }
        reusableBitmap = null
        reusableCanvas = null
    }

    companion object {
        const val MAX_CAPTURE_WIDTH = 1280
        const val MAX_IMAGES = 2
        private const val VIRTUAL_DISPLAY_NAME = "CodmAssistCapture"
    }
}
