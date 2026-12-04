package dev.openliveness

import dev.openliveness.layers.BlinkDetector
import dev.openliveness.layers.FaceLandmark
import dev.openliveness.layers.FaceLandmarks
import dev.openliveness.layers.GazeDetector
import dev.openliveness.layers.GazeDirection
import dev.openliveness.layers.IrisGazeDetector
import dev.openliveness.layers.NodDetector
import dev.openliveness.layers.SmileDetector
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Phase 3 Step 1 — gesture-detector unit tests. Mirrors
 * ios-sdk/Tests/Layer2DetectorsTests.swift so a numeric drift between the
 * two platforms (thresholds, frame counts, calibration logic) trips its
 * sibling test rather than divergent server-side scoring.
 */
class Layer2ActiveLivenessTest {

    private fun neutralFace(): MutableList<FaceLandmark> {
        val pts = MutableList(FaceLandmarks.EXPECTED_COUNT) { FaceLandmark(0f, 0f) }
        pts[1]   = FaceLandmark(0.50f, 0.50f) // nose tip
        pts[10]  = FaceLandmark(0.50f, 0.20f) // forehead
        pts[33]  = FaceLandmark(0.40f, 0.50f) // left eye outer
        pts[61]  = FaceLandmark(0.40f, 0.60f) // left mouth corner
        pts[133] = FaceLandmark(0.50f, 0.50f) // right eye outer (eye_width = 0.10)
        pts[145] = FaceLandmark(0.45f, 0.50f) // right eye lower lid
        pts[152] = FaceLandmark(0.50f, 0.80f) // chin
        pts[159] = FaceLandmark(0.45f, 0.45f) // right eye upper lid (EAR = 0.5, open)
        pts[234] = FaceLandmark(0.30f, 0.50f) // face left anchor
        pts[291] = FaceLandmark(0.60f, 0.60f) // right mouth corner (mouth_width = 0.20)
        pts[454] = FaceLandmark(0.70f, 0.50f) // face right anchor (face_width = 0.40)
        return pts
    }

    private fun lm(pts: List<FaceLandmark>): FaceLandmarks = FaceLandmarks(pts)

    // MARK: - Model

    @Test
    fun `FaceLandmarks accepts exactly 478 points`() {
        val f = lm(neutralFace())
        assertEquals(478, f.points.size)
        assertEquals(0.50f, f[1].x)
    }

    @Test
    fun `FaceLandmarks rejects wrong count`() {
        val bad = List(477) { FaceLandmark(0f, 0f) }
        var threw = false
        try { FaceLandmarks(bad) } catch (_: IllegalArgumentException) { threw = true }
        assertTrue(threw, "FaceLandmarks must reject count != 478 so an upstream FaceMesh-config regression is loud, not silent")
    }

    // R-1 safe factory — a face-not-detected tick (0 points) must return
    // null so an adapter can simply drop the frame instead of unwinding
    // the capture pipeline with an exception.
    @Test
    fun `FaceLandmarks tryFrom returns null for empty or partial input`() {
        assertEquals(null, FaceLandmarks.tryFrom(emptyList()))
        assertEquals(null, FaceLandmarks.tryFrom(List(100) { FaceLandmark(0f, 0f) }))
        val ok = FaceLandmarks.tryFrom(neutralFace())
        assertTrue(ok != null, "exact-count input must build successfully")
    }

    // MARK: - Blink

    // Helper: drive the detector through its stability pre-gate + 10-frame
    // calibration window with open-eye frames, so subsequent asserts
    // exercise the fire path on calibrated baselines instead of returning
    // early from the pre-gate or calibration branches. Fixture
    // neutralFace() yields EAR = 0.5, so the baseline settles at 0.5 →
    // closedAt=0.375, openAt=0.475.
    //
    // Frame budget: the first STABILITY_WINDOW_FRAMES-1 frames fill the
    // stability buffer without starting calibration. On the STABILITY_
    // WINDOW_FRAMES-th frame the pre-gate opens AND that sample becomes
    // the first calibration sample, so total = (STABILITY_WINDOW_FRAMES
    // - 1) + CALIBRATION_FRAMES.
    private fun warmupBlink(d: BlinkDetector) {
        val total = BlinkDetector.STABILITY_WINDOW_FRAMES - 1 + BlinkDetector.CALIBRATION_FRAMES
        repeat(total) { assertFalse(d.update(lm(neutralFace()))) }
    }

    @Test
    fun `blink fires on close then reopen`() {
        val d = BlinkDetector()
        warmupBlink(d)
        val closed = neutralFace().also { it[159] = FaceLandmark(0.45f, 0.49f) }
        repeat(2) { assertFalse(d.update(lm(closed))) }
        assertTrue(d.update(lm(neutralFace())))
    }

    @Test
    fun `blink does not fire without reopen`() {
        // Static closed-eye photo — reopen gate blocks the replay attack.
        // Warmup on OPEN frames first so the baseline reflects the real
        // open-eye EAR; otherwise the detector would calibrate against
        // the attack photo (see the poisoned-calibration test below).
        val d = BlinkDetector()
        warmupBlink(d)
        val closed = neutralFace().also { it[159] = FaceLandmark(0.45f, 0.49f) }
        repeat(10) { assertFalse(d.update(lm(closed))) }
    }

    // M-9 — a sustained closed-eye photo that fills the entire
    // calibration window must not fire. Baseline settles at the closed-
    // eye EAR (~0.1), so closedAt≈0.075 and openAt≈0.095; subsequent
    // frames at 0.1 are above closedAt so never latch, and the reopen
    // gate never arms. Same invariant as `does not fire without reopen`
    // but exercises the calibration-poisoning path explicitly.
    @Test
    fun `blink does not fire when calibration is poisoned by a closed-eye photo`() {
        val d = BlinkDetector()
        val closed = neutralFace().also { it[159] = FaceLandmark(0.45f, 0.49f) }
        repeat(20) { assertFalse(d.update(lm(closed))) }
    }

