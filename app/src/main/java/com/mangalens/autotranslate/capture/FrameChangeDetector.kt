package com.mangalens.autotranslate.capture

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Ultra-lightweight screen-change detector for manga page turns and webtoon scrolling.
 * Samples a 16x24 luminance grid (~384 pixels, < 0.1ms) directly from an ImageReader ByteBuffer
 * with ZERO Bitmap allocation during continuous monitoring.
 */
class FrameChangeDetector(
    private val gridCols: Int = 16,
    private val gridRows: Int = 24
) {

    data class FrameSignature(
        val lumas: IntArray,
        val validMask: BooleanArray
    )

    /**
     * Zero-allocation signature extraction directly from an RGBA_8888 ByteBuffer.
     */
    fun computeSignatureFromRgbaBuffer(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int,
        excludedNormalizedRects: List<RectF> = emptyList()
    ): FrameSignature {
        val total = gridCols * gridRows
        val lumas = IntArray(total)
        val valid = BooleanArray(total)

        if (width <= 0 || height <= 0) return FrameSignature(lumas, valid)
        val limit = buffer.limit()

        var idx = 0
        for (r in 0 until gridRows) {
            val ny = (r + 0.5f) / gridRows
            val py = (ny * height).toInt().coerceIn(0, height - 1)
            val rowOffset = py * rowStride
            for (c in 0 until gridCols) {
                val nx = (c + 0.5f) / gridCols
                val px = (nx * width).toInt().coerceIn(0, width - 1)

                val isExcluded = excludedNormalizedRects.any { rect ->
                    nx >= rect.left && nx <= rect.right && ny >= rect.top && ny <= rect.bottom
                }

                if (!isExcluded) {
                    val offset = rowOffset + px * pixelStride
                    if (offset + 2 < limit) {
                        val red = buffer.get(offset).toInt() and 0xFF
                        val green = buffer.get(offset + 1).toInt() and 0xFF
                        val blue = buffer.get(offset + 2).toInt() and 0xFF
                        lumas[idx] = (77 * red + 150 * green + 29 * blue) shr 8
                        valid[idx] = true
                    }
                }
                idx++
            }
        }
        return FrameSignature(lumas, valid)
    }

    fun computeSignature(
        bitmap: Bitmap,
        excludedNormalizedRects: List<RectF> = emptyList()
    ): FrameSignature {
        val total = gridCols * gridRows
        val lumas = IntArray(total)
        val valid = BooleanArray(total)

        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return FrameSignature(lumas, valid)

        var idx = 0
        for (r in 0 until gridRows) {
            val ny = (r + 0.5f) / gridRows
            val py = (ny * h).toInt().coerceIn(0, h - 1)
            for (c in 0 until gridCols) {
                val nx = (c + 0.5f) / gridCols
                val px = (nx * w).toInt().coerceIn(0, w - 1)

                val isExcluded = excludedNormalizedRects.any { rect ->
                    nx >= rect.left && nx <= rect.right && ny >= rect.top && ny <= rect.bottom
                }

                if (!isExcluded) {
                    val pixel = bitmap.getPixel(px, py)
                    val luma = (77 * Color.red(pixel) + 150 * Color.green(pixel) + 29 * Color.blue(pixel)) shr 8
                    lumas[idx] = luma
                    valid[idx] = true
                }
                idx++
            }
        }
        return FrameSignature(lumas, valid)
    }

    /**
     * Returns normalized mean absolute luminance difference in [0.0, 1.0].
     */
    fun computeDifference(a: FrameSignature?, b: FrameSignature?): Float {
        if (a == null || b == null) return 1.0f
        if (a.lumas.size != b.lumas.size) return 1.0f

        var diffSum = 0L
        var compared = 0
        for (i in a.lumas.indices) {
            if (a.validMask[i] && b.validMask[i]) {
                diffSum += abs(a.lumas[i] - b.lumas[i])
                compared++
            }
        }
        if (compared == 0) return 0f
        return (diffSum.toFloat() / compared) / 255f
    }

    /**
     * Pure-JVM helper for unit testing difference calculations without Android Bitmaps.
     */
    fun signatureFromGrid(lumas: IntArray, validMask: BooleanArray = BooleanArray(lumas.size) { true }): FrameSignature =
        FrameSignature(lumas, validMask)

    companion object {
        /** Threshold above which a manga page turn or scroll is considered significant. */
        const val PAGE_CHANGE_THRESHOLD = 0.030f

        /** Threshold below which consecutive frames are considered visually settled. */
        const val SETTLED_THRESHOLD = 0.012f
    }
}
