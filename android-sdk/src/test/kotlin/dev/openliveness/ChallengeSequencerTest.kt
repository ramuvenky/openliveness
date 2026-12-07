package dev.openliveness

import dev.openliveness.layers.BlinkDetector
import dev.openliveness.layers.Challenge
import dev.openliveness.layers.ChallengeEvent
import dev.openliveness.layers.ChallengeSequencer
import dev.openliveness.layers.ChallengeSequencerException
import dev.openliveness.layers.FaceLandmark
import dev.openliveness.layers.FaceLandmarks
import dev.openliveness.layers.GazeDetector
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Phase 3 Step 2 — challenge-sequencer unit tests. Mirrors
 * ios-sdk/Tests/ChallengeSequencerTests.swift so a numeric or timing
 * drift between the two platforms trips its sibling test rather than
 * divergent server-side scoring.
 */
class ChallengeSequencerTest {

    private fun neutralFace(): MutableList<FaceLandmark> {
        val pts = MutableList(FaceLandmarks.EXPECTED_COUNT) { FaceLandmark(0f, 0f) }
        pts[1]   = FaceLandmark(0.50f, 0.50f)
        pts[10]  = FaceLandmark(0.50f, 0.20f)
        pts[33]  = FaceLandmark(0.40f, 0.50f)   // left eye outer (lower x)
        pts[61]  = FaceLandmark(0.40f, 0.60f)
        pts[133] = FaceLandmark(0.50f, 0.50f)   // left eye inner (higher x)
        pts[145] = FaceLandmark(0.45f, 0.50f)
        pts[152] = FaceLandmark(0.50f, 0.80f)
        pts[159] = FaceLandmark(0.45f, 0.45f)
        pts[234] = FaceLandmark(0.30f, 0.50f)
        // Right eye corners + iris centers — populated so IrisGazeDetector
        // (the LOOK_LEFT / LOOK_RIGHT detector since v0.2.4) can calibrate
        // a non-zero eye width on the right eye. Without these, right
        // eye_width collapses to 0, the per-eye offset is None, and the
        // detector drops every frame (never fires). Values keep both eyes
        // at width 0.10 and both irises centered → neutral signal 0.
        pts[263] = FaceLandmark(0.70f, 0.50f)   // right eye outer
        pts[362] = FaceLandmark(0.60f, 0.50f)   // right eye inner
        pts[291] = FaceLandmark(0.60f, 0.60f)
        pts[454] = FaceLandmark(0.70f, 0.50f)
        pts[468] = FaceLandmark(0.45f, 0.50f)   // left iris center (at eye center)
        pts[473] = FaceLandmark(0.65f, 0.50f)   // right iris center (at eye center)
        return pts
    }
    private fun lm(pts: List<FaceLandmark>) = FaceLandmarks(pts)

    private fun closedEyeFrame(): FaceLandmarks {
        val p = neutralFace().also { it[159] = FaceLandmark(0.45f, 0.49f) }
        return lm(p)
    }
    // Left-gaze: shift BOTH iris centers by -0.010 (= -0.10 of eye_width).
    // Delta from the calibrated 0 neutral is -0.10, past OFFSET_THRESHOLD
    // =0.06 → fires LEFT after 3 frames. Nose is shifted too so the frame
    // would also fire the legacy GazeDetector if the sequencer is ever
    // reverted back.
    private fun leftGazeFrame(): FaceLandmarks {
        val p = neutralFace().also {
            it[1]   = FaceLandmark(0.42f, 0.50f)
            it[468] = FaceLandmark(0.44f, 0.50f)
            it[473] = FaceLandmark(0.64f, 0.50f)
        }
        return lm(p)
    }
    private fun rightGazeFrame(): FaceLandmarks {
        val p = neutralFace().also {
            it[1]   = FaceLandmark(0.58f, 0.50f)
            it[468] = FaceLandmark(0.46f, 0.50f)
            it[473] = FaceLandmark(0.66f, 0.50f)
        }
        return lm(p)
    }

