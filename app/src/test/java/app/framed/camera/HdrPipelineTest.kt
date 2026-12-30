package app.framed.camera

import app.framed.camera.hdr.HdrPipeline
import app.framed.camera.hdr.RawInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.sqrt

class HdrPipelineTest {
    private val width = 320
    private val height = 240

    private fun info() = RawInfo(
        width, height, 0, FloatArray(4) { 64f }, 1023f, floatArrayOf(1f, 1f, 1f, 1f),
        floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), noiseScale = 6e-4f, noiseOffset = 1e-5f,
    )

    /** A dim grey wall with a brighter square, shifted by (dx, dy), with sensor noise. */
    private fun frame(seed: Long, dx: Int = 0, dy: Int = 0, noisy: Boolean = true): ShortArray {
        val random = Random(seed)
        return ShortArray(width * height) { i ->
            val x = i % width + dx
            val y = i / width + dy
            var v = if (x in 80 until 200 && y in 60 until 160) 0.2f else 0.05f
            if (noisy) v += (random.nextGaussian() * sqrt(6e-4 * v + 1e-5)).toFloat()
            (64 + v * 959).toInt().coerceIn(0, 1023).toShort()
        }
    }

    private fun develop(frames: List<ShortArray>): IntArray {
        val out = IntArray(width * height)
        HdrPipeline.process(frames, info()) { y, rows, argb -> argb.copyInto(out, y * width, 0, width * rows) }
        return out
    }

    /** Standard deviation of green over a flat patch. */
    private fun grain(image: IntArray): Double {
        val values = ArrayList<Int>()
        for (y in 180 until 220) for (x in 20 until 120) values.add((image[y * width + x] shr 8) and 255)
        val mean = values.average()
        return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
    }

    @Test fun mergingShiftedFramesCutsNoise() {
        val single = develop(listOf(frame(1)))
        val merged = develop(listOf(frame(1), frame(2, 4, -2), frame(3, -6, 4), frame(4, 2, 6), frame(5, -4, -4), frame(6, 8, 2)))
        assertTrue("${grain(merged)} vs ${grain(single)}", grain(merged) < grain(single) * 0.65)
    }

    @Test fun greyStaysGreyAndShadowsAreLifted() {
        val image = develop(List(4) { frame(1, noisy = false) })
        val pixel = image[200 * width + 40]
        val r = (pixel shr 16) and 255
        val g = (pixel shr 8) and 255
        val b = pixel and 255
        assertTrue(abs(r - g) <= 2 && abs(b - g) <= 2)
        // Linear 0.05 would display near 63 without any lift.
        assertTrue("$g", g > 70)
    }

    @Test fun zoomCropsAroundTheCentreOnWholeColourBlocks() {
        val crop = HdrPipeline.centerCrop(info(), 2f)
        assertEquals(160, crop.width)
        assertEquals(120, crop.height)
        assertEquals(0, crop.x % 2)
        assertEquals(0, crop.y % 2)
    }
}
