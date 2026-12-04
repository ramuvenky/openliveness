package dev.openliveness.layers

/**
 * Wire strings for the five Layer 2 gestures. The `wire` values match
 * relay/src/session/types.ts CHALLENGE_STEPS exactly — the server composes
 * the sequence from these strings, and the SDK deserializes them back
 * into this enum. Renaming a wire value here without updating the server
 * (or vice versa) silently breaks the handshake.
 */
enum class Challenge(val wire: String) {
    BLINK("blink"),
    LOOK_LEFT("look_left"),
    LOOK_RIGHT("look_right"),
    SMILE("smile"),
    NOD("nod");

    companion object {
        fun fromWire(s: String): Challenge? = values().firstOrNull { it.wire == s }
    }
}

/**
 * Terminal result of a challenge run. `completed` and `score` are the
 * two fields the orchestrator reads to populate layer_scores; the rest
 * are advisory (logging / UI). We keep them as data-class fields instead
 * of behind getters so a crash dump has the full picture of what the run
 * looked like without any method calls.
 */
data class ChallengeResult(
    val completed: Boolean,
    val score: Float,
    val elapsedSeconds: Double,
    val stepsCompleted: Int,
    val totalSteps: Int,
    /**
     * Challenges in the exact order their detectors fired. Length ==
     * stepsCompleted. The attestation builder joins the wire strings
     * here into `challenge_response` so the server sees what the SDK
     * actually detected, not just what the server prompted. On a
     * `completed==true` run this equals the issued sequence; on a
     * partial/timed-out run it's the prefix of steps the user got through.
     * Empty list on constructor-fabricated terminal results (empty stream).
     */
    val firedSteps: List<Challenge> = emptyList()
)

/**
 * Events the sequencer emits as frames stream in. A fresh StepCompleted
 * drives the on-screen "Blink now → Look left" prompt change; Finished
 * is terminal and tells the orchestrator Layer 2 is ready to score.
 */
sealed class ChallengeEvent {
    data class StepCompleted(val step: Challenge, val index: Int) : ChallengeEvent()
    data class Finished(val result: ChallengeResult) : ChallengeEvent()
}

/**
 * Thrown by `ChallengeSequencer` construction so a malformed wire payload
 * fails at build time instead of mid-session. Having typed error cases
 * (not strings) means the UI layer can map each to a user message without
 * string-matching.
 */
sealed class ChallengeSequencerException(msg: String) : IllegalArgumentException(msg) {
    object EmptySequence : ChallengeSequencerException("challenge sequence must be non-empty")
    class UnknownChallenge(val raw: String) : ChallengeSequencerException("unknown challenge: $raw")

    /**
     * Two adjacent steps resolve to the same Challenge. Blink/Gaze/Smile
     * detectors self-reset on fire; a sustained gesture would silently
     * satisfy both slots from one presentation. We reject the sequence at
     * construction so the server can't ship an exploitable prompt order
     * — detectors would need a cooldown-until-neutral gate before this
     * could be lifted. Mirrors iOS ChallengeSequencerError.consecutiveDuplicateSteps.
     */
    class ConsecutiveDuplicateSteps(val step: Challenge, val index: Int) :
        ChallengeSequencerException("step[$index]=$step duplicates step[${index - 1}]; sustained-gesture replay")
}

/**
 * Drives the Layer 2 challenge run: holds one detector per gesture,
 * advances the active index when the current detector fires, and
 * enforces an 8-second total timeout from the first frame.
 *
 * Timeout is measured from the *first* update() call (not from init)
 * so a sequencer allocated and warmed up before the UI prompt appears
 * doesn't eat the user's budget. After Finished fires, the sequencer
 * is idempotent — further update calls return null instead of
 * re-emitting events or re-arming detectors.
 *
 * Not thread-safe: `currentIndex`, `startTime`, and `finishedResult`
 * are plain mutable fields. The sequencer is driven exclusively by a
 * single Layer2Runner on one coroutine; UI consumers should read
 * events via the runner's callback, not by polling `result` from
 * another thread.
 */
class ChallengeSequencer private constructor(val sequence: List<Challenge>) {

