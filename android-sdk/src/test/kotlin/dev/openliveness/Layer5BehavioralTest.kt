package dev.openliveness

import dev.openliveness.layers.FaceLandmark
import dev.openliveness.layers.FaceLandmarks
import dev.openliveness.layers.Layer5Behavioral
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Phase 4 Step 1 — Layer 5 behavioral biometrics unit tests. Mirrors the
 * Python reference in docs/Spec.md §1480-1530.
 */
class Layer5BehavioralTest {

    // Canonical neutral positions for every landmark Layer 5 reads.
    // Mirrors `_CANONICAL_LANDMARKS` in `generate_golden_fixtures.py`
    // and `_CANONICAL_LANDMARKS` in `test_layer5_behavioral.py`.
    private val canonical: Map<Int, Pair<Float, Float>> = mapOf(
        1   to Pair(0.50f, 0.45f),
        6   to Pair(0.50f, 0.40f), 8 to Pair(0.50f, 0.42f), 9 to Pair(0.50f, 0.44f),
        10  to Pair(0.50f, 0.30f),
        13  to Pair(0.50f, 0.60f), 14 to Pair(0.50f, 0.62f),
        33  to Pair(0.35f, 0.50f), 133 to Pair(0.45f, 0.50f),
        263 to Pair(0.65f, 0.50f), 362 to Pair(0.55f, 0.50f),
        61  to Pair(0.40f, 0.65f), 291 to Pair(0.60f, 0.65f),
        152 to Pair(0.50f, 0.80f),
        234 to Pair(0.25f, 0.50f), 454 to Pair(0.75f, 0.50f),
        468 to Pair(0.40f, 0.50f), 469 to Pair(0.41f, 0.50f),
        470 to Pair(0.40f, 0.51f), 471 to Pair(0.39f, 0.50f), 472 to Pair(0.40f, 0.49f),
        473 to Pair(0.60f, 0.50f),
    )

    // Builds a 478-point landmark array seeded with the canonical layout.
    // Override noseBridge, irisLeft, and leftEyeCorners to inject per-
    // frame motion for the gesture-under-test.
    private fun landmarksWith(
        noseBridge: FloatArray = floatArrayOf(
            canonical[6]!!.first,  canonical[6]!!.second,
            canonical[8]!!.first,  canonical[8]!!.second,
            canonical[9]!!.first,  canonical[9]!!.second,
            canonical[10]!!.first, canonical[10]!!.second,
        ),
        irisLeft: FloatArray = floatArrayOf(
            canonical[468]!!.first, canonical[468]!!.second,
            canonical[469]!!.first, canonical[469]!!.second,
            canonical[470]!!.first, canonical[470]!!.second,
            canonical[471]!!.first, canonical[471]!!.second,
            canonical[472]!!.first, canonical[472]!!.second,
        ),
        leftEyeCorners: FloatArray = floatArrayOf(
            canonical[33]!!.first,  canonical[33]!!.second,
            canonical[133]!!.first, canonical[133]!!.second,
        ),
    ): FaceLandmarks {
        val pts = MutableList(FaceLandmarks.EXPECTED_COUNT) { FaceLandmark(0f, 0f) }
        for ((idx, xy) in canonical) {
            pts[idx] = FaceLandmark(xy.first, xy.second)
        }
        pts[6]  = FaceLandmark(noseBridge[0], noseBridge[1])
        pts[8]  = FaceLandmark(noseBridge[2], noseBridge[3])
        pts[9]  = FaceLandmark(noseBridge[4], noseBridge[5])
        pts[10] = FaceLandmark(noseBridge[6], noseBridge[7])
        pts[33]  = FaceLandmark(leftEyeCorners[0], leftEyeCorners[1])
        pts[133] = FaceLandmark(leftEyeCorners[2], leftEyeCorners[3])
        for (k in 0 until 5) {
            pts[468 + k] = FaceLandmark(irisLeft[k * 2], irisLeft[k * 2 + 1])
        }
        return FaceLandmarks(pts)
    }

