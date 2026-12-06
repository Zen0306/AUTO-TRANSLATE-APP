package com.mangalens.autotranslate

import com.mangalens.autotranslate.capture.FrameChangeDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameChangeDetectorTest {

    private val detector = FrameChangeDetector(gridCols = 4, gridRows = 4)

    @Test
    fun identicalFramesHaveZeroDifference() {
        val sigA = detector.signatureFromGrid(IntArray(16) { 200 })
        val sigB = detector.signatureFromGrid(IntArray(16) { 200 })
        assertEquals(0f, detector.computeDifference(sigA, sigB), 0.0001f)
    }

    @Test
    fun pageTurnExceedsChangeThreshold() {
        val sigA = detector.signatureFromGrid(IntArray(16) { 240 })
        val sigB = detector.signatureFromGrid(IntArray(16) { i -> if (i % 2 == 0) 40 else 240 })
        val diff = detector.computeDifference(sigA, sigB)
        assertTrue("Expected diff > threshold, got $diff", diff > FrameChangeDetector.PAGE_CHANGE_THRESHOLD)
    }

    @Test
    fun excludedOverlayCellsDoNotTriggerFalseChange() {
        val sigA = detector.signatureFromGrid(IntArray(16) { 220 })
        val lumasB = IntArray(16) { 220 }
        val maskB = BooleanArray(16) { true }
        // Simulate our own overlay changing cells 0..3 dramatically, while masked out
        for (i in 0..3) {
            lumasB[i] = 10
            maskB[i] = false
        }
        val sigB = detector.signatureFromGrid(lumasB, maskB)
        assertEquals(0f, detector.computeDifference(sigA, sigB), 0.0001f)
    }

    @Test
    fun computesSignatureDirectlyFromRgbaByteBuffer() {
        val width = 8
        val height = 8
        val pixelStride = 4
        val rowStride = width * pixelStride
        val whiteBuf = java.nio.ByteBuffer.allocate(height * rowStride)
        val blackBuf = java.nio.ByteBuffer.allocate(height * rowStride)

        for (i in 0 until width * height) {
            whiteBuf.put(0xFF.toByte()).put(0xFF.toByte()).put(0xFF.toByte()).put(0xFF.toByte())
            blackBuf.put(0x00.toByte()).put(0x00.toByte()).put(0x00.toByte()).put(0xFF.toByte())
        }
        whiteBuf.rewind()
        blackBuf.rewind()

        val sigWhite = detector.computeSignatureFromRgbaBuffer(whiteBuf, width, height, pixelStride, rowStride)
        val sigBlack = detector.computeSignatureFromRgbaBuffer(blackBuf, width, height, pixelStride, rowStride)

        val diff = detector.computeDifference(sigWhite, sigBlack)
        assertTrue("Expected near 1.0 diff between white & black frames, got $diff", diff > 0.95f)
    }
}