    companion object {
        /** Spec §1340 — total budget for all steps combined. */
        const val TOTAL_TIMEOUT_SECONDS: Double = 8.0

        /**
         * Frames dropped at the sequencer level at the start of the run
         * before any detector fire is honored. Frames are still fed to
         * the active detector so its internal calibration (Blink/Smile
         * median baseline, Gaze neutral offset, Nod buffer) progresses in
         * parallel — the gate only suppresses the *fire* result.
         *
         * Why both this AND per-detector calibration: every detector has
         * its own 10-frame internal warmup today, so this is a no-op on
         * the honest path. The gate exists as defense-in-depth against
         * a future gesture detector added without internal calibration,
         * or an on-device regression that shortens one — the first-step-
         * -accepts-without-motion failure that drove this change was
         * specifically GazeDetector and NodDetector lacking internal
         * warmup, which this gate would have caught even before the per-
         * -detector fix. 10 frames ≈ 333 ms at 30fps.
         *
         * Only applies to the FIRST N frames of the whole sequence, not
         * per-step. By the time step 2 starts, the user has been looking
         * at the camera for a few seconds, the camera auto-exposure has
         * settled, and face tracking is stable; the per-step fresh
         * detector handles its own warmup from there.
         */
        const val WARMUP_FRAMES: Int = 10

        /**
         * Frames discarded at the sequencer level AFTER a step fires and
         * BEFORE the next detector receives any frames. The next detector
         * is held fully offline (not fed, no calibration advance) for this
         * window so its calibration samples aren't poisoned by the user's
         * return-to-neutral motion from the prior step.
         *
         * Why both this AND per-detector QUARANTINE_FRAMES=3: the 3-frame
         * per-detector gate (~100 ms at 30fps) was sized for immediate
         * MediaPipe post-face-DETECTED landmark instability. The post-
         * step return motion is a different beast — a user finishing a
         * right-gaze and returning center takes ~400–600 ms, during which
         * [GazeDetector.neutralOffset] samples drift from the actual gaze
         * endpoint back toward the true neutral. Production log excerpt
         * from liveness-session.log (LOOK_RIGHT → LOOK_LEFT transition,
         * 2025-11-24 13:55:52):
         *
         *   FIRED RIGHT: delta=+0.370 (neutral=+0.066)
         *   calibrating LEFT: offset=+0.802 (sample 1/10)
         *   calibrating LEFT: offset=+1.618 (sample 6/10)
         *   calibrating LEFT: offset=+1.797 (sample 9/10)
         *   calibrated  LEFT: neutral=+1.086    ← bogus, true neutral ≈ +0.07
         *   FIRED       LEFT: delta=-0.336 at offset=+0.750
         *
         * The +0.75 is just the user's face returning toward true center;
         * relative to the poisoned +1.086 baseline it reads as a left gaze.
         *
         * 15 frames ≈ 500 ms at 30 fps — comfortably covers the return
         * motion. Cost against the 8 s total-timeout budget: 2 inter-step
         * gaps × 500 ms = 1.0 s added for a 3-step sequence; still fits
         * inside the (5,8] time-score bucket for a user who paces each
         * step at ~1.5 s. Does NOT reset [framesSeenTotal], so a sequence
         * whose quarantine lands during the first-step [WARMUP_FRAMES]
         * window stays gated by the stricter of the two.
         *
         * Only applies BETWEEN steps, not after the terminal fire (there
         * is no "next detector" to protect in that case).
         */
        const val INTER_STEP_QUARANTINE_FRAMES: Int = 15

        /**
         * Build from the wire payload the relay sent. Each string must
         * map to a Challenge; unknown strings throw rather than silently
         * skipping the step (a skipped step is a false pass).
         */
        fun fromWire(wire: List<String>): ChallengeSequencer {
            if (wire.isEmpty()) throw ChallengeSequencerException.EmptySequence
            val mapped = wire.map { raw ->
                Challenge.fromWire(raw) ?: throw ChallengeSequencerException.UnknownChallenge(raw)
            }
            rejectConsecutiveDuplicates(mapped)
            return ChallengeSequencer(mapped)
        }

        fun of(sequence: List<Challenge>): ChallengeSequencer {
            if (sequence.isEmpty()) throw ChallengeSequencerException.EmptySequence
            rejectConsecutiveDuplicates(sequence)
            return ChallengeSequencer(sequence)
        }

        private fun rejectConsecutiveDuplicates(sequence: List<Challenge>) {
            for (i in 1 until sequence.size) {
                if (sequence[i] == sequence[i - 1]) {
                    throw ChallengeSequencerException.ConsecutiveDuplicateSteps(sequence[i], i)
                }
            }
        }

        /**
         * Spec §1342 bucketing. Boundaries land in the lower bucket (3.0s
         * scores 0.9, not 1.0; 5.0s scores 0.7, not 0.9) because the spec
         * uses "< 3s" and "3-5s" meaning the upper boundary is exclusive.
         * 8.0s exactly still passes at 0.7 — only > 8s times out.
         */
        fun timeScore(elapsed: Double): Float = when {
            elapsed < 3.0 -> 1.0f
            elapsed < 5.0 -> 0.9f
            elapsed <= 8.0 -> 0.7f
            else -> 0.0f
        }
    }