    // Returns a nose-bridge FloatArray with all 4 points translated by
    // (dx, dy) from the canonical neutral layout.
    private fun noseBridgeShifted(dx: Float, dy: Float): FloatArray = floatArrayOf(
        canonical[6]!!.first  + dx, canonical[6]!!.second  + dy,
        canonical[8]!!.first  + dx, canonical[8]!!.second  + dy,
        canonical[9]!!.first  + dx, canonical[9]!!.second  + dy,
        canonical[10]!!.first + dx, canonical[10]!!.second + dy,
    )

    // MARK: - Initial state

    @Test
    fun `initial state is zero score and not detected`() {
        val l = Layer5Behavioral()
        assertEquals(0f, l.behavioralScore, 0f)
        assertFalse(l.microsaccadeDetected)
        assertEquals(0, l.historySizeForTest)
    }

    @Test
    fun `single update does not compute a score`() {
        val l = Layer5Behavioral()
        l.update(landmarksWith())
        assertEquals(0f, l.behavioralScore, 0f)
        assertEquals(1, l.historySizeForTest)
    }

    // MARK: - Score ladder (direct)

    private fun score(meanDisp: Float): Float =
        Layer5Behavioral().scoreForMeanDisplacement(meanDisp)

    @Test
    fun `score ladder still scores natural`() {
        assertEquals(1.0f, score(0f), 0f)
        assertEquals(1.0f, score(0.0004f), 0f)
    }

    @Test
    fun `score ladder mid band scores natural`() {
        // Dec 2026 variance-gate deletion: mid-band displacement routes
        // to NATURAL uniformly. The gate used to split this range into
        // SUSPICIOUS/NATURAL based on per-landmark motion variance, but
        // live variance crept up to 7.76e-5 (Dec 2026 on-device sessions
        // 8 + 9) and started overlapping the photo-min of 5.57e-5 —
        // gate stopped discriminating. Photo-attack detection is now
        // L2/L3/L4's job.
        assertEquals(1.0f, score(0.0007f), 0f)
        assertEquals(1.0f, score(0.0015f), 0f)
        assertEquals(1.0f, score(0.005f), 0f)
        assertEquals(1.0f, score(0.0099f), 0f)
    }

    @Test
    fun `score ladder excessive displacement scores excessive`() {
        assertEquals(0.6f, score(0.0101f), 0f)
        assertEquals(0.6f, score(1.0f), 0f)
    }

    // MARK: - End-to-end score

    @Test
    fun `still subject yields natural score`() {
        val l = Layer5Behavioral()
        repeat(5) { l.update(landmarksWith()) }
        assertEquals(1.0f, l.behavioralScore, 1e-6f)
    }

    @Test
    fun `natural motion yields natural score`() {
        // 0.004 alternating gives per-frame delta ≈ 0.008 — safely below
        // the 0.010 DISPLACEMENT_NATURAL_UPPER threshold with FP headroom.
        val l = Layer5Behavioral()
        for (i in 0 until 60) {
            val dx = 0.004f * (if (i % 2 == 0) 1f else -1f)
            l.update(landmarksWith(noseBridge = noseBridgeShifted(dx, 0f)))
        }
        assertEquals(1.0f, l.behavioralScore, 1e-6f)
    }

    @Test
    fun `excessive movement yields excessive score`() {
        // Alternate with a 0.02 shift → displacement > 0.015 → score 0.6.
        val l = Layer5Behavioral()
        val a = landmarksWith(noseBridge = noseBridgeShifted(0f, 0f))
        val b = landmarksWith(noseBridge = noseBridgeShifted(0.02f, 0f))
        for (i in 0 until 10) {
            l.update(if (i % 2 == 0) a else b)
        }
        assertEquals(0.6f, l.behavioralScore, 1e-6f)
    }