    // BlinkDetector requires a 10-frame open-eye calibration window
    // before the fire path goes live (see Layer2ActiveLiveness.kt
    // BlinkDetector docstring). Sequencer-level tests that need the
    // blink step to actually complete must push neutral frames through
    // the sequencer first; this helper keeps the warmup off the
    // individual tests. The timestamps advance by 1/30s per frame so
    // the whole warmup fits inside an ~0.3s window — well under the 8s
    // step budget. Callers pass startT and get back the next timestamp.
    //
    // The frame count covers the detector's pre-calibration stability
    // window AND the calibration window itself: the first
    // (STABILITY_WINDOW_FRAMES - 1) frames fill the stability buffer and
    // return false without taking a sample, then the next
    // CALIBRATION_FRAMES build the baseline. See BlinkDetector kdoc for
    // the Dec 2026 opening-recovery failure the pre-gate guards against.
    private fun warmupBlink(seq: ChallengeSequencer, startT: Double): Double {
        var t = startT
        val total = BlinkDetector.STABILITY_WINDOW_FRAMES - 1 + BlinkDetector.CALIBRATION_FRAMES
        repeat(total) {
            seq.update(lm(neutralFace()), t)
            t += 0.033
        }
        return t
    }

    // Companion to warmupBlink — advances the fresh GazeDetector past its
    // quarantine + calibration windows once the sequence has moved past
    // the first step (e.g., BLINK fired → now on LOOK_LEFT). The
    // QUARANTINE_FRAMES (3) are discarded entirely; the next
    // CALIBRATION_FRAMES (10) build the median neutral offset. Both
    // windows were added to Gaze (quarantine in v0.2.3, calibration in
    // v0.2.2) to kill the post-challenge false-fire path reported in
    // on-device testing. Returns the next timestamp.
    private fun warmupGazeStep(seq: ChallengeSequencer, startT: Double): Double {
        var t = startT
        repeat(GazeDetector.QUARANTINE_FRAMES + GazeDetector.CALIBRATION_FRAMES) {
            seq.update(lm(neutralFace()), t)
            t += 0.033
        }
        return t
    }

    // Drains the sequencer-level inter-step quarantine engaged after any
    // non-terminal fire. Frames fed inside this window never reach the
    // next detector, so their content is immaterial; neutral is simplest.
    // Must be called between a non-terminal StepCompleted and the first
    // frame intended for the next step — otherwise the next detector
    // starves on frames it never sees.
    private fun consumeInterStepQuarantine(seq: ChallengeSequencer, startT: Double): Double {
        var t = startT
        repeat(ChallengeSequencer.INTER_STEP_QUARANTINE_FRAMES) {
            seq.update(lm(neutralFace()), t)
            t += 0.033
        }
        return t
    }

    // MARK: - Construction

    @Test
    fun `empty wire sequence throws`() {
        assertThrows<ChallengeSequencerException.EmptySequence> {
            ChallengeSequencer.fromWire(emptyList())
        }
    }

    @Test
    fun `unknown wire string throws`() {
        val ex = assertThrows<ChallengeSequencerException.UnknownChallenge> {
            ChallengeSequencer.fromWire(listOf("blink", "wink"))
        }
        assertEquals("wink", ex.raw)
    }

    @Test
    fun `wire strings match relay contract exactly`() {
        // These exact lowercase snake_case strings are the contract with
        // relay/src/session/types.ts CHALLENGE_STEPS — if someone renames
        // a case here the server will dispatch sequences the SDK can't
        // parse.
        val seq = ChallengeSequencer.fromWire(listOf("blink", "look_left", "look_right", "smile", "nod"))
        assertEquals(
            listOf(Challenge.BLINK, Challenge.LOOK_LEFT, Challenge.LOOK_RIGHT, Challenge.SMILE, Challenge.NOD),
            seq.sequence
        )
    }