    // R-2 presentation-attack guard — a sustained closed-eye photo
    // briefly nudged off-camera (eye_width == 0 → face lost) must NOT
    // fire on reacquisition. Without the latch reset, the hostile path
    // would have been: closed, closed, LOST, open → fire. We lock the
    // reset here so a regression that drops the reset re-opens the
    // trivially-exploitable path.
    @Test
    fun `blink does not fire after face-loss gap followed by open eye`() {
        val d = BlinkDetector()
        warmupBlink(d)
        val closed = neutralFace().also { it[159] = FaceLandmark(0.45f, 0.49f) }
        // Latch arms (closed for ≥2 frames).
        assertFalse(d.update(lm(closed)))
        assertFalse(d.update(lm(closed)))
        // Face-tracking loss — zero eye width simulates camera off-face.
        val lost = neutralFace().also {
            it[33]  = FaceLandmark(0.50f, 0.50f)
            it[133] = FaceLandmark(0.50f, 0.50f)
        }
        assertFalse(d.update(lm(lost)))
        // Reacquisition on an open eye: must NOT fire because the latch
        // reset when the face was lost. A real blink needs a fresh
        // closed→open transition after reacquisition.
        assertFalse(d.update(lm(neutralFace())))
    }

    @Test
    fun `blink ignores single-frame noise`() {
        val d = BlinkDetector()
        warmupBlink(d)
        val dip = neutralFace().also { it[159] = FaceLandmark(0.45f, 0.49f) }
        assertFalse(d.update(lm(dip)))
        assertFalse(d.update(lm(neutralFace())))
        assertFalse(d.update(lm(neutralFace())))
    }

    // M-10 — degenerate (face-lost) frames during the calibration window
    // must not be sampled as baseline. Without the guard the baseline
    // would be poisoned by EAR readings from a zero-width eye. Same
    // shape as SmileDetector's skip-zero-width-calibration test.
    @Test
    fun `blink skips zero-eye-width calibration samples`() {
        val d = BlinkDetector()
        // Pre-gate first: (STABILITY_WINDOW_FRAMES - 1) neutral frames
        // fill the stability buffer; the next neutral frame opens the
        // gate and lands as the first calibration sample. After that,
        // 4 more real neutral frames bring the sample count to 5.
        val warmupToFirstSample = BlinkDetector.STABILITY_WINDOW_FRAMES
        repeat(warmupToFirstSample + 4) { d.update(lm(neutralFace())) }
        val lost = neutralFace().also {
            it[33]  = FaceLandmark(0.50f, 0.50f)
            it[133] = FaceLandmark(0.50f, 0.50f)
        }
        // 5 face-lost frames must not be sampled — the guard is the
        // thing under test. Baseline stays null until 10 real samples
        // accumulate.
        repeat(5) { d.update(lm(lost)) }
        assertEquals(null, d.neutralEar)
        // 5 more real neutral frames finish calibration. Stability gate
        // is bypassed now because neutralSamples is non-empty, but the
        // tracking-loss branch cleared stabilityBuffer — that's fine
        // because subsequent real frames just add to neutralSamples
        // directly.
        repeat(5) { d.update(lm(neutralFace())) }
        assertEquals(0.5f, d.neutralEar!!, 1e-6f)
    }

    // M-11 — baseline uses the UPPER QUARTILE of calibration samples,
    // not the median or mean, so an eager user who blinks during the
    // 10-frame warmup doesn't drag the baseline down and lock themselves
    // out of firing. Median tolerates up to 4 of 10 blink-contaminated
    // samples; upper quartile tolerates up to 7. An on-device log (Dec
    // 2026) showed ~5 contaminated samples out of 10 collapsing the
    // median-baseline thresholds to unreachable values.
    //
    // Scenario: 7 open-eye calibration frames (EAR=0.5) + 3 eager-blink
    // frames (EAR=0.1). Both median and 75th percentile recover 0.5
    // here — this case is the "median also works" baseline sanity check.
    @Test
    fun `blink calibration ignores minority blink outliers`() {
        val d = BlinkDetector()
        // Pre-gate consumes (STABILITY_WINDOW_FRAMES - 1) open-eye frames
        // before the first calibration sample lands. Then 7 open +
        // 3 closed = 10 calibration samples.
        repeat(BlinkDetector.STABILITY_WINDOW_FRAMES - 1) { d.update(lm(neutralFace())) }
        // 7 open-eye calibration frames (EAR 0.5).
        repeat(7) { d.update(lm(neutralFace())) }
        // 3 eager-blink calibration frames (EAR 0.1).
        val closed = neutralFace().also { it[159] = FaceLandmark(0.45f, 0.49f) }
        repeat(3) { d.update(lm(closed)) }
        assertEquals(0.5f, d.neutralEar!!, 1e-6f)

        // A real blink: dip to EAR=0.2 (below closedAt=0.375; also above
        // mean's would-be closedAt=0.285 so the test still exercises the
        // median-vs-mean baseline assertion).
        val dip = neutralFace().also { it[159] = FaceLandmark(0.45f, 0.48f) } // EAR = 0.02/0.10 = 0.2
        repeat(2) { assertFalse(d.update(lm(dip))) }
        assertTrue(d.update(lm(neutralFace())),
            "blink at 0.4× baseline must fire (would be locked out by mean baseline)")
    }