    private val detectors: List<GestureDetector> = sequence.map { makeDetector(it) }
    private var currentIndex = 0
    private var startTime: Double? = null
    /**
     * Timestamp at which the first step's detector first reported
     * [GestureDetector.isCalibrated]. Used as the origin for the score-
     * bucket elapsed, so [timeScore] reflects user response time rather
     * than SDK warmup overhead (per-step 3-frame quarantine + 10-frame
     * calibration ≈ 400 ms the user can't influence). The hard timeout
     * continues to use wall-clock [startTime] so a hung calibration
     * (e.g. face never tracked) still fails after 8 s.
     */
    private var scoringStartTime: Double? = null
    private var finishedResult: ChallengeResult? = null
    private val firedSteps: MutableList<Challenge> = mutableListOf()
    private var framesSeenTotal: Int = 0
    /**
     * Frames remaining in the post-fire inter-step quarantine. Set to
     * [INTER_STEP_QUARANTINE_FRAMES] the frame a step fires (and more
     * steps remain); decremented once per update until zero, during
     * which the next detector receives no frames. See
     * [INTER_STEP_QUARANTINE_FRAMES] kdoc for the Gaze/Smile baseline-
     * poisoning path this blocks.
     */
    private var interStepQuarantineRemaining: Int = 0

    /**
     * Fresh detector per step so repeating a gesture in a sequence
     * (e.g. two blinks) doesn't share state across steps.
     */
    private fun makeDetector(c: Challenge): GestureDetector = when (c) {
        Challenge.BLINK      -> BlinkDetector()
        // LOOK_LEFT / LOOK_RIGHT: iris-relative prototype in place of the
        // nose-vs-face-width GazeDetector. See IrisGazeDetector kdoc —
        // photo-resistant because whole-head yaw (what MediaPipe
        // synthesizes for a rotated printed photo) doesn't shift iris
        // position within the eye socket. A/B comparison for on-device
        // photo defense; revert these two lines to GazeDetector(...) if
        // honest-user pass rate drops.
        Challenge.LOOK_LEFT  -> IrisGazeDetector(GazeDirection.LEFT)
        Challenge.LOOK_RIGHT -> IrisGazeDetector(GazeDirection.RIGHT)
        Challenge.SMILE      -> SmileDetector()
        Challenge.NOD        -> NodDetector()
    }

    val isFinished: Boolean get() = finishedResult != null
    val result: ChallengeResult? get() = finishedResult

    /**
     * Snapshot of challenges whose detector fired so far. Visible so
     * Layer2Runner's stream-end fallback can report the real prefix of
     * completed challenges instead of an empty list — the attestation
     * builder joins these into `challenge_response`.
     */
    val firedStepsSoFar: List<Challenge> get() = firedSteps.toList()