    // MARK: - time_score buckets (Spec §1342)

    @Test
    fun `time_score buckets at exact boundaries`() {
        assertEquals(1.0f, ChallengeSequencer.timeScore(0.0))
        assertEquals(1.0f, ChallengeSequencer.timeScore(2.999))
        // 3.0 lands in the 0.9 bucket (upper-exclusive on lower bucket).
        assertEquals(0.9f, ChallengeSequencer.timeScore(3.0))
        assertEquals(0.9f, ChallengeSequencer.timeScore(4.999))
        assertEquals(0.7f, ChallengeSequencer.timeScore(5.0))
        assertEquals(0.7f, ChallengeSequencer.timeScore(8.0))
        assertEquals(0.0f, ChallengeSequencer.timeScore(8.001))
    }

    // MARK: - Happy path

    @Test
    fun `two-step sequence completes and scores`() {
        val seq = ChallengeSequencer.of(listOf(Challenge.BLINK, Challenge.LOOK_LEFT))
        val events = mutableListOf<ChallengeEvent>()
        var t = 0.0

        t = warmupBlink(seq, t)
        seq.update(closedEyeFrame(), t)?.let { events += it }; t += 0.033
        seq.update(closedEyeFrame(), t)?.let { events += it }; t += 0.033
        seq.update(lm(neutralFace()), t)?.let { events += it }; t += 0.033

        assertEquals(listOf(ChallengeEvent.StepCompleted(Challenge.BLINK, 0)), events)

        // Inter-step quarantine engaged by the BLINK fire holds LEFT
        // offline until drained; then the fresh GazeDetector needs its
        // own 3-frame quarantine + 10-frame calibration before fire.
        t = consumeInterStepQuarantine(seq, t)
        t = warmupGazeStep(seq, t)
        seq.update(leftGazeFrame(), t)?.let { events += it }; t += 0.033
        seq.update(leftGazeFrame(), t)?.let { events += it }; t += 0.033
        val last = seq.update(leftGazeFrame(), t)

        assertTrue(last is ChallengeEvent.Finished, "expected Finished, got $last")
        val r = (last as ChallengeEvent.Finished).result
        assertTrue(r.completed)
        // Total elapsed ≈ (10 + 3 + 10 + 3) × 0.033 = 0.858s — well
        // under the 3.0s boundary for a 1.0 score.
        assertEquals(1.0f, r.score, 1e-6f)
        assertEquals(2, r.stepsCompleted)
        assertEquals(2, r.totalSteps)
        assertTrue(seq.isFinished)
    }

    // MARK: - Timeout

    @Test
    fun `timeout fires Finished with zero score`() {
        val seq = ChallengeSequencer.of(listOf(Challenge.BLINK))
        assertNull(seq.update(lm(neutralFace()), 0.0))
        val ev = seq.update(lm(neutralFace()), 8.001)
        assertTrue(ev is ChallengeEvent.Finished, "expected timeout Finished, got $ev")
        val r = (ev as ChallengeEvent.Finished).result
        assertFalse(r.completed)
        assertEquals(0.0f, r.score)
        assertEquals(0, r.stepsCompleted)
        assertEquals(1, r.totalSteps)
    }

    // MARK: - Direction isolation

    @Test
    fun `wrong-direction gaze does not advance LOOK_LEFT step`() {
        // Guards against a sequencer bug where the wrong detector is
        // picked for a step: a right-gaze stream must never satisfy a
        // LOOK_LEFT step. Pushes WARMUP_FRAMES + more so the assertion
        // probes post-warmup behavior, not just the suppressed window.
        val seq = ChallengeSequencer.of(listOf(Challenge.LOOK_LEFT))
        var t = 0.0
        repeat(ChallengeSequencer.WARMUP_FRAMES + 10) {
            assertNull(seq.update(rightGazeFrame(), t))
            t += 0.033
        }
        assertFalse(seq.isFinished)
    }