    // Dec 2026 on-device regression — "blink is hard to pass" was traced
    // to the user blinking part-way through the 0.3 s calibration window,
    // which can contaminate 4-6 of 10 samples. Median flips to a closed-
    // eye value once contamination reaches 5/10 and `closedAt = baseline
    // × 0.75` becomes effectively unreachable. Upper quartile (sorted[7]
    // for n=10) only flips when 8+ of 10 are contaminated, which would
    // imply the user's eyes were simply closed through the whole warmup.
    //
    // Scenario: 4 open-eye calibration frames (EAR=0.5) + 6 eager-blink
    // frames (EAR=0.1).
    //   median baseline       = (0.1 + 0.1) / 2 = 0.1 → closedAt=0.075 (unreachable)
    //   upper-quartile (idx 7) = 0.5           → closedAt=0.375, openAt=0.475
    // The user then produces a real blink. Only the upper-quartile
    // baseline recovers a reachable closed threshold.
    @Test
    fun `blink calibration survives majority-blink-poisoning during warmup`() {
        val d = BlinkDetector()
        val closed = neutralFace().also { it[159] = FaceLandmark(0.45f, 0.49f) } // EAR 0.1
        // Pre-gate consumes (STABILITY_WINDOW_FRAMES - 1) open-eye frames
        // before the first calibration sample lands. Then 4 open +
        // 6 closed = 10 calibration samples (majority-closed warmup).
        repeat(BlinkDetector.STABILITY_WINDOW_FRAMES - 1) { d.update(lm(neutralFace())) }
        repeat(4) { d.update(lm(neutralFace())) }
        repeat(6) { d.update(lm(closed)) }
        assertEquals(0.5f, d.neutralEar!!, 1e-6f)

        // A real blink after calibration: close for 2 frames, then reopen.
        repeat(2) { assertFalse(d.update(lm(closed))) }
        assertTrue(d.update(lm(neutralFace())),
            "majority-blink calibration must still allow a post-warmup blink to fire")
    }

    // Builds a frame whose EAR = targetEar. eye_width = 0.10 (fixed by
    // the canonical face anchors), and EAR = |upperLid.y - lowerLid.y| /
    // eye_width, so upperLid.y = lowerLid.y - targetEar * 0.10 produces
    // the requested EAR exactly.
    private fun frameWithEar(targetEar: Float): MutableList<FaceLandmark> {
        val pts = neutralFace()
        pts[159] = FaceLandmark(0.45f, 0.50f - targetEar * 0.10f)
        return pts
    }

    // Dec 2026 on-device regression (session 12): the upper-quartile fix
    // still fails when every calibration sample is a valid "open" reading
    // but EAR is monotonically climbing — the user blinked just before
    // the prompt and the 10-frame window captured their opening-recovery
    // trajectory (ear 0.184 → 0.270). 75th percentile picked 0.259,
    // giving openAt > 0.246 that the user's steady-state EAR never
    // cleanly cleared. The EAR-stability pre-gate defers the first
    // calibration sample until STABILITY_WINDOW_FRAMES consecutive EARs
    // sit within STABILITY_MAX_DELTA of each other, so a ramping EAR
    // never starts the 10-frame window.
    @Test
    fun `blink calibration defers while EAR is monotonically rising`() {
        val d = BlinkDetector()
        // Session-12 ramp: 9 samples climbing by ~0.01 per frame. No two
        // adjacent samples are within STABILITY_MAX_DELTA=0.01, so the
        // stability window never fills — calibration must not start.
        val rampEars = listOf(0.37f, 0.39f, 0.41f, 0.43f, 0.45f, 0.47f, 0.49f, 0.51f, 0.53f)
        for (ear in rampEars) d.update(lm(frameWithEar(ear)))
        assertEquals(null, d.neutralEar,
            "ramping EAR must not start calibration — baseline would land near the ramp max"
        )
    }

    @Test
    fun `blink calibration starts once EAR stabilizes after a ramp`() {
        val d = BlinkDetector()
        // Ramp first: no calibration sample taken.
        for (ear in listOf(0.37f, 0.39f, 0.41f, 0.43f, 0.45f)) {
            d.update(lm(frameWithEar(ear)))
        }
        assertEquals(null, d.neutralEar)
        // Then STABILITY_WINDOW_FRAMES flat samples → stability gate opens,
        // and the next 10 flat frames complete calibration.
        repeat(BlinkDetector.STABILITY_WINDOW_FRAMES + BlinkDetector.CALIBRATION_FRAMES) {
            d.update(lm(neutralFace()))
        }
        assertEquals(0.5f, d.neutralEar!!, 1e-6f)
    }

    // MARK: - Gaze

    // Helper: pass the quarantine + drive the detector through its
    // 10-frame calibration with neutral frames (offset ≈ 0), so subsequent
    // asserts exercise the fire path on a 0-centered baseline instead of
    // returning early from the calibration or quarantine branches.
    // Mirrors warmupBlink + warmupNod's quarantine prelude.
    private fun warmupGaze(d: GazeDetector) {
        repeat(GazeDetector.QUARANTINE_FRAMES) { assertFalse(d.update(lm(neutralFace()))) }
        repeat(GazeDetector.CALIBRATION_FRAMES) { assertFalse(d.update(lm(neutralFace()))) }
    }

    @Test
    fun `gaze LEFT fires after 3 consecutive frames`() {
        val d = GazeDetector(GazeDirection.LEFT)
        warmupGaze(d)
        val left = neutralFace().also { it[1] = FaceLandmark(0.42f, 0.50f) }
        assertFalse(d.update(lm(left)))
        assertFalse(d.update(lm(left)))
        assertTrue(d.update(lm(left)))
    }

    @Test
    fun `gaze RIGHT fires after 3 consecutive frames`() {
        val d = GazeDetector(GazeDirection.RIGHT)
        warmupGaze(d)
        val right = neutralFace().also { it[1] = FaceLandmark(0.58f, 0.50f) }
        assertFalse(d.update(lm(right)))
        assertFalse(d.update(lm(right)))
        assertTrue(d.update(lm(right)))
    }

    @Test
    fun `gaze LEFT rejects rightward offset`() {
        // Sequencer-bug guard: directional detectors must not cross-fire.
        val d = GazeDetector(GazeDirection.LEFT)
        warmupGaze(d)
        val right = neutralFace().also { it[1] = FaceLandmark(0.58f, 0.50f) }
        repeat(10) { assertFalse(d.update(lm(right))) }
    }

    @Test
    fun `gaze consecutive-frame counter resets on non-matching frame`() {
        val d = GazeDetector(GazeDirection.LEFT)
        warmupGaze(d)
        val left = neutralFace().also { it[1] = FaceLandmark(0.42f, 0.50f) }
        assertFalse(d.update(lm(left)))
        assertFalse(d.update(lm(neutralFace()))) // reset
        assertFalse(d.update(lm(left)))
        assertFalse(d.update(lm(left)))
        assertTrue(d.update(lm(left)))
    }