    @Test
    fun `slightly still live user in old borderline band scores natural`() {
        // Dec 2026 regression: a live user with per-pair displacement in
        // the old BORDERLINE band (0.0005..0.001) must route to NATURAL.
        // Previously scored 0.5 and false-rejected on-device sessions
        // 4 + 6.
        val l = Layer5Behavioral()
        for (i in 0 until 60) {
            val dx = if (i % 2 == 0) 0f else 0.0007f
            l.update(landmarksWith(noseBridge = noseBridgeShifted(dx, 0f)))
        }
        assertEquals(1.0f, l.behavioralScore, 1e-6f)
    }

    // MARK: - Microsaccade

    @Test
    fun `microsaccade not detected on static iris`() {
        val l = Layer5Behavioral()
        repeat(30) { l.update(landmarksWith()) }
        assertFalse(l.microsaccadeDetected)
    }

    @Test
    fun `microsaccade not detected on isolated spike`() {
        val l = Layer5Behavioral()
        val still = landmarksWith()
        val jumped = landmarksWith(
            irisLeft = floatArrayOf(
                0.50f, 0.50f, 0.51f, 0.50f, 0.50f, 0.51f, 0.49f, 0.50f, 0.50f, 0.49f,
            ),
        )
        l.update(still)
        l.update(jumped)
        l.update(still)
        l.update(still)
        assertFalse(l.microsaccadeDetected)
    }

    @Test
    fun `microsaccade detected on five consecutive high-velocity frames`() {
        // MIN_PAIR_COUNT=4 → need 5 adjacent over-threshold velocities
        // → 6 iris positions with 5 high-velocity transitions between
        // them. Eye corners stay at canonical, so iris − eye_midpoint
        // tracks iris translation 1:1.
        val l = Layer5Behavioral()
        val positions = listOf(
            floatArrayOf(0.40f, 0.50f, 0.41f, 0.50f, 0.40f, 0.51f, 0.39f, 0.50f, 0.40f, 0.49f),
            floatArrayOf(0.42f, 0.50f, 0.43f, 0.50f, 0.42f, 0.51f, 0.41f, 0.50f, 0.42f, 0.49f),
            floatArrayOf(0.44f, 0.50f, 0.45f, 0.50f, 0.44f, 0.51f, 0.43f, 0.50f, 0.44f, 0.49f),
            floatArrayOf(0.46f, 0.50f, 0.47f, 0.50f, 0.46f, 0.51f, 0.45f, 0.50f, 0.46f, 0.49f),
            floatArrayOf(0.48f, 0.50f, 0.49f, 0.50f, 0.48f, 0.51f, 0.47f, 0.50f, 0.48f, 0.49f),
            floatArrayOf(0.50f, 0.50f, 0.51f, 0.50f, 0.50f, 0.51f, 0.49f, 0.50f, 0.50f, 0.49f),
        )
        for (iris in positions) {
            l.update(landmarksWith(irisLeft = iris))
        }
        assertTrue(l.microsaccadeDetected)
    }

    @Test
    fun `microsaccade not detected when face translates rigidly`() {
        // Photo-attack regression (Dec 2026 switch to iris − eye_midpoint
        // denominator): when iris AND eye corners translate together
        // under rigid 2D hand motion of a printed photo, `iris −
        // eye_midpoint` is affine-invariant and the detector must stay
        // false even when the absolute iris velocity is many × the
        // threshold.
        val l = Layer5Behavioral()
        val bigJump = Layer5Behavioral.MICROSACCADE_VELOCITY_THRESHOLD * 5f
        for (i in 0 until 6) {
            val shift = bigJump * i
            l.update(
                landmarksWith(
                    noseBridge = noseBridgeShifted(shift, 0f),
                    leftEyeCorners = floatArrayOf(
                        canonical[33]!!.first  + shift, canonical[33]!!.second,
                        canonical[133]!!.first + shift, canonical[133]!!.second,
                    ),
                    irisLeft = floatArrayOf(
                        0.40f + shift, 0.50f,
                        0.41f + shift, 0.50f,
                        0.40f + shift, 0.51f,
                        0.39f + shift, 0.50f,
                        0.40f + shift, 0.49f,
                    ),
                )
            )
        }
        assertFalse(l.microsaccadeDetected)
    }

