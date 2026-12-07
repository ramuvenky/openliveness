package dev.openliveness

import dev.openliveness.layers.FaceCropExtractor
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/**
 * Covers [FaceCropExtractor.rotateGrayCrop] — the post-crop upright
 * rotation step L4 needs so LBP sees a face in the same orientation
 * MSU-MFSD trained against. Geometry is pure int-indexing, so a tiny
 * 3×3 trace is enough to pin all four CameraX rotation values; the
 * actual 80×80 production buffer uses the same formula.
 *
 * (The crop-extraction half of this file is exercised at the pipeline
 * level by the on-device sample + the layer4 analyze log check; the
 * bilinear resample doesn't need unit coverage because any regression
 * there changes LBP mean/std visibly in the next session log.)
 */
class FaceCropExtractorTest {

    // A B C     [0, 1, 2]
    // D E F  =  [3, 4, 5]
    // G H I     [6, 7, 8]
    private val trace3x3 = floatArrayOf(
        1f, 2f, 3f,
        4f, 5f, 6f,
        7f, 8f, 9f,
    )

    @Test
    fun `rotation 0 returns input unchanged`() {
        // Identity branch must return the input array itself (not a copy)
        // — avoids a per-frame 6400-float allocation on non-portrait
        // sensors where no rotation is needed.
        val out = FaceCropExtractor.rotateGrayCrop(trace3x3, 3, 0)
        assertSame(trace3x3, out)
    }

    @Test
    fun `rotation 90 is 90 degrees clockwise visually`() {
        // Original     Rotated 90° CW
        // A B C        G D A
        // D E F   →    H E B
        // G H I        I F C
        val expected = floatArrayOf(
            7f, 4f, 1f,
            8f, 5f, 2f,
            9f, 6f, 3f,
        )
        val out = FaceCropExtractor.rotateGrayCrop(trace3x3, 3, 90)
        assertArrayEquals(expected, out)
    }

    @Test
    fun `rotation 180 flips both axes`() {
        // Original     Rotated 180°
        // A B C        I H G
        // D E F   →    F E D
        // G H I        C B A
        val expected = floatArrayOf(
            9f, 8f, 7f,
            6f, 5f, 4f,
            3f, 2f, 1f,
        )
        val out = FaceCropExtractor.rotateGrayCrop(trace3x3, 3, 180)
        assertArrayEquals(expected, out)
    }

    @Test
    fun `rotation 270 is 90 degrees counter-clockwise visually`() {
        // This is the production path on the test phone (sensor rot 270).
        // Original     Rotated 270° (= 90° CCW)
        // A B C        C F I
        // D E F   →    B E H
        // G H I        A D G
        val expected = floatArrayOf(
            3f, 6f, 9f,
            2f, 5f, 8f,
            1f, 4f, 7f,
        )
        val out = FaceCropExtractor.rotateGrayCrop(trace3x3, 3, 270)
        assertArrayEquals(expected, out)
    }

    @Test
    fun `rotation 90 then 270 is identity`() {
        // Round-trip guards against sign-flip typos: swapping the 90°
        // and 270° index formulas would silently give an upside-down
        // crop on 90°-sensor hardware.
        val once = FaceCropExtractor.rotateGrayCrop(trace3x3, 3, 90)!!
        val twice = FaceCropExtractor.rotateGrayCrop(once, 3, 270)!!
        assertArrayEquals(trace3x3, twice)
    }

    @Test
    fun `invalid rotation returns null`() {
        // 45°, 360°, -90° aren't CameraX outputs; return null and let
        // the caller skip the frame rather than silently un-rotate.
        assertNull(FaceCropExtractor.rotateGrayCrop(trace3x3, 3, 45))
        assertNull(FaceCropExtractor.rotateGrayCrop(trace3x3, 3, 360))
        assertNull(FaceCropExtractor.rotateGrayCrop(trace3x3, 3, -90))
    }

    @Test
    fun `degenerate size returns null`() {
        assertNull(FaceCropExtractor.rotateGrayCrop(trace3x3, 0, 90))
        assertNull(FaceCropExtractor.rotateGrayCrop(FloatArray(4), 3, 90))
    }
}