    // MARK: - Sequence-start warmup (v0.2.2)

    @Test
    fun `WARMUP_FRAMES pinned at 10 to match every detector's internal calibration window`() {
        // All five detectors (Blink/Smile/Gaze/Nod) use >= 10-frame
        // internal warmup. The sequencer-level WARMUP_FRAMES must match
        // so the defense-in-depth gate is at least as broad as any
        // detector's calibration. Shrinking this silently would open
        // the gap the fix was built to close.
        assertEquals(10, ChallengeSequencer.WARMUP_FRAMES)
    }

    // Behavioral proof that the sequence-start warmup gate actively
    // suppresses a fire that would otherwise occur. NodDetector's
    // internal warmup gate (MIN_WARMUP_SAMPLES=10 + span >= 0.5s) is
    // the one we can satisfy at exactly frame 10 without needing
    // calibration first — unlike Gaze/Blink/Smile whose 10-frame
    // calibration can't fire in frame <=10 by construction.
    //
    // Scenario: 9 neutral frames at 0.09s cadence (span 0.72s), then
    // frame 10 is a big-pitch-delta frame. NodDetector: 10 samples,
    // span 0.81s, delta clears 0.15 → would normally fire. Sequencer
    // warmup gate must intercept and return null.
    @Test
    fun `sequencer suppresses detector fire in first WARMUP_FRAMES`() {
        val seq = ChallengeSequencer.of(listOf(Challenge.NOD))
        var t = 0.0
        repeat(ChallengeSequencer.WARMUP_FRAMES - 1) {
            assertNull(seq.update(lm(neutralFace()), t))
            t += 0.09
        }
        val down = neutralFace().also { it[10] = FaceLandmark(0.50f, 0.40f) }
        val f10 = seq.update(lm(down), t)
        assertNull(f10,
            "frame WARMUP_FRAMES (where NodDetector's buffer fills + delta clears) " +
            "must be suppressed by the sequence-start warmup gate")
        assertFalse(seq.isFinished)
    }

    // MARK: - Inter-step quarantine