    @Test
    fun `microsaccade latches true after detection`() {
        val l = Layer5Behavioral()
        val positions = listOf(
            floatArrayOf(0.40f, 0.50f, 0.41f, 0.50f, 0.40f, 0.51f, 0.39f, 0.50f, 0.40f, 0.49f),
            floatArrayOf(0.42f, 0.50f, 0.43f, 0.50f, 0.42f, 0.51f, 0.41f, 0.50f, 0.42f, 0.49f),
            floatArrayOf(0.44f, 0.50f, 0.45f, 0.50f, 0.44f, 0.51f, 0.43f, 0.50f, 0.44f, 0.49f),
            floatArrayOf(0.46f, 0.50f, 0.47f, 0.50f, 0.46f, 0.51f, 0.45f, 0.50f, 0.46f, 0.49f),
            floatArrayOf(0.48f, 0.50f, 0.49f, 0.50f, 0.48f, 0.51f, 0.47f, 0.50f, 0.48f, 0.49f),
            floatArrayOf(0.50f, 0.50f, 0.51f, 0.50f, 0.50f, 0.51f, 0.49f, 0.50f, 0.50f, 0.49f),
        )
        for (iris in positions) l.update(landmarksWith(irisLeft = iris))
        assertTrue(l.microsaccadeDetected)
        repeat(50) { l.update(landmarksWith()) }
        assertTrue(l.microsaccadeDetected)
    }

    // MARK: - Window invariant

    @Test
    fun `nose bridge history caps at window size`() {
        val l = Layer5Behavioral()
        repeat(500) { l.update(landmarksWith()) }
        assertEquals(Layer5Behavioral.MICRO_MOVEMENT_WINDOW_FRAMES, l.historySizeForTest)
    }

    // MARK: - Reset

    @Test
    fun `reset clears all state`() {
        val l = Layer5Behavioral()
        val positions = listOf(
            floatArrayOf(0.40f, 0.50f, 0.41f, 0.50f, 0.40f, 0.51f, 0.39f, 0.50f, 0.40f, 0.49f),
            floatArrayOf(0.42f, 0.50f, 0.43f, 0.50f, 0.42f, 0.51f, 0.41f, 0.50f, 0.42f, 0.49f),
            floatArrayOf(0.44f, 0.50f, 0.45f, 0.50f, 0.44f, 0.51f, 0.43f, 0.50f, 0.44f, 0.49f),
            floatArrayOf(0.46f, 0.50f, 0.47f, 0.50f, 0.46f, 0.51f, 0.45f, 0.50f, 0.46f, 0.49f),
            floatArrayOf(0.48f, 0.50f, 0.49f, 0.50f, 0.48f, 0.51f, 0.47f, 0.50f, 0.48f, 0.49f),
            floatArrayOf(0.50f, 0.50f, 0.51f, 0.50f, 0.50f, 0.51f, 0.49f, 0.50f, 0.50f, 0.49f),
        )
        for (iris in positions) l.update(landmarksWith(irisLeft = iris))
        assertTrue(l.microsaccadeDetected)
        assertTrue(l.historySizeForTest > 0)

        l.reset()
        assertEquals(0f, l.behavioralScore, 0f)
        assertFalse(l.microsaccadeDetected)
        assertEquals(0, l.historySizeForTest)

        repeat(5) { l.update(landmarksWith()) }
        assertEquals(1.0f, l.behavioralScore, 1e-6f)
    }
}