    // Primary motivation for the calibration refactor: a user whose head
    // rests at a slight natural tilt has a non-zero resting offset — e.g.
    // nose at offset ≈ 0.12 from face center (close to but under the
    // 0.15 threshold). Pre-calibration, a tiny micro-flick that nudged
    // the raw offset to 0.15 for 3 frames would fire — on-device this
    // produced the first-step-accepts-without-motion failure reported in
    // the screen-attack test session. After calibration, "neutral" is
    // the user's actual resting offset, so fire requires a REAL +0.15
    // deviation from their baseline, not a raw-threshold crossing.
    @Test
    fun `gaze does not fire on resting-off-center head with tiny micro-flick`() {
        val d = GazeDetector(GazeDirection.LEFT)
        // User's resting head pose has nose at x=0.455 → offset = -0.1125
        // (close to but inside the 0.15 threshold under the old logic).
        val resting = neutralFace().also { it[1] = FaceLandmark(0.455f, 0.50f) }
        // Burn the quarantine with the same resting pose so neither the
        // quarantine nor the calibration sees anything transient.
        repeat(GazeDetector.QUARANTINE_FRAMES) { assertFalse(d.update(lm(resting))) }
        repeat(GazeDetector.CALIBRATION_FRAMES) { assertFalse(d.update(lm(resting))) }
        // Micro-flick: nose at 0.45 → raw offset = -0.125, delta from
        // the calibrated neutral (-0.1125) = -0.0125 — well under the
        // 0.15 threshold. Must not fire for any number of frames.
        val flick = neutralFace().also { it[1] = FaceLandmark(0.45f, 0.50f) }
        repeat(20) { assertFalse(d.update(lm(flick)),
            "micro-flick at raw offset=-0.125 (delta=-0.0125 from calibrated neutral) must not fire LEFT") }
    }

    // H-4 companion — gaze calibration also uses the MEDIAN of calibration
    // samples so an eager user who starts turning left during the 10-frame
    // warmup can't drag the baseline left and lock themselves out of ever
    // firing a real LEFT turn. Scenario: 7 neutral + 3 early-left frames.
    //   mean baseline = (0 * 7 + -0.2 * 3) / 10 = -0.06
    //   median baseline = 0 (sorted middle value is a neutral sample)
    // A deliberate -0.2 left turn then has delta -0.2 (median) vs -0.14
    // (mean) — only median clears the -0.15 threshold.
    @Test
    fun `gaze calibration uses median that ignores minority outliers`() {
        val d = GazeDetector(GazeDirection.LEFT)
        // Quarantine first — the frames pre-calibration must not contribute
        // samples, otherwise the 7-neutral / 3-early split below shifts.
        repeat(GazeDetector.QUARANTINE_FRAMES) { assertFalse(d.update(lm(neutralFace()))) }
        repeat(7) { assertFalse(d.update(lm(neutralFace()))) }
        val early = neutralFace().also { it[1] = FaceLandmark(0.42f, 0.50f) } // offset = -0.2
        repeat(3) { assertFalse(d.update(lm(early))) }
        assertEquals(0f, d.neutralOffset!!, 1e-6f,
            "median of 7 neutrals + 3 early-lefts must be a neutral (0), not the biased mean -0.06")
        val left = neutralFace().also { it[1] = FaceLandmark(0.42f, 0.50f) } // delta = -0.2 from median 0
        assertFalse(d.update(lm(left)))
        assertFalse(d.update(lm(left)))
        assertTrue(d.update(lm(left)),
            "a deliberate -0.2 left turn must fire under median calibration (locked out under mean)")
    }

    // Degenerate (face-lost) frames must not be sampled as calibration —
    // would inject a 0 nose offset against a zero face center, polluting
    // the baseline and creating a false-fire path when real tracking
    // resumes. Mirrors the same guard in BlinkDetector / SmileDetector.
    @Test
    fun `gaze skips zero-face-width calibration samples`() {
        val d = GazeDetector(GazeDirection.LEFT)
        // Pass quarantine first — don't want these eating calibration slots.
        repeat(GazeDetector.QUARANTINE_FRAMES) { d.update(lm(neutralFace())) }
        repeat(5) { d.update(lm(neutralFace())) }
        val lost = neutralFace().also {
            it[234] = FaceLandmark(0.50f, 0.50f)
            it[454] = FaceLandmark(0.50f, 0.50f) // face_width = 0
        }
        repeat(5) { d.update(lm(lost)) }
        assertEquals(null, d.neutralOffset,
            "face-lost frames must not advance calibration")
        repeat(5) { d.update(lm(neutralFace())) }
        assertEquals(0f, d.neutralOffset!!, 1e-6f)
    }

    // MARK: - Iris Gaze (prototype)

    private fun irisFace(
        leftIrisOffset: Float,
        rightIrisOffset: Float,
        leftEyeOuterX: Float = 0.30f,
        leftEyeInnerX: Float = 0.38f,
        rightEyeInnerX: Float = 0.62f,
        rightEyeOuterX: Float = 0.70f,
        noseX: Float = 0.50f,
        faceLeftX: Float = 0.20f,
        faceRightX: Float = 0.80f,
    ): MutableList<FaceLandmark> {
        val pts = MutableList(FaceLandmarks.EXPECTED_COUNT) { FaceLandmark(0f, 0f) }
        val leftEyeWidth = leftEyeInnerX - leftEyeOuterX
        val rightEyeWidth = rightEyeOuterX - rightEyeInnerX
        val leftEyeCenter = (leftEyeOuterX + leftEyeInnerX) / 2f
        val rightEyeCenter = (rightEyeInnerX + rightEyeOuterX) / 2f
        val leftIrisX = leftEyeCenter + leftIrisOffset * leftEyeWidth
        val rightIrisX = rightEyeCenter + rightIrisOffset * rightEyeWidth
        pts[1]   = FaceLandmark(noseX, 0.50f)
        pts[33]  = FaceLandmark(leftEyeOuterX, 0.35f)
        pts[133] = FaceLandmark(leftEyeInnerX, 0.35f)
        pts[263] = FaceLandmark(rightEyeOuterX, 0.35f)
        pts[362] = FaceLandmark(rightEyeInnerX, 0.35f)
        pts[468] = FaceLandmark(leftIrisX, 0.35f)
        pts[473] = FaceLandmark(rightIrisX, 0.35f)
        pts[234] = FaceLandmark(faceLeftX, 0.50f)
        pts[454] = FaceLandmark(faceRightX, 0.50f)
        return pts
    }