    // Regression: production log liveness-session.log 2025-11-24 13:55:52
    // showed LOOK_RIGHT → LOOK_LEFT where the LEFT detector's 10 calibration
    // samples were captured while the user was still returning from the
    // right gaze (offset drifting +0.80 → +1.80 instead of settling at the
    // true +0.07 neutral). The poisoned +1.086 median made LEFT trivially
    // triggerable at +0.75 offset — the user never looked left, they just
    // returned toward center. INTER_STEP_QUARANTINE_FRAMES holds the LEFT
    // detector fully offline for 15 frames (~500ms) after RIGHT fires, so
    // its first calibration sample is taken on a settled face.
    //
    // This test replays the race: a LOOK_RIGHT + LOOK_LEFT sequence where
    // the LEFT step's frames during the quarantine window all look like a
    // persistent right gaze (user still mid-return). After the quarantine
    // the stream reverts to neutral; LEFT must calibrate from those neutral
    // frames and must NOT fire on a subsequent neutral frame. If the
    // quarantine is removed, the 10 right-gaze frames during the window
    // become the calibration baseline for LEFT, and the first neutral
    // frame reads as a large left-delta → false fire.
    @Test
    fun `inter-step quarantine blocks LEFT calibration from LOOK_RIGHT return motion`() {
        val seq = ChallengeSequencer.of(listOf(Challenge.LOOK_RIGHT, Challenge.LOOK_LEFT))
        var t = 0.0
        // 1) Warm up the LOOK_RIGHT detector to calibrated neutral on
        //    clean neutral frames (3 quarantine + 10 calibration).
        t = warmupGazeStep(seq, t)
        // 2) Fire LOOK_RIGHT with three right-gaze frames (meets +0.15
        //    threshold for MIN_CONSECUTIVE_FRAMES=3).
        var rightFiredAt: Int? = null
        repeat(3) { frame ->
            val ev = seq.update(rightGazeFrame(), t); t += 0.033
            if (ev is ChallengeEvent.StepCompleted && ev.step == Challenge.LOOK_RIGHT) {
                rightFiredAt = frame
            }
        }
        assertEquals(2, rightFiredAt, "LOOK_RIGHT should fire on the 3rd consecutive right frame")

        // 3) The 15 frames immediately after LOOK_RIGHT fire are STILL
        //    right-gaze (simulating the user's return motion — real motion
        //    takes ~500ms, not an instant snap). These must NOT be sampled
        //    by the LEFT detector.
        repeat(ChallengeSequencer.INTER_STEP_QUARANTINE_FRAMES) {
            val ev = seq.update(rightGazeFrame(), t); t += 0.033
            assertNull(ev,
                "quarantined frame must not advance the sequencer — otherwise LEFT " +
                "calibration would sample the return-from-right motion"
            )
        }

        // 4) User has settled back to neutral. GazeDetector(LEFT) now
        //    runs its own quarantine (3) + calibration (10) = 13 frames.
        //    With the inter-step quarantine LEFT's framesSeen was 0 here,
        //    so these 13 build a clean baseline near 0.0. Without it,
        //    LEFT would already be calibrated on the prior right-gaze
        //    offsets (median ≈ +0.20) by frame 29 of the run; these
        //    neutral frames (offset = 0) would read as delta ≈ −0.20 and
        //    the 3rd one in a row would false-fire LOOK_LEFT. Asserting
        //    null on every one of the 13 catches that path.
        repeat(GazeDetector.QUARANTINE_FRAMES + GazeDetector.CALIBRATION_FRAMES) { i ->
            val ev = seq.update(lm(neutralFace()), t); t += 0.033
            assertNull(ev,
                "LEFT must not fire on neutral frame #$i post-return: a fire " +
                "here means LEFT calibration absorbed LOOK_RIGHT return-motion samples"
            )
        }

        // 5) One more neutral frame past LEFT's calibration. Post-fix:
        //    LEFT's baseline is ~0, delta ≈ 0, no fire. Pre-fix: this
        //    branch is unreachable (session already Finished on frame 34
        //    via the false fire asserted-against above).
        val neutralAfter = seq.update(lm(neutralFace()), t); t += 0.033
        assertNull(neutralAfter,
            "LEFT must not false-fire on a neutral frame after a clean calibration"
        )
        assertFalse(seq.isFinished, "sequencer should still be awaiting a genuine left gaze")
    }

    // The quarantine must NOT trigger on the terminal step (no "next
    // detector" to protect). A single-step sequence should Finish on the
    // fire frame, not skip 15 frames of input. Also guards against a
    // future refactor that moves the quarantine arm above the terminal
    // branch.
    @Test
    fun `terminal fire does not engage inter-step quarantine`() {
        val seq = ChallengeSequencer.of(listOf(Challenge.LOOK_RIGHT))
        var t = warmupGazeStep(seq, 0.0)
        // Three right-gaze frames clear MIN_CONSECUTIVE_FRAMES=3. The
        // third frame IS the terminal fire — expect Finished, not null.
        var fin: ChallengeEvent? = null
        repeat(3) {
            fin = seq.update(rightGazeFrame(), t); t += 0.033
        }
        assertTrue(fin is ChallengeEvent.Finished, "terminal fire should emit Finished, got $fin")
        assertTrue((fin as ChallengeEvent.Finished).result.completed)
    }

    // Companion to the two-step happy-path test above — same shape, but
    // asserts the quarantine is in fact engaged after a non-terminal fire.
    // Adds a focused assertion on INTER_STEP_QUARANTINE_FRAMES's numeric
    // value so a silent shrink of the constant trips here rather than on
    // a flaky on-device run.
    @Test
    fun `INTER_STEP_QUARANTINE_FRAMES pinned at 15 to cover ~500ms return motion`() {
        // Return-to-neutral motion observed on-device was ~400–600 ms.
        // 15 frames at 30 fps = 500 ms sits in the middle of that range.
        // Shrinking this silently reopens the Gaze/Smile baseline-poison
        // path that the fix closed.
        assertEquals(15, ChallengeSequencer.INTER_STEP_QUARANTINE_FRAMES)
    }

