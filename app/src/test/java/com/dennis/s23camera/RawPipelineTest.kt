package com.dennis.s23camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.sqrt

/** Desktop checks for the Hi-Q maths (RawPipeline is plain Kotlin). */
class RawPipelineTest {

    @Test
    fun channelOrderMatchesColourAtEveryPosition() {
        // Android's channel order is [R, G_even, G_odd, B].
        val channelColour = intArrayOf(0, 1, 1, 2)
        for (cfa in 0..3) {
            val colour = RawPipeline.colourAt(cfa)
            val channel = RawPipeline.channelAt(cfa)
            for (p in 0 until 4) {
                assertEquals("cfa $cfa position $p", colour[p], channelColour[channel[p]])
            }
            assertEquals("each channel used once", 4, channel.toSet().size)
        }
    }

    @Test
    fun centredCropKeepsTheBayerPhase() {
        val w = 40
        val h = 30
        val src = ShortArray(w * h) { i -> (((i / w) and 1) * 2 + ((i % w) and 1)).toShort() }
        for (crop in listOf(38 to 28, 21 to 15, 10 to 8, 2 to 2)) {
            val out = RawPipeline.cropBayerCentered(src, w, h, crop.first, crop.second)
            val cw = crop.first and 1.inv()
            val ch = crop.second and 1.inv()
            assertEquals(cw * ch, out.size)
            for (y in 0 until ch) for (x in 0 until cw) {
                assertEquals("phase at $x,$y", ((y and 1) * 2 + (x and 1)).toShort(), out[y * cw + x])
            }
        }
    }

    @Test
    fun cropOriginMatchesTheCropItself() {
        val w = 4000
        val h = 3000
        val src = ShortArray(w * h) { i -> ((i % w) / 2).toShort() }   // value = x / 2
        val cw = RawPipeline.evenClamp(w * 10 / 25, w)
        val out = RawPipeline.cropBayerCentered(src, w, h, cw, h)
        assertEquals((RawPipeline.cropOrigin(w, cw) / 2).toShort(), out[0])
    }

    @Test
    fun evenClampStaysEvenAndInRange() {
        assertEquals(2, RawPipeline.evenClamp(1, 100))
        assertEquals(10, RawPipeline.evenClamp(11, 100))
        assertEquals(100, RawPipeline.evenClamp(250, 101))
        assertEquals(0, RawPipeline.evenClamp(37, 4000) % 2)
    }

    @Test
    fun shadingCropIsUnchangedWithoutZoom() {
        val s = gradientShading(17, 13)
        assertTrue(RawPipeline.cropShading(s, 4000, 3000, 4000, 3000) === s)
    }

    @Test
    fun shadingCropCoversOnlyTheCentre() {
        // Gain rises from 1.0 at the centre to 2.0 at the frame edge (left/right).
        val s = gradientShading(17, 13)
        val full = 4000
        val crop = RawPipeline.evenClamp(full / 2, full)
        val c = RawPipeline.cropShading(s, full, 3000, crop, 3000)
        // The crop's edge sits halfway out: gain about 1.5, not 2.0 (and not 1.0).
        val edge = c.gains[(6 * c.cols + 0) * 4]
        val centre = c.gains[(6 * c.cols + 8) * 4]
        assertEquals(1.5f, edge, 0.02f)
        assertEquals(1.0f, centre, 0.02f)
        // Every grid point stays inside the full map's range.
        assertTrue(c.gains.all { it in 0.999f..2.001f })
    }

    @Test
    fun upscaleKeepsFlatColourAndSize() {
        val src = IntArray(20 * 10) { 0xFF336699.toInt() }
        val out = RawPipeline.upscale(src, 20, 10, 80, 40, null)
        assertEquals(80 * 40, out.size)
        assertTrue(out.all { it == 0xFF336699.toInt() })
    }

    @Test
    fun neutralGreyDevelopsNeutral() {
        val w = 64
        val h = 48
        val p = params(w, h)
        val raw = FloatArray(w * h) { 64f + 0.18f * (1023f - 64f) }
        val px = RawPipeline.develop(raw, p, null)
        for (c in px) {
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            assertTrue("neutral: $r $g $b", abs(r - g) <= 1 && abs(g - b) <= 1)
            assertTrue("mid-grey, not black or white: $g", g in 60..230)
        }
    }