    private fun warmupIrisGaze(
        d: IrisGazeDetector,
        leftNeutral: Float = 0f,
        rightNeutral: Float = 0f,
    ) {
        repeat(IrisGazeDetector.QUARANTINE_FRAMES) {
            assertFalse(d.update(lm(irisFace(leftNeutral, rightNeutral))))
        }
        repeat(IrisGazeDetector.CALIBRATION_FRAMES) {
            assertFalse(d.update(lm(irisFace(leftNeutral, rightNeutral))))
        }
    }

    @Test
    fun `iris gaze LEFT fires after 3 consecutive frames`() {
        val d = IrisGazeDetector(GazeDirection.LEFT)
        warmupIrisGaze(d)
        val frame = irisFace(-0.10f, -0.10f)
        assertFalse(d.update(lm(frame)))
        assertFalse(d.update(lm(frame)))
        assertTrue(d.update(lm(frame)))
    }

    @Test
    fun `iris gaze RIGHT fires after 3 consecutive frames`() {
        val d = IrisGazeDetector(GazeDirection.RIGHT)
        warmupIrisGaze(d)
        val frame = irisFace(0.10f, 0.10f)
        assertFalse(d.update(lm(frame)))
        assertFalse(d.update(lm(frame)))
        assertTrue(d.update(lm(frame)))
    }

    // THE photo-resistance guarantee: when the whole face rigid-body yaws
    // (nose + face anchors shifted together with the eye sockets), the
    // iris-within-socket ratio stays unchanged and the detector MUST NOT
    // fire. A printed photo rotated left changes the nose-vs-face ratio
    // exactly like a real head yaw — but it cannot shift iris within a
    // still socket because the iris is printed, not steerable.
    @Test
    fun `iris gaze does not fire on rigid-body head yaw`() {
        val d = IrisGazeDetector(GazeDirection.LEFT)
        warmupIrisGaze(d)
        val yawed = irisFace(
            leftIrisOffset = 0f,
            rightIrisOffset = 0f,
            leftEyeOuterX = 0.30f - 0.10f,
            leftEyeInnerX = 0.38f - 0.10f,
            rightEyeInnerX = 0.62f - 0.10f,
            rightEyeOuterX = 0.70f - 0.10f,
            noseX = 0.50f - 0.10f,
        )
        repeat(10) { assertFalse(d.update(lm(yawed)),
            "rigid-body yaw must not fire IrisGazeDetector — this is the photo defense") }
    }

    @Test
    fun `iris gaze quarantines first frames without sampling`() {
        val d = IrisGazeDetector(GazeDirection.LEFT)
        repeat(IrisGazeDetector.QUARANTINE_FRAMES) {
            assertFalse(d.update(lm(irisFace(-0.30f, -0.30f))))
        }
        repeat(IrisGazeDetector.CALIBRATION_FRAMES) {
            d.update(lm(irisFace(0f, 0f)))
        }
        assertEquals(0f, d.neutralOffset!!, 1e-6f,
            "quarantined off-neutral frames must not poison the median baseline")
    }

    @Test
    fun `iris gaze calibrates off-center rest pose`() {
        val d = IrisGazeDetector(GazeDirection.LEFT)
        warmupIrisGaze(d, leftNeutral = 0.05f, rightNeutral = 0.05f)
        val flick = irisFace(0.03f, 0.03f)
        repeat(10) { assertFalse(d.update(lm(flick)),
            "sub-threshold delta from calibrated rest must not fire") }
    }

    @Test
    fun `iris gaze socket collapse resets consecutive counter`() {
        val d = IrisGazeDetector(GazeDirection.LEFT)
        warmupIrisGaze(d)
        d.update(lm(irisFace(-0.10f, -0.10f)))
        d.update(lm(irisFace(-0.10f, -0.10f)))
        val collapsed = irisFace(
            leftIrisOffset = 0f,
            rightIrisOffset = 0f,
            leftEyeOuterX = 0.34f,
            leftEyeInnerX = 0.34f,
        )
        assertFalse(d.update(lm(collapsed)))
        assertFalse(d.update(lm(irisFace(-0.10f, -0.10f))),
            "post-collapse frame is 1st of a new run, not the 3rd of the old one")
    }

    // MARK: - Smile

    @Test
    fun `smile requires calibration then fires above threshold`() {
        val d = SmileDetector()
        repeat(SmileDetector.QUARANTINE_FRAMES) { assertFalse(d.update(lm(neutralFace()))) }
        repeat(10) { assertFalse(d.update(lm(neutralFace()))) }
        assertEquals(0.20f, d.neutralMouthWidth!!, 1e-6f)
        val smile = neutralFace().also { it[291] = FaceLandmark(0.65f, 0.60f) }
        repeat(4) { assertFalse(d.update(lm(smile))) }
        assertTrue(d.update(lm(smile)))
    }

    // R-3 calibration-corruption guard — zero-width frames (face lost
    // during the warmup) MUST NOT be sampled into the neutral baseline.
    // Previous behavior would have averaged 0.0 into the mean, dragging
    // the trigger (neutral * 1.2) toward 0 and firing on any normal
    // mouth motion — a false-pass path we want to lock closed.
    @Test
    fun `smile skips zero-width calibration samples`() {
        val d = SmileDetector()
        repeat(SmileDetector.QUARANTINE_FRAMES) { d.update(lm(neutralFace())) }
        // 5 real neutral frames + 5 face-lost frames: calibration still
        // needs 5 more real frames before fire path is live, and the
        // baseline must equal 0.20 (clean), not an average that
        // includes 0.0s.
        repeat(5) { d.update(lm(neutralFace())) }
        val lost = neutralFace().also {
            it[61]  = FaceLandmark(0.50f, 0.50f)
            it[291] = FaceLandmark(0.50f, 0.50f) // mouth_width = 0
        }
        repeat(5) { d.update(lm(lost)) } // dropped — must not advance calibration
        // neutralMouthWidth is still null (only 5 real samples, need 10).
        assertEquals(null, d.neutralMouthWidth)
        repeat(5) { d.update(lm(neutralFace())) }
        assertEquals(0.20f, d.neutralMouthWidth!!, 1e-6f)
    }

