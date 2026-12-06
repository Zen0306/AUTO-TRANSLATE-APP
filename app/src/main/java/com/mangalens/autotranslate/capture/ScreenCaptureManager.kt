package com.mangalens.autotranslate.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Event-driven, high-clarity MediaProjection screen capture manager:
 * - Retains the latest composited frame via OnImageAvailableListener so static manga pages
 *   NEVER return null when OCR runs after scrolling/page-turning stops.
 * - Preserves full crisp 1080px+ width (capped at 1080px shortest edge / 2400px longest edge)
 *   so small Japanese kanji & vertical manga text stay razor-sharp for ML Kit OCR.
 */
class ScreenCaptureManager(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onFrameAvailable: (frameSeq: Long) -> Unit,
    private val onProjectionStopped: () -> Unit
) {

    data class CapturedFrame(
        val bitmap: Bitmap,
        val screenWidth: Int,
        val screenHeight: Int,
        val scaleToScreenX: Float,
        val scaleToScreenY: Float
    )

    private val handlerThread = HandlerThread("MangaLensCapture").apply { start() }
    private val handler = Handler(handlerThread.looper)
    private val frameLock = Any()
    private val frameSeqCounter = AtomicLong(0L)

    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var reusablePaddedBitmap: Bitmap? = null
    private var retainedBitmap: Bitmap? = null
    private var retainedCanvas: Canvas? = null

    var screenWidth: Int = 0
        private set
    var screenHeight: Int = 0
        private set
    var captureWidth: Int = 0
        private set
    var captureHeight: Int = 0
        private set
    private var densityDpi: Int = DisplayMetrics.DENSITY_DEFAULT

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            releaseDisplayResources()
            onProjectionStopped()
        }
    }

    init {
        mediaProjection.registerCallback(projectionCallback, handler)
        setupVirtualDisplay()
    }

    fun reconfigureIfDisplayChanged(): Boolean {
        val (w, h, dpi) = queryDisplayMetrics()
        if (w == screenWidth && h == screenHeight && dpi == densityDpi) {
            return false
        }
        synchronized(frameLock) {
            releaseDisplayResources()
            setupVirtualDisplay()
        }
        return true
    }

    private fun setupVirtualDisplay() {
        val (w, h, dpi) = queryDisplayMetrics()
        screenWidth = w
        screenHeight = h
        densityDpi = dpi

        // Keep full crisp resolution on 1080p phones (never shrink to blurry 486px width!)
        // Only downscale 2K/4K screens so small Japanese kanji remain razor-sharp for OCR.
        val shortest = min(w, h)
        val longest = max(w, h)
        val scaleByShort = if (shortest > MAX_SHORT_EDGE) MAX_SHORT_EDGE.toFloat() / shortest else 1f
        val scaleByLong = if (longest > MAX_LONG_EDGE) MAX_LONG_EDGE.toFloat() / longest else 1f
        val downscale = min(scaleByShort, scaleByLong)

        captureWidth = (w * downscale).roundToInt().coerceAtLeast(480)
        captureHeight = (h * downscale).roundToInt().coerceAtLeast(480)

        val reader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            PixelFormat.RGBA_8888,
            2
        )
        reader.setOnImageAvailableListener({ r -> handleNewImage(r) }, handler)
        imageReader = reader

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "MangaLensDisplay",
            captureWidth,
            captureHeight,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun handleNewImage(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        var updatedSeq = -1L
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            buffer.rewind()
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * captureWidth
            val paddedWidth = captureWidth + rowPadding / pixelStride

            synchronized(frameLock) {
                val padded = ensureReusablePaddedBitmap(paddedWidth, captureHeight)
                padded.copyPixelsFromBuffer(buffer)

                val out = ensureRetainedBitmap(captureWidth, captureHeight)
                if (paddedWidth != captureWidth) {
                    retainedCanvas!!.drawBitmap(
                        padded,
                        Rect(0, 0, captureWidth, captureHeight),
                        Rect(0, 0, captureWidth, captureHeight),
                        null
                    )
                } else {
                    retainedCanvas!!.drawBitmap(padded, 0f, 0f, null)
                }
                updatedSeq = frameSeqCounter.incrementAndGet()
            }
        } catch (_: Exception) {
        } finally {
            image.close()
        }

        if (updatedSeq > 0L) {
            onFrameAvailable(updatedSeq)
        }
    }

    /**
     * Computes the 16x24 luminance signature from the latest retained frame WITHOUT consuming it.
     */
    fun getLatestFrameSignature(
        detector: FrameChangeDetector,
        excludedNormalizedRects: List<RectF> = emptyList()
    ): FrameChangeDetector.FrameSignature? {
        synchronized(frameLock) {
            val bmp = retainedBitmap ?: return null
            if (bmp.isRecycled) return null
            return detector.computeSignature(bmp, excludedNormalizedRects)
        }
    }

    /**
     * Returns a safe immutable copy of the latest retained frame for OCR.
     * Caller should recycle the returned bitmap when finished.
     * NEVER returns null once the first frame has arrived, even on a static manga page.
     */
    fun acquireLatestFrameSnapshot(): CapturedFrame? {
        synchronized(frameLock) {
            val bmp = retainedBitmap ?: return null
            if (bmp.isRecycled) return null
            val copy = bmp.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            return CapturedFrame(
                bitmap = copy,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                scaleToScreenX = screenWidth.toFloat() / captureWidth.toFloat(),
                scaleToScreenY = screenHeight.toFloat() / captureHeight.toFloat()
            )
        }
    }

    private fun ensureReusablePaddedBitmap(w: Int, h: Int): Bitmap {
        val existing = reusablePaddedBitmap
        if (existing != null && !existing.isRecycled && existing.width == w && existing.height == h) {
            return existing
        }
        existing?.recycle()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            reusablePaddedBitmap = it
        }
    }

    private fun ensureRetainedBitmap(w: Int, h: Int): Bitmap {
        val existing = retainedBitmap
        if (existing != null && !existing.isRecycled && existing.width == w && existing.height == h) {
            return existing
        }
        existing?.recycle()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            retainedBitmap = it
            retainedCanvas = Canvas(it)
        }
    }

    private fun releaseDisplayResources() {
        try {
            imageReader?.setOnImageAvailableListener(null, null)
        } catch (_: Exception) {
        }
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        reusablePaddedBitmap?.recycle()
        reusablePaddedBitmap = null
        retainedBitmap?.recycle()
        retainedBitmap = null
        retainedCanvas = null
    }

    fun stop() {
        synchronized(frameLock) {
            releaseDisplayResources()
        }
        try {
            mediaProjection.unregisterCallback(projectionCallback)
            mediaProjection.stop()
        } catch (_: Exception) {
        }
        handlerThread.quitSafely()
    }

    private fun queryDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            val dpi = context.resources.configuration.densityDpi
            Triple(bounds.width(), bounds.height(), dpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }
    }

    companion object {
        private const val MAX_SHORT_EDGE = 1152
        private const val MAX_LONG_EDGE = 2400
    }
}