    // MARK: - Idempotence

    @Test
    fun `update after Finished returns null`() {
        val seq = ChallengeSequencer.of(listOf(Challenge.BLINK))
        var t = warmupBlink(seq, 0.0)
        seq.update(closedEyeFrame(), t); t += 0.033
        seq.update(closedEyeFrame(), t); t += 0.033
        val fin = seq.update(lm(neutralFace()), t); t += 0.033
        assertTrue(fin is ChallengeEvent.Finished)
        // Sealed after Finished — further updates must not re-fire events.
        assertNull(seq.update(lm(neutralFace()), t))
        assertNull(seq.update(closedEyeFrame(), t + 0.1))
    }

    // MARK: - Elapsed clock start

    // R-5 — a resumed app or clock jump can hand the sequencer a frame
    // with a timestamp earlier than the first-frame baseline. Without the
    // elapsed floor, (ts - startTime) is negative, `elapsed > 8s` is
    // false, the sequencer never times out, and the session hangs the
    // UI forever. Lock in that backward timestamps don't bypass the
    // timeout path.
    @Test
    fun `backward timestamp does not bypass timeout`() {
        val seq = ChallengeSequencer.of(listOf(Challenge.BLINK))
        // First frame establishes baseline at t=1000.
        assertNull(seq.update(lm(neutralFace()), 1000.0))
        // Jump backward by 100s — raw elapsed would be -100 (looks fine
        // to the timeout check). But a frame way past the budget should
        // never resuscitate: here we're asserting the clock-floor
        // doesn't negatively advance anything.
        val ev1 = seq.update(lm(neutralFace()), 900.0)
        // The frame doesn't fire a step (neutral face is not a blink)
        // and must not fire a stale Finished either — elapsed is
        // floored at 0 so the sequencer stays live.
        assertNull(ev1)
        assertFalse(seq.isFinished)
        // Forward jump past the 8s budget triggers timeout cleanly.
        val ev2 = seq.update(lm(neutralFace()), 1008.001)
        assertTrue(ev2 is ChallengeEvent.Finished, "forward jump past 8s should finalize")
    }

    // R-NEW-1 — a NaN timestamp from a buggy upstream clock conversion
    // (e.g., ns/sec divide-by-zero on a Camera2 adapter) must not hang
    // the sequencer. `NaN > 8.0` is false, so without the isFinite guard
    // the sequencer would keep waiting for a frame that'll never pass
    // the timeout check. Lock in: NaN/Infinity → immediate Finished.
    @Test
    fun `non-finite timestamp triggers immediate timeout`() {
        val seqNaN = ChallengeSequencer.of(listOf(Challenge.BLINK))
        val evNaN = seqNaN.update(lm(neutralFace()), Double.NaN)
        assertTrue(evNaN is ChallengeEvent.Finished,
            "NaN timestamp must finalize immediately, got $evNaN")
        assertFalse((evNaN as ChallengeEvent.Finished).result.completed)

        val seqInf = ChallengeSequencer.of(listOf(Challenge.BLINK))
        val evInf = seqInf.update(lm(neutralFace()), Double.POSITIVE_INFINITY)
        assertTrue(evInf is ChallengeEvent.Finished,
            "Infinity timestamp must finalize immediately, got $evInf")
    }