    @Test
    fun `smile does not fire below threshold`() {
        val d = SmileDetector()
        repeat(SmileDetector.QUARANTINE_FRAMES) { d.update(lm(neutralFace())) }
        repeat(10) { d.update(lm(neutralFace())) }
        // mouth_width = 0.23, below 0.20 * 1.2 = 0.24.
        val mild = neutralFace().also { it[291] = FaceLandmark(0.63f, 0.60f) }
        repeat(10) { assertFalse(d.update(lm(mild))) }
    }

    // MARK: - Nod

    // H-4 — SmileDetector baseline uses the MEDIAN of calibration samples,
    // not the mean. An eager user who smiles for a minority of the warmup
    // window (e.g., 3 of 10 frames) would drag the mean up and lock
    // themselves out of ever clearing the 1.2× trigger. Median shrugs off
    // minority outliers and stays at the user's real neutral width.
    //
    // Scenario: 7 neutral frames at mouth_width 0.20 + 3 early-smile
    // frames at 0.30 during warmup.
    //   mean baseline   = (0.20*7 + 0.30*3) / 10 = 0.23 → trigger 0.276
    //   median baseline = 0.20                        → trigger 0.240
    // A legitimate 5-frame smile at mouth_width 0.26 clears median
    // (fires), does NOT clear mean (locked out).
    @Test
    fun `smile uses median baseline that ignores minority outliers`() {
        val d = SmileDetector()
        // Pass quarantine first — those three calls are discarded and
        // don't fill a calibration slot.
        repeat(SmileDetector.QUARANTINE_FRAMES) { d.update(lm(neutralFace()), 0.0) }
        // 7 neutral calibration frames.
        repeat(7) { d.update(lm(neutralFace()), 0.0) }
        // 3 early-smile calibration frames (user eager; mouth_width=0.30).
        val early = neutralFace().also { it[291] = FaceLandmark(0.70f, 0.60f) }
        repeat(3) { d.update(lm(early), 0.0) }
        assertEquals(0.20f, d.neutralMouthWidth!!, 1e-6f)

        // A legitimate smile at mouth_width 0.26 (0.20 * 1.3 — above the
        // median trigger of 0.24, below the mean trigger of 0.276).
        val smile = neutralFace().also { it[291] = FaceLandmark(0.66f, 0.60f) }
        repeat(4) { assertFalse(d.update(lm(smile), 0.0)) }
        assertTrue(d.update(lm(smile), 0.0),
            "smile at 1.3× must fire with median baseline (would be locked out by mean)")
    }

    // Helper: pass the quarantine + fill the nod buffer so both the
    // sample-floor and span gates are cleared before a test asserts the
    // fire path. Quarantine frames are discarded by the detector and
    // never reach the buffer; the buffer is then filled with
    // MIN_WARMUP_SAMPLES samples spanning MIN_WARMUP_SPAN_SECONDS.
    // Returns the next timestamp for the caller to continue from.
    private fun warmupNod(d: NodDetector): Double {
        // Pass the quarantine first — these calls are discarded entirely
        // and don't contribute to the buffer, so timestamps are arbitrary.
        repeat(NodDetector.QUARANTINE_FRAMES) {
            d.update(lm(neutralFace()), 0.0)
        }
        var t = 0.0
        repeat(NodDetector.MIN_WARMUP_SAMPLES - 1) {
            d.update(lm(neutralFace()), t)
            t += 0.033
        }
        // Final frame at t = MIN_WARMUP_SPAN_SECONDS + ε so the span
        // requirement is satisfied on the next call.
        d.update(lm(neutralFace()), NodDetector.MIN_WARMUP_SPAN_SECONDS.toDouble() + 0.01)
        return NodDetector.MIN_WARMUP_SPAN_SECONDS.toDouble() + 0.05
    }

    @Test
    fun `nod fires when pitch range exceeds threshold within one second`() {
        val d = NodDetector()
        val t = warmupNod(d)
        val down = neutralFace().also { it[10] = FaceLandmark(0.50f, 0.40f) }
        assertTrue(d.update(lm(down), t))
    }

    @Test
    fun `nod does not fire if span is outside window`() {
        val d = NodDetector()
        // Warmup fills with neutral; then a big-delta frame 2s later —
        // all warmup samples fall outside the 1s window, so after prune
        // only the one down frame remains in buffer → delta=0 → no fire.
        warmupNod(d)
        val down = neutralFace().also { it[10] = FaceLandmark(0.50f, 0.40f) }
        assertFalse(d.update(lm(down), 2.0))
    }

    // Primary motivation for the NodDetector warmup gate: in the on-device
    // first-step-accepts-without-motion failure, camera auto-exposure
    // settling + a brief face-lost-and-reacquired event in the first
    // ~300ms produced a spurious >0.15 raw pitch delta between the first
    // two samples. Pre-fix, this cleared the threshold and fired NOD on
    // frame 2 without any real head motion. The warmup gate blocks fires
    // until buffer has >= MIN_WARMUP_SAMPLES samples AND spans at least
    // MIN_WARMUP_SPAN_SECONDS of real time.
    @Test
    fun `nod does not fire on face-lost-reacquired jitter in first frames`() {
        val d = NodDetector()
        // Frame 1: initial neutral.
        assertFalse(d.update(lm(neutralFace()), 0.0))
        // Frame 2: big pitch jump — the exact raw-delta-exceeds-threshold
        // pattern that caused the on-device regression. With warmup gate
        // this is still only 2 samples, < MIN_WARMUP_SAMPLES.
        val big = neutralFace().also { it[10] = FaceLandmark(0.50f, 0.35f) } // forehead sharply up → pitch delta
        assertFalse(d.update(lm(big), 0.05),
            "jitter spike with only 2 samples in buffer must not fire")
    }