    @Test
    fun burstMergeFindsTheShiftAndLowersNoise() {
        val w = 256
        val h = 192
        val p = params(w, h)
        val rnd = Random(7)
        val sw = w + 40
        val scene = blobScene(sw, h + 40, rnd)
        fun frame(dx: Int, dy: Int): ShortArray = ShortArray(w * h) { i ->
            val x = i % w + 20 + dx
            val y = i / w + 20 + dy
            (scene[y * sw + x] + 12f * rnd.nextGaussian().toFloat()).toInt().coerceIn(0, 1023).toShort()
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val m = RawPipeline.BurstMerger(p, pool)
            val ref = frame(0, 0)
            m.addReference(ref)
            // This frame sees the scene 4 px further right and 2 px further
            // down, so its match for reference quad q sits at q - (2, 1).
            m.addFrame(frame(4, 2))
            m.addFrame(frame(0, 0))
            m.addFrame(frame(0, 0))
            assertEquals(-2 to -1, m.shifts[0])
            assertTrue("most of the shifted frame merged: ${m.mergedFraction[0]}", m.mergedFraction[0] > 0.8f)

            val merged = m.result()
            var errMerged = 0.0
            var errSingle = 0.0
            var n = 0
            for (y in 20 until h - 20) for (x in 20 until w - 20) {
                val truth = scene[(y + 20) * sw + x + 20]
                errMerged += (merged[y * w + x] - truth).let { it * it }
                errSingle += (ref[y * w + x] - truth).let { it * it }
                n++
            }
            val ratio = sqrt(errMerged / n) / sqrt(errSingle / n)
            assertTrue("merged noise should drop well below one frame's: $ratio", ratio < 0.75)
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun aBrightnessChangeBetweenFramesIsRejected() {
        // Why Hi-Q locks exposure for the burst: a frame a few percent brighter
        // than the reference no longer matches it and is (mostly) not merged.
        val w = 128
        val h = 96
        // With the sensor's noise profile, as on the phone: 4 DN of read
        // noise per pixel, i.e. variance (4 / 959)^2 per channel, summed over 4.
        val perChannel = (4f / 959f) * (4f / 959f)
        val p = RawPipeline.Params(
            w, h, RawPipeline.CFA_RGGB,
            black = floatArrayOf(64f, 64f, 64f, 64f),
            white = 1023f,
            wbGain = floatArrayOf(1f, 1f, 1f, 1f),
            ccm = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            noiseS = 1e-7f,
            noiseO = 4f * perChannel
        )
        val rnd = Random(3)
        val scene = blobScene(w, h, rnd)
        fun frame(gain: Float) = ShortArray(w * h) { i ->
            (64f + (scene[i] - 64f) * gain + 4f * rnd.nextGaussian().toFloat()).toInt().coerceIn(0, 1023).toShort()
        }
        val m = RawPipeline.BurstMerger(p, null)
        m.addReference(frame(1f))
        m.addFrame(frame(1f))
        m.addFrame(frame(1.08f))
        assertTrue("same exposure merges: ${m.mergedFraction[0]}", m.mergedFraction[0] > 0.8f)
        assertTrue("8% brighter is rejected: ${m.mergedFraction[1]}", m.mergedFraction[1] < 0.3f)
    }

    @Test
    fun colourMatrixChecks() {
        assertTrue(RawPipeline.isPlausibleCcm(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)))
        assertFalse(RawPipeline.isPlausibleCcm(floatArrayOf(3f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)))
        assertFalse(RawPipeline.isPlausibleCcm(FloatArray(9) { Float.NaN }))
        // sRGB's own D50 forward matrix comes back as (almost) the identity.
        val srgbToXyzD50 = floatArrayOf(
            0.4360747f, 0.3850649f, 0.1430804f,
            0.2225045f, 0.7168786f, 0.0606169f,
            0.0139322f, 0.0971045f, 0.7141733f
        )
        val ccm = RawPipeline.ccmFromForwardMatrix(srgbToXyzD50)
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        assertArrayEquals(identity, ccm, 0.01f)
    }

    /**
     * A non-repeating textured scene (smoothed random blobs), so alignment has
     * one clear answer (stripes, checks and plain gradients all repeat or
     * slide along themselves).
     */
    private fun blobScene(sw: Int, sh: Int, rnd: Random): FloatArray {
        val cw = sw / 8 + 2
        val coarse = FloatArray(cw * (sh / 8 + 2)) { rnd.nextFloat() }
        return FloatArray(sw * sh) { i ->
            val fx = (i % sw) / 8f
            val fy = (i / sw) / 8f
            val x0 = fx.toInt()
            val y0 = fy.toInt()
            val tx = fx - x0
            val ty = fy - y0
            val a = coarse[y0 * cw + x0] + (coarse[y0 * cw + x0 + 1] - coarse[y0 * cw + x0]) * tx
            val b = coarse[(y0 + 1) * cw + x0] + (coarse[(y0 + 1) * cw + x0 + 1] - coarse[(y0 + 1) * cw + x0]) * tx
            200f + 500f * (a + (b - a) * ty)
        }
    }

    private fun params(w: Int, h: Int) = RawPipeline.Params(
        w, h, RawPipeline.CFA_RGGB,
        black = floatArrayOf(64f, 64f, 64f, 64f),
        white = 1023f,
        wbGain = floatArrayOf(1f, 1f, 1f, 1f),
        ccm = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    )

    /** Gain 1.0 down the centre column, rising linearly to 2.0 at the left and right edges. */
    private fun gradientShading(cols: Int, rows: Int): RawPipeline.Shading {
        val g = FloatArray(cols * rows * 4)
        for (r in 0 until rows) for (c in 0 until cols) for (p in 0 until 4) {
            val fromCentre = abs(c - (cols - 1) / 2f) / ((cols - 1) / 2f)
            g[(r * cols + c) * 4 + p] = 1f + fromCentre
        }
        return RawPipeline.Shading(cols, rows, g)
    }
}