    // H-2 — consecutive duplicate steps must be rejected at construction.
    // Blink/Gaze/Smile detectors self-reset on fire; a sustained gesture
    // would silently satisfy both slots from one presentation. The server
    // isn't supposed to issue such a sequence, but a hostile fork of the
    // relay could — rejecting at the SDK boundary means a client can't be
    // tricked into accepting an exploitable prompt order.
    @Test
    fun `consecutive duplicate steps rejected at construction via wire`() {
        val ex = assertThrows<ChallengeSequencerException.ConsecutiveDuplicateSteps> {
            ChallengeSequencer.fromWire(listOf("blink", "blink"))
        }
        assertEquals(Challenge.BLINK, ex.step)
        assertEquals(1, ex.index)
    }

    @Test
    fun `consecutive duplicate steps rejected at construction via of`() {
        val ex = assertThrows<ChallengeSequencerException.ConsecutiveDuplicateSteps> {
            ChallengeSequencer.of(listOf(Challenge.LOOK_LEFT, Challenge.LOOK_LEFT))
        }
        assertEquals(Challenge.LOOK_LEFT, ex.step)
        assertEquals(1, ex.index)
    }

    @Test
    fun `non-adjacent duplicate steps still allowed`() {
        // A → B → A is a legit sequence — the B step forces the user
        // back to a neutral state between the two A's.
        val seq = ChallengeSequencer.of(
            listOf(Challenge.BLINK, Challenge.LOOK_LEFT, Challenge.BLINK)
        )
        assertEquals(3, seq.sequence.size)
    }

    // M-3 — the sequencer tracks firedSteps so AttestationBuilder can emit
    // the real detected prefix on the wire. Timed-out run keeps the
    // partial list; completed run has all steps.
    @Test
    fun `firedSteps carries the detected prefix on timeout`() {
        val seq = ChallengeSequencer.of(listOf(Challenge.BLINK, Challenge.LOOK_LEFT))
        // Fire blink.
        var t = warmupBlink(seq, 0.0)
        seq.update(closedEyeFrame(), t); t += 0.033
        seq.update(closedEyeFrame(), t); t += 0.033
        seq.update(lm(neutralFace()), t); t += 0.033 // completes blink, index→1
        // Now time out before look-left fires.
        val fin = seq.update(lm(neutralFace()), 8.5) as ChallengeEvent.Finished
        assertFalse(fin.result.completed)
        assertEquals(listOf(Challenge.BLINK), fin.result.firedSteps)
        assertEquals(listOf(Challenge.BLINK), seq.firedStepsSoFar)
    }

    @Test
    fun `firedSteps equals full sequence on completed run`() {
        val seq = ChallengeSequencer.of(listOf(Challenge.BLINK, Challenge.LOOK_LEFT))
        var t = warmupBlink(seq, 0.0)
        seq.update(closedEyeFrame(), t); t += 0.033
        seq.update(closedEyeFrame(), t); t += 0.033
        seq.update(lm(neutralFace()), t); t += 0.033
        // Drain the inter-step quarantine engaged by the BLINK fire, then
        // run LEFT's fresh-detector quarantine + calibration.
        t = consumeInterStepQuarantine(seq, t)
        t = warmupGazeStep(seq, t)
        seq.update(leftGazeFrame(), t); t += 0.033
        seq.update(leftGazeFrame(), t); t += 0.033
        val fin = seq.update(leftGazeFrame(), t) as ChallengeEvent.Finished
        assertTrue(fin.result.completed)
        assertEquals(listOf(Challenge.BLINK, Challenge.LOOK_LEFT), fin.result.firedSteps)
    }