    @Test
    fun `nod does not fire with fewer than MIN_WARMUP_SAMPLES samples`() {
        val d = NodDetector()
        // Pass quarantine first so those discards don't eat buffer slots.
        repeat(NodDetector.QUARANTINE_FRAMES) { d.update(lm(neutralFace()), 0.0) }
        // Push MIN_WARMUP_SAMPLES - 2 samples widely spaced so the span
        // gate passes but the sample-floor gate does not. +1 big-delta
        // frame makes buffer = MIN_WARMUP_SAMPLES - 1 at the fire check.
        var t = 0.0
        repeat(NodDetector.MIN_WARMUP_SAMPLES - 2) {
            d.update(lm(neutralFace()), t)
            t += 0.1
        }
        val down = neutralFace().also { it[10] = FaceLandmark(0.50f, 0.40f) }
        assertFalse(d.update(lm(down), t),
            "${NodDetector.MIN_WARMUP_SAMPLES - 1} samples (< MIN_WARMUP_SAMPLES=${NodDetector.MIN_WARMUP_SAMPLES}) must not fire even with big delta")
    }

    @Test
    fun `nod does not fire when span is below MIN_WARMUP_SPAN_SECONDS`() {
        val d = NodDetector()
        repeat(NodDetector.QUARANTINE_FRAMES) { d.update(lm(neutralFace()), 0.0) }
        // MIN_WARMUP_SAMPLES samples packed into 0.1s (above sample floor,
        // below MIN_WARMUP_SPAN_SECONDS=0.5). Must not fire. Guards the
        // same-timestamp-storm path: samples satisfied, span not.
        repeat(NodDetector.MIN_WARMUP_SAMPLES) { i ->
            d.update(lm(neutralFace()), i * 0.01) // 10 frames spanning 0.09s
        }
        val down = neutralFace().also { it[10] = FaceLandmark(0.50f, 0.40f) }
        assertFalse(d.update(lm(down), 0.1),
            "buffer span 0.1s (< MIN_WARMUP_SPAN=0.5s) must not fire even with big delta")
    }

    // Production root-cause guard — the `first-two-samples NOD fire with
    // delta=1.186 before the user moves` failure. The warmup gate didn't
    // catch it because the garbage samples sat IN the buffer, survived
    // through the sample-floor + span gates, and still dominated max/min.
    // Quarantine must drop those frames entirely so they never reach the
    // buffer, regardless of their pitch values.
    @Test
    fun `nod quarantines first QUARANTINE_FRAMES frames with garbage pitches`() {
        val d = NodDetector()
        repeat(NodDetector.QUARANTINE_FRAMES) { i ->
            // Alternating extreme forehead positions produce garbage
            // pitch values. If these reached the buffer their max-min
            // delta would clear 0.15 trivially.
            val garbage = neutralFace().also {
                it[10] = FaceLandmark(0.50f, if (i % 2 == 0) 0.05f else 0.95f)
            }
            assertFalse(d.update(lm(garbage), i * 0.01),
                "quarantined frame $i must not fire regardless of pitch")
        }
        assertEquals(0, d.bufferSizeForTest,
            "quarantined frames must not be appended to the pitch buffer")
    }

    // R-4 unbounded-buffer guard (same-timestamp storm). A hostile or
    // buggy stream repeating the same timestamp would keep every sample
    // inside the 1-second window forever (cutoff = t - 1 < t). The
    // MAX_SAMPLES=240 cap must trim regardless. Push 1000 frames and
    // confirm the buffer never exceeds the cap.
    @Test
    fun `nod buffer stays capped under same-timestamp storm`() {
        val d = NodDetector()
        repeat(1000) { d.update(lm(neutralFace()), 5.0) }
        assertTrue(d.bufferSizeForTest <= 240,
            "nod buffer must respect MAX_SAMPLES cap, got ${d.bufferSizeForTest}")
    }

    // H-3 — pitch is normalized by face_width so detection is distance-
    // invariant. A "far user" (small face in frame) has a tiny raw y
    // delta between neutral and nod positions; without normalization the
    // raw delta fails to clear the 0.15 threshold and the detector
    // becomes unusable at normal arm's-length distances. After the fix,
    // the same relative nod magnitude fires at any face scale.
    //
    // Scenario: shrink the whole face uniformly so face_width = 0.10
    // (quarter-size relative to the standard 0.40 fixture). A quarter-
    // scale nod has a raw y delta of ~0.025 — well under the 0.15
    // threshold if interpreted as raw y units. Normalized by
    // face_width=0.10 it becomes 0.25 → fires.
    @Test
    fun `nod normalization makes detection distance-invariant`() {
        val d = NodDetector()
        val farNeutral = MutableList(FaceLandmarks.EXPECTED_COUNT) { FaceLandmark(0f, 0f) }
        farNeutral[10]  = FaceLandmark(0.50f, 0.45f)  // forehead
        farNeutral[152] = FaceLandmark(0.50f, 0.55f)  // chin
        farNeutral[234] = FaceLandmark(0.45f, 0.50f)  // face left anchor
        farNeutral[454] = FaceLandmark(0.55f, 0.50f)  // face right (face_width=0.10)
        // Pass the quarantine first so warmup samples count toward the buffer.
        repeat(NodDetector.QUARANTINE_FRAMES) { d.update(lm(farNeutral), 0.0) }
        // Warmup: fill the buffer so the MIN_WARMUP_SAMPLES + span gates
        // are cleared before the big-delta frame. 10 frames at 0.033s.
        var t = 0.0
        repeat(NodDetector.MIN_WARMUP_SAMPLES - 1) {
            d.update(lm(farNeutral), t)
            t += 0.033
        }
        d.update(lm(farNeutral), NodDetector.MIN_WARMUP_SPAN_SECONDS.toDouble() + 0.01)
        val farDown = MutableList(FaceLandmarks.EXPECTED_COUNT) { FaceLandmark(0f, 0f) }
        farDown[10]  = FaceLandmark(0.50f, 0.475f) // nod moves forehead down 0.025 raw-y
        farDown[152] = FaceLandmark(0.50f, 0.55f)
        farDown[234] = FaceLandmark(0.45f, 0.50f)
        farDown[454] = FaceLandmark(0.55f, 0.50f)
        assertTrue(d.update(lm(farDown), NodDetector.MIN_WARMUP_SPAN_SECONDS.toDouble() + 0.05),
            "small face (face_width=0.10) with raw-y delta 0.025 must fire post-H3 (normalized=0.25 > 0.15)")
    }