    /**
     * Feed one frame. Returns null for frames that neither complete a
     * step nor end the run; returns StepCompleted the frame a detector
     * fires; returns Finished on the frame that completes the last step
     * OR on the first frame past the 8s budget. Also returns null after
     * terminal Finished has already been emitted — use `isFinished` to
     * disambiguate "waiting for progress" from "already done".
     *
     * Elapsed is floored at 0: a backward-moving timestamp (resumed app,
     * clock jump) can't produce a negative elapsed that bypasses the
     * timeout check and hangs the sequencer indefinitely. A non-finite
     * timestamp (NaN or ±Infinity from a buggy upstream clock conversion)
     * also fails safe to timeout rather than letting the comparison
     * swallow the frame — `NaN > 8.0` is false and would otherwise mean
     * the sequencer waits forever.
     */
    fun update(landmarks: FaceLandmarks, timestamp: Double): ChallengeEvent? {
        finishedResult?.let { return null }
        if (startTime == null) startTime = timestamp
        val elapsed = kotlin.math.max(0.0, timestamp - (startTime ?: timestamp))

        if (!elapsed.isFinite() || elapsed > TOTAL_TIMEOUT_SECONDS) {
            val r = ChallengeResult(
                completed = false,
                score = 0.0f,
                elapsedSeconds = elapsed,
                stepsCompleted = currentIndex,
                totalSteps = sequence.size,
                firedSteps = firedSteps.toList()
            )
            finishedResult = r
            return ChallengeEvent.Finished(r)
        }

        // Inter-step quarantine: after a step fires we hold the NEXT
        // detector offline for a short window so its calibration samples
        // aren't polluted by the user's return-to-neutral motion. The
        // detector is not fed at all (no sample, no gate progress). We
        // still advance [framesSeenTotal] so the first-step warmup
        // bookkeeping stays coherent if the two windows overlap.
        if (interStepQuarantineRemaining > 0) {
            interStepQuarantineRemaining--
            framesSeenTotal++
            return null
        }
        val fired = detectors[currentIndex].update(landmarks, timestamp)
        framesSeenTotal++
        // Start the scoring clock the frame the FIRST step's detector
        // finishes its internal warmup. Later steps have their own
        // calibration overhead, but by then the user has been actively
        // responding — their total user-time naturally subsumes the
        // between-step warmups. Only the very first step's warmup is
        // "dead time" the user can't influence, so only that one is
        // excluded. See [scoringStartTime] kdoc.
        if (scoringStartTime == null && detectors[0].isCalibrated) {
            scoringStartTime = timestamp
        }
        // Sequence-start warmup: feed the detector so its internal
        // calibration proceeds, but suppress any fire result for the
        // first [WARMUP_FRAMES] of the run. See WARMUP_FRAMES kdoc for
        // the defense-in-depth rationale — honest path is unaffected.
        if (framesSeenTotal <= WARMUP_FRAMES) return null
        if (!fired) return null

        val completedStep = sequence[currentIndex]
        val completedIndex = currentIndex
        firedSteps.add(completedStep)
        currentIndex++

        if (currentIndex >= sequence.size) {
            // Score bucket uses the scoring clock (origin = first-step
            // calibration complete). Fallback to wall-clock elapsed only
            // in the pathological case where a fire somehow happens
            // before isCalibrated flips — detectors won't do that today
            // (fire requires calibration done), but the fallback keeps
            // behavior sane if a future detector gets added without the
            // same invariant.
            val scoringElapsed = scoringStartTime?.let {
                kotlin.math.max(0.0, timestamp - it)
            } ?: elapsed
            val r = ChallengeResult(
                completed = true,
                score = timeScore(scoringElapsed),
                elapsedSeconds = elapsed,
                stepsCompleted = sequence.size,
                totalSteps = sequence.size,
                firedSteps = firedSteps.toList()
            )
            finishedResult = r
            return ChallengeEvent.Finished(r)
        }
        // Arm the inter-step quarantine for the next detector. Only non-
        // terminal fires take this branch (terminal fires return above),
        // so there's always a next detector to protect here.
        interStepQuarantineRemaining = INTER_STEP_QUARANTINE_FRAMES
        return ChallengeEvent.StepCompleted(completedStep, completedIndex)
    }
}