    @Test
    fun `elapsed is measured from first update not from construction`() {
        // The sequencer may be allocated well before the UI prompt
        // appears. Elapsed must be relative to the first frame so the
        // user gets a full 8s budget regardless of allocation time.
        val seq = ChallengeSequencer.of(listOf(Challenge.BLINK))
        val t0 = 100.0
        var t = warmupBlink(seq, t0)
        seq.update(closedEyeFrame(), t); t += 0.033
        seq.update(closedEyeFrame(), t); t += 0.033
        val fin = seq.update(lm(neutralFace()), t)
        assertTrue(fin is ChallengeEvent.Finished)
        val r = (fin as ChallengeEvent.Finished).result
        // Elapsed = (t at fire) − t0. Warmup is (STABILITY_WINDOW_FRAMES
        // - 1) + CALIBRATION_FRAMES = 14 frames; plus 2 closed frames
        // before the fire call → 16 × 0.033 at the fire-frame timestamp.
        val warmupFrames = BlinkDetector.STABILITY_WINDOW_FRAMES - 1 + BlinkDetector.CALIBRATION_FRAMES
        assertEquals((warmupFrames + 2) * 0.033, r.elapsedSeconds, 1e-6)
        assertEquals(1.0f, r.score)
    }

    // MARK: - Scoring clock (score reflects user time, not SDK warmup)

    // The time-bucket score must exclude the first step's calibration
    // window — the user can't influence those frames, and penalizing
    // them pushed real on-device sessions into the 0.7 bucket purely
    // from warmup overhead (5.3s observed; 0.9 bucket needs <5.0s).
    // The scoring clock starts when the first step's detector reports
    // isCalibrated; elapsedSeconds stays wall-clock so attestation
    // consumers that compare against the 8s budget don't drift.
    @Test
    fun `score excludes first-step calibration window from scoring clock`() {
        // Scenario: a session that would land in the 0.7 bucket on the
        // old wall-clock rule lands in the 0.9 bucket on the new rule.
        // We stretch the inter-frame cadence to blow past 5s wall-clock
        // but keep the post-calibration user time under 5s.
        //
        // 14 warmup frames (STABILITY_WINDOW_FRAMES - 1 pre-gate +
        // CALIBRATION_FRAMES) at 0.5s each. The last warmup frame lands
        // at t = 13 * 0.5 = 6.5; after that frame, t advances to 7.0
        // for the first user-input frame. 2 closed + 1 open at 0.1s
        // cadence puts the fire at t = 7.2.
        //
        // Wall-clock elapsed at fire = 7.2s → old bucket 0.7. Scoring
        // elapsed at fire = 7.2 − 6.5 = 0.7s → new bucket 1.0.
        val seq = ChallengeSequencer.of(listOf(Challenge.BLINK))
        var t = 0.0
        val warmupFrames = BlinkDetector.STABILITY_WINDOW_FRAMES - 1 + BlinkDetector.CALIBRATION_FRAMES
        // Warmup at slow cadence. After the last warmup frame
        // BlinkDetector reports isCalibrated=true; scoringStartTime is
        // set that frame.
        repeat(warmupFrames) {
            seq.update(lm(neutralFace()), t)
            t += 0.5
        }
        // User response at normal cadence. The scoringStartTime was set
        // on the last warmup frame at t = (warmupFrames - 1) * 0.5, so
        // the scoring clock starts from there.
        seq.update(closedEyeFrame(), t); t += 0.1
        seq.update(closedEyeFrame(), t); t += 0.1
        val fin = seq.update(lm(neutralFace()), t)
        assertTrue(fin is ChallengeEvent.Finished, "expected Finished, got $fin")
        val r = (fin as ChallengeEvent.Finished).result
        assertTrue(r.completed)
        // Score bucket uses scoring elapsed (t at fire − scoringOrigin).
        // That is (lastWarmup + 0.2) − lastWarmup = 0.2s → well inside
        // the 1.0 bucket (<3.0s).
        assertEquals(1.0f, r.score, 1e-6f,
            "score must use scoring clock (origin = first-step calibrated), not wall-clock")
        // elapsedSeconds stays wall-clock so downstream consumers that
        // compare against the 8s budget keep the semantics they had.
        // = warmupFrames * 0.5 (post-loop t) + 2 * 0.1 (closed cadence).
        val expectedWallClock = warmupFrames * 0.5 + 0.2
        assertEquals(expectedWallClock, r.elapsedSeconds, 1e-6,
            "elapsedSeconds must remain wall-clock-from-first-frame")
    }

}