    // H-3 companion — degenerate frames (face lost, zero face_width) are
    // dropped. Without the guard we'd divide by zero and either NaN-up
    // the buffer or inject bogus pitch samples that could prematurely
    // trigger the window-span check.
    @Test
    fun `nod drops zero face-width frames`() {
        val d = NodDetector()
        val lost = neutralFace().also {
            it[234] = FaceLandmark(0.50f, 0.50f)
            it[454] = FaceLandmark(0.50f, 0.50f) // face_width = 0
        }
        repeat(20) { d.update(lm(lost), 0.0) }
        assertEquals(0, d.bufferSizeForTest,
            "zero-face-width frames must not be sampled into the pitch buffer")
    }

    // R-4 companion — backward-moving timestamps (resumed app, clock
    // jump). cutoff = t_latest - 1s < any earlier t, so every older
    // sample stays "fresh" by window check. MAX_SAMPLES must still trim.
    @Test
    fun `nod buffer stays capped under backward-moving timestamps`() {
        val d = NodDetector()
        // Start at t=1000, walk back to t=0 across 1000 frames.
        var t = 1000.0
        repeat(1000) {
            d.update(lm(neutralFace()), t)
            t -= 1.0
        }
        assertTrue(d.bufferSizeForTest <= 240,
            "nod buffer must respect MAX_SAMPLES under backward timestamps, got ${d.bufferSizeForTest}")
    }

    // MARK: - Smile quarantine

    // Production failure: Smile calibration began 19 ms after a Nod fired;
    // the first 5 mouth-width samples carried residual nod motion (mouth
    // open from the chin drop), dragging the median baseline up. A real
    // smile then had to clear a higher trigger than the user's actual
    // neutral mouth needed. The quarantine drops the first 3 frames so
    // calibration begins on frames the sequencer has let settle.
    @Test
    fun `smile quarantines first QUARANTINE_FRAMES frames without sampling`() {
        val d = SmileDetector()
        // Transient-pose frames with wide mouth (mouth_width = 0.30). Under
        // old behavior the first three would occupy the first 3 calibration
        // slots and bias the median upward.
        val transient = neutralFace().also { it[291] = FaceLandmark(0.70f, 0.60f) }
        repeat(SmileDetector.QUARANTINE_FRAMES) {
            assertFalse(d.update(lm(transient)),
                "quarantined frames must not fire")
        }
        // Follow with exactly CALIBRATION_FRAMES real neutral samples — the
        // median must be exactly the neutral mouth width (0.20), not biased
        // up by the quarantined transient frames.
        repeat(SmileDetector.CALIBRATION_FRAMES) { d.update(lm(neutralFace())) }
        assertEquals(0.20f, d.neutralMouthWidth!!, 1e-6f,
            "quarantined transient samples must not poison the median baseline")
    }

    @Test
    fun `smile reset clears quarantine counter`() {
        val d = SmileDetector()
        // Exhaust the quarantine + one calibration slot.
        repeat(SmileDetector.QUARANTINE_FRAMES + 1) { d.update(lm(neutralFace())) }
        d.reset()
        // After reset, the next 3 transient-pose frames must again be
        // dropped by the quarantine, not be sampled into calibration.
        val transient = neutralFace().also { it[291] = FaceLandmark(0.70f, 0.60f) }
        repeat(SmileDetector.QUARANTINE_FRAMES) { d.update(lm(transient)) }
        repeat(SmileDetector.CALIBRATION_FRAMES) { d.update(lm(neutralFace())) }
        assertEquals(0.20f, d.neutralMouthWidth!!, 1e-6f,
            "reset must clear framesSeen so quarantine re-engages on the next challenge")
    }

    // MARK: - Gaze quarantine

    @Test
    fun `gaze quarantines first QUARANTINE_FRAMES frames without sampling`() {
        val d = GazeDetector(GazeDirection.LEFT)
        // Transient post-challenge pose: head still turned slightly left
        // (nose at x=0.47 → offset ≈ -0.075). Under old behavior those
        // would seed the calibration and shift neutral off-center.
        val transient = neutralFace().also { it[1] = FaceLandmark(0.47f, 0.50f) }
        repeat(GazeDetector.QUARANTINE_FRAMES) {
            assertFalse(d.update(lm(transient)),
                "quarantined frames must not fire")
        }
        // Follow with CALIBRATION_FRAMES real neutral samples — median
        // must be exactly 0.0 (true neutral), not shifted by the
        // transient quarantined samples.
        repeat(GazeDetector.CALIBRATION_FRAMES) { d.update(lm(neutralFace())) }
        assertEquals(0f, d.neutralOffset!!, 1e-6f,
            "quarantined transient samples must not poison the median neutralOffset")
    }

    @Test
    fun `gaze reset clears quarantine counter`() {
        val d = GazeDetector(GazeDirection.LEFT)
        repeat(GazeDetector.QUARANTINE_FRAMES + 1) { d.update(lm(neutralFace())) }
        d.reset()
        val transient = neutralFace().also { it[1] = FaceLandmark(0.47f, 0.50f) }
        repeat(GazeDetector.QUARANTINE_FRAMES) { d.update(lm(transient)) }
        repeat(GazeDetector.CALIBRATION_FRAMES) { d.update(lm(neutralFace())) }
        assertEquals(0f, d.neutralOffset!!, 1e-6f,
            "reset must clear framesSeen so quarantine re-engages on the next challenge")
    }
}
