package dev.openliveness.layers

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Normalized MediaPipe Face Mesh landmark. x and y are in [0, 1] (image
 * space); z is pseudo-depth and unused by the current detectors — kept so
 * future detectors (e.g., a true 3D pitch estimate for NOD) can read it
 * without a landmark-model change.
 */
data class FaceLandmark(val x: Float, val y: Float, val z: Float = 0f)

/**
 * 478-point MediaPipe Face Mesh output for a single frame. The count is
 * enforced because every detector in this file reads specific indices
 * (e.g., 159, 145, 1, 234, 454) and silently clipping to fewer landmarks
 * would make the gesture detectors produce correlated garbage instead of
 * failing loudly.
 *
 * The direct constructor throws on bad input. Camera / MediaPipe adapters
 * that may legitimately see empty-face frames should use [tryFrom] so a
 * face-not-detected tick becomes a null (dropped frame) rather than an
 * exception that unwinds the capture pipeline. The direct constructor
 * stays for callers that have already filtered.
 */
class FaceLandmarks(val points: List<FaceLandmark>) {
    companion object {
        const val EXPECTED_COUNT = 478

        /**
         * Safe factory for stream adapters: returns null when the input
         * doesn't look like a MediaPipe face mesh output (empty, partial,
         * or wrong model). Mirrors iOS FaceLandmarks.validating.
         */
        fun tryFrom(points: List<FaceLandmark>): FaceLandmarks? =
            if (points.size == EXPECTED_COUNT) FaceLandmarks(points) else null
    }
    init {
        require(points.size == EXPECTED_COUNT) {
            "FaceMesh expects $EXPECTED_COUNT landmarks, got ${points.size}"
        }
    }
    operator fun get(i: Int): FaceLandmark = points[i]
}

private fun distance2D(a: FaceLandmark, b: FaceLandmark): Float {
    val dx = a.x - b.x
    val dy = a.y - b.y
    return sqrt(dx * dx + dy * dy)
}

/**
 * Common surface for every gesture detector so ChallengeSequencer can
 * drive them polymorphically. The timestamp arg is required by the
 * interface so the sequencer can pass it uniformly; frame-counted
 * detectors (blink, gaze, smile) ignore it. Keeping a single signature
 * avoids the alternative of a type-switch inside the sequencer, which
 * would scatter per-detector knowledge.
 *
 * Not thread-safe by design: each detector carries mutable state (frame
 * counters, buffers) and is only ever driven by a single Layer2Runner
 * instance on one coroutine. Sharing a detector across runners races.
 */
interface GestureDetector {
    fun update(landmarks: FaceLandmarks, timestamp: Double): Boolean
    fun reset()
    /**
     * True once the detector has completed its internal warmup / calibration
     * and is capable of firing. Used by [ChallengeSequencer] to delay the
     * scoring clock until the first step's detector is ready — the time-
     * bucket score then reflects user response time, not per-step SDK
     * warmup (3-frame quarantine + 10-frame calibration ≈ 400 ms) which
     * the user can't influence.
     *
     * Per-detector semantics: Blink/Gaze/Smile return true once the median
     * baseline is built from [CALIBRATION_FRAMES] samples; Nod returns true
     * once the pitch buffer has both enough samples AND enough time-span
     * for a fire to be allowed.
     */
    val isCalibrated: Boolean
}

/**
 * BLINK — EAR = distance(159, 145) / distance(33, 133). Fires on a
 * close→open transition detected against a per-user calibrated baseline:
 * the first [CALIBRATION_FRAMES] valid EAR samples form the open-eye
 * baseline (upper quartile, see below), then "closed" is
 * `ear < baseline × CLOSED_RATIO` and "reopened" is
 * `ear > baseline × OPEN_RATIO`. The reopen gate is what makes this
 * resistant to a static closed-eyes photo: a replay never triggers the
 * close→open transition.
 *
 * Why per-user calibration (not static 0.20/0.25): real-world resting
 * EAR varies with anatomy (heavy-lidded users), camera framing, and
 * MediaPipe landmark jitter on the user's specific face. A fixed 0.2/
 * 0.25 pair leaves narrow-eyed users permanently below the OPEN
 * threshold, so the detector can never register the "open" state the
 * reopen gate needs — reported from a real device with resting
 * EAR ≈ 0.23. Calibrating per-session dodges the problem.
 *
 * Upper quartile (not median or mean) of calibration samples: a user
 * who blinks once or twice during the ~0.3 s calibration window can
 * easily land 3-5 closed-eye samples inside the 10-frame baseline.
 * Median tolerates up to 4 of 10 outliers before it moves; on-device
 * logs (Dec 2026) caught a session with ear samples
 * [0.07 0.09 0.10 0.11 0.14 0.14 0.18 0.21] where the median settled
 * at 0.124 and `closedAt<0.093` became effectively unreachable. A real
 * blink only pushes EAR DOWN, so outliers are one-sided — the 75th
 * percentile recovers the open-eye value even when half the samples
 * were poisoned by an eager blinker.
 *
 * EAR-stability pre-gate ([STABILITY_WINDOW_FRAMES] +
 * [STABILITY_MAX_DELTA]): the upper-quartile fix still fails when every
 * calibration sample is valid but the user is in an opening-recovery
 * trajectory — they blinked just before the prompt and their EAR is
 * monotonically climbing back to steady state. Dec 2026 session-12
 * captured this exactly: ear samples 0.184, 0.187, 0.192, 0.195, 0.204,
 * 0.224, 0.245, 0.259, 0.270. All samples are "open" and the 75th
 * percentile picks 0.259 — near the transient peak — giving
 * openAt > 0.246 that the user's steady-state EAR may never clear. The
 * pre-gate defers the first calibration sample until a window of
 * STABILITY_WINDOW_FRAMES consecutive EARs lies within
 * STABILITY_MAX_DELTA — meaning EAR is no longer trending — before
 * neutralSamples starts collecting. The 10-frame window after that is
 * ~330 ms, well under a full blink cycle, so once we've seen stability
 * the subsequent samples track one steady open-eye regime.
 *
 * Note on repeated firing: `closedFrames` and `waitingForReopen` both
 * reset after a fire, so a sustained close→open→close→open stream can
 * satisfy a *second* blink step after another full cycle. The sequencer
 * never puts two blink steps in a row, so this is dormant today; a
 * future gesture list that does must add a cooldown or require a
 * neutral intermediate frame.
 */
class BlinkDetector : GestureDetector {
    companion object {
        /** Fraction of baseline EAR below which the eye is counted "closed".
         *  0.75 = a 25% drop from the user's resting EAR. Typical blinks
         *  cut EAR by ~50%+ so this clears for any real blink; the 25%
         *  gap filters natural squint jitter. */
        const val CLOSED_RATIO = 0.75f
        /** Fraction of baseline EAR above which a latched-closed eye fires
         *  on reopen. 0.95 (not 1.0) because the EAR right after a blink
         *  can briefly overshoot or settle below baseline by a few percent
         *  — a 1.0 gate would miss the reopen frame on those users. */
        const val OPEN_RATIO = 0.95f

        const val MIN_CLOSED_FRAMES = 2
        const val CALIBRATION_FRAMES = 10

        /** Number of consecutive EAR samples that must all stay within
         *  [STABILITY_MAX_DELTA] of each other before the 10-frame
         *  calibration window begins. See companion-object kdoc at
         *  [STABILITY_MAX_DELTA] for the Dec 2026 opening-recovery
         *  calibration-poisoning failure this guards against. */
        const val STABILITY_WINDOW_FRAMES = 5

        /** Maximum |ΔEAR| between consecutive samples that still counts
         *  as "stable" for the pre-calibration gate. 0.01 is tight enough
         *  to reject the Dec 2026 session-12 opening-recovery trajectory
         *  (ear ramp 0.184→0.270 over ~290 ms, avg |Δ| ≈ 0.011) while
         *  loose enough not to block a user holding eyes comfortably open
         *  (steady-state EAR jitter sits well below 0.005 per frame on
         *  the Samsung S23U Dec 2026 captures). */
        const val STABILITY_MAX_DELTA = 0.01f

        // Diagnostic TAG. Verbose by default so a default logcat run
        // stays quiet; `adb logcat *:S OpenLivenessBlink:V` surfaces the
        // per-frame EAR when a user reports "I blinked and nothing
        // happened".
        private const val TAG = "OpenLivenessBlink"
    }

    private val neutralSamples = mutableListOf<Float>()
    private val stabilityBuffer = ArrayDeque<Float>()
    private var closedFrames = 0
    private var waitingForReopen = false

    /** Per-user open-eye EAR, 75th percentile of the first
     *  [CALIBRATION_FRAMES] valid samples. Null until calibration
     *  completes; exposed for test assertions (same pattern as
     *  [SmileDetector.neutralMouthWidth]). See class kdoc for why the
     *  75th percentile is used instead of the median. */
    val neutralEar: Float?
        get() = if (neutralSamples.size >= CALIBRATION_FRAMES) upperQuartile(neutralSamples) else null

    override val isCalibrated: Boolean
        get() = neutralSamples.size >= CALIBRATION_FRAMES

    // Nearest-rank 75th percentile: sort ascending, take the element at
    // index floor(0.75 × n). For n=10 that's sorted[7] — the 8th-smallest
    // of 10 samples, which is robust to up to 5 closed-eye outliers in
    // the window.
    private fun upperQuartile(xs: List<Float>): Float {
        val sorted = xs.sorted()
        val idx = ((sorted.size * 3) / 4).coerceAtMost(sorted.size - 1)
        return sorted[idx]
    }

    // Returns true once the trailing STABILITY_WINDOW_FRAMES EAR values
    // (including the one just passed) are all within STABILITY_MAX_DELTA
    // of each other. The gate uses max-min (not successive |Δ|) because a
    // slow ramp like Dec 2026 session-12 (ear 0.184 → 0.270) has
    // successive |Δ| ≈ 0.011 per frame — still-just-under a 0.01 single-
    // step gate — but max-min = 0.086, which an "all samples within
    // STABILITY_MAX_DELTA of the window min" check catches immediately.
    private fun isEarStable(ear: Float): Boolean {
        stabilityBuffer.addLast(ear)
        while (stabilityBuffer.size > STABILITY_WINDOW_FRAMES) {
            stabilityBuffer.removeFirst()
        }
        if (stabilityBuffer.size < STABILITY_WINDOW_FRAMES) return false
        val lo = stabilityBuffer.min()
        val hi = stabilityBuffer.max()
        return (hi - lo) <= STABILITY_MAX_DELTA
    }

    // Convenience for frame-counted detectors: callers that don't track
    // time can skip the timestamp arg. The sequencer always uses the
    // 2-arg interface form so the ignored arg stays consistent.
    fun update(landmarks: FaceLandmarks): Boolean = update(landmarks, 0.0)

    override fun update(landmarks: FaceLandmarks, timestamp: Double): Boolean {
        val eyeWidth = distance2D(landmarks[33], landmarks[133])
        if (eyeWidth <= 0f) {
            // Face-tracking loss (0-width eye = degenerate landmarks). Clear
            // the latch: holding `waitingForReopen` across lost frames would
            // let a lost-then-reacquired tracking gap fire a false blink on
            // the next open eye, which a sustained-closed-eye presentation
            // attack could exploit by nudging the camera off the face briefly.
            //
            // Calibration samples are NOT taken from degenerate frames
            // (we return before the sample add below), same guard as
            // SmileDetector — a zero-width sample would drag the baseline
            // toward 0 and open a trivial false-fire path.
            closedFrames = 0
            waitingForReopen = false
            // A tracking gap in the middle of the pre-calibration window
            // breaks the "stable for N consecutive frames" invariant;
            // discard the buffer so the next N frames after reacquisition
            // have to re-prove stability from scratch.
            stabilityBuffer.clear()
            android.util.Log.d(TAG, "eyeWidth=0 (tracking loss) — state reset")
            return false
        }
        val ear = distance2D(landmarks[159], landmarks[145]) / eyeWidth

        if (neutralSamples.size < CALIBRATION_FRAMES) {
            // Pre-stability gate: before the first calibration sample is
            // taken, require STABILITY_WINDOW_FRAMES consecutive EAR
            // samples all within STABILITY_MAX_DELTA of each other. This
            // rejects opening-recovery trajectories (the Dec 2026
            // session-12 failure: user had just blinked and their EAR
            // was monotonically climbing 0.184 → 0.270 across the
            // calibration window; 75th-percentile-of-ramp picked 0.259,
            // giving openAt > 0.246 — the reopen fire then needed EAR
            // above the user's own transient maximum, borderline-
            // unreachable). Once calibration has started we trust the
            // next 10 frames (~330 ms) to stay in the stable regime
            // because full blink cycles last longer than that.
            if (neutralSamples.isEmpty() && !isEarStable(ear)) {
                android.util.Log.d(TAG, "pre-calibration: ear=%.3f unstable (need %d-frame flat)".format(ear, STABILITY_WINDOW_FRAMES))
                return false
            }
            neutralSamples.add(ear)
            // Log.d (not Log.v) so logcat's chatty filter doesn't elide
            // the calibration trace.
            if (neutralSamples.size == CALIBRATION_FRAMES) {
                val baseline = neutralEar ?: 0f
                android.util.Log.d(TAG, "calibrated: baseline=%.3f → closedAt<%.3f, openAt>%.3f".format(
                    baseline, baseline * CLOSED_RATIO, baseline * OPEN_RATIO))
            } else {
                android.util.Log.d(TAG, "calibrating: ear=%.3f (sample %d/%d)".format(ear, neutralSamples.size, CALIBRATION_FRAMES))
            }
            return false
        }

        val baseline = neutralEar ?: return false
        if (baseline <= 0f) return false
        val closedAt = baseline * CLOSED_RATIO
        val openAt = baseline * OPEN_RATIO

        if (waitingForReopen) {
            if (ear > openAt) {
                android.util.Log.d(TAG, "FIRED (reopen): ear=%.3f > %.3f".format(ear, openAt))
                waitingForReopen = false
                closedFrames = 0
                return true
            }
            android.util.Log.d(TAG, "waiting for reopen: ear=%.3f (need > %.3f)".format(ear, openAt))
            return false
        }

        if (ear < closedAt) {
            closedFrames++
            if (closedFrames >= MIN_CLOSED_FRAMES) {
                waitingForReopen = true
                android.util.Log.d(TAG, "latched closed: ear=%.3f < %.3f, closedFrames=%d → waiting for reopen".format(ear, closedAt, closedFrames))
            } else {
                android.util.Log.d(TAG, "closed frame: ear=%.3f < %.3f, closedFrames=%d (need %d)".format(ear, closedAt, closedFrames, MIN_CLOSED_FRAMES))
            }
        } else {
            if (closedFrames > 0) android.util.Log.d(TAG, "open: ear=%.3f >= %.3f, closedFrames reset".format(ear, closedAt))
            else android.util.Log.d(TAG, "frame: ear=%.3f (closedAt<%.3f openAt>%.3f)".format(ear, closedAt, openAt))
            closedFrames = 0
        }
        return false
    }

    override fun reset() {
        neutralSamples.clear()
        stabilityBuffer.clear()
        closedFrames = 0
        waitingForReopen = false
    }
}

enum class GazeDirection { LEFT, RIGHT }

/**
 * LOOK_LEFT / LOOK_RIGHT — offset = (landmark[1].x − face_center_x) / face_width.
 * Face anchors are landmarks[234] and [454]; nose tip is landmark[1].
 * Fires after 3+ consecutive frames where the offset's **deviation from
 * the user's calibrated neutral** passes ±0.15 in the chosen direction.
 * 3 frames (≈100 ms at 30fps) filters out micro-head-sway without
 * rejecting an actual deliberate turn.
 *
 * Why calibrate (not use raw offset): a user whose head rests at a slight
 * tilt has a non-zero resting offset — e.g. nose at offset ≈ 0.12 from
 * center. A raw-offset threshold of ±0.15 is only 0.03 away from firing
 * on a tiny micro-flick, which on-device caused the first-step-accepts-
 * -without-motion failure reported in the screen-attack test session.
 * Calibrating the user's neutral offset over 10 frames and firing on
 * `(current − neutral)` restores the intended "deliberate ±0.15 turn"
 * semantics regardless of resting head pose. Median over the samples
 * (same H-4 rationale as BlinkDetector / SmileDetector) so an eager user
 * who starts turning during warmup can't poison the baseline and lock
 * themselves out of firing.
 *
 * Note on repeated firing: `consecutiveFrames` resets to 0 after a fire,
 * so holding a sustained turn can satisfy a *second* identical step after
 * another 3 frames. The sequencer never puts two same-direction steps in
 * a row, so this is dormant today; a future gesture list that does must
 * add a cooldown or require a neutral intermediate frame.
 */
class GazeDetector(val direction: GazeDirection) : GestureDetector {
    companion object {
        const val OFFSET_THRESHOLD = 0.15f
        const val MIN_CONSECUTIVE_FRAMES = 3
        const val CALIBRATION_FRAMES = 10

        /**
         * Frames discarded at the very top of [update] — no calibration
         * sample taken, no fire check. Mirrors [NodDetector.QUARANTINE_FRAMES]
         * and exists for the same reason, one step removed: when the
         * sequencer finishes a prior challenge (e.g. a nod or a smile) and
         * resets the next detector, the user's face is still physically
         * returning to a neutral pose for ~100 ms. If those transient
         * frames become the first calibration samples, [neutralOffset]
         * absorbs an off-neutral head tilt the user never intended — and
         * either (a) locks them out of firing a real turn or (b) false-
         * fires on the return-to-neutral motion itself. 3 frames at 30 fps
         * is ~100 ms, matching the Nod number by construction.
         */
        const val QUARANTINE_FRAMES = 3
        private const val TAG = "OpenLivenessGaze"
    }

    private val neutralSamples = mutableListOf<Float>()
    private var consecutiveFrames = 0
    private var framesSeen = 0

    /** Per-user neutral offset, median of the first [CALIBRATION_FRAMES]
     *  valid samples. Null until calibration completes; exposed for test
     *  assertions (same pattern as [BlinkDetector.neutralEar]). */
    val neutralOffset: Float?
        get() = if (neutralSamples.size >= CALIBRATION_FRAMES) median(neutralSamples) else null

    override val isCalibrated: Boolean
        get() = neutralSamples.size >= CALIBRATION_FRAMES

    private fun median(xs: List<Float>): Float {
        val sorted = xs.sorted()
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2]
            else (sorted[n / 2 - 1] + sorted[n / 2]) / 2f
    }

    fun update(landmarks: FaceLandmarks): Boolean = update(landmarks, 0.0)

    override fun update(landmarks: FaceLandmarks, timestamp: Double): Boolean {
        // Quarantine the first QUARANTINE_FRAMES frames entirely — don't
        // sample, don't advance any gate. See companion object kdoc for
        // the post-challenge settling motion this guards against.
        if (framesSeen < QUARANTINE_FRAMES) {
            framesSeen++
            android.util.Log.v(TAG, "quarantine: frame %d/%d discarded".format(framesSeen, QUARANTINE_FRAMES))
            return false
        }
        val faceCenterX = (landmarks[234].x + landmarks[454].x) / 2f
        val faceWidth = abs(landmarks[454].x - landmarks[234].x)
        if (faceWidth <= 0f) {
            // Face-tracking loss — do not sample for calibration (would
            // inject a 0.5 offset bias against the face-center) and clear
            // the consecutive-frame counter so a drop/reacquisition can't
            // chain a fire from stale pre-loss frames.
            consecutiveFrames = 0
            android.util.Log.v(TAG, "faceWidth=0 (tracking loss) — consecutive reset")
            return false
        }
        val offset = (landmarks[1].x - faceCenterX) / faceWidth

        if (neutralSamples.size < CALIBRATION_FRAMES) {
            // One-shot raw-landmark trace on the very first sample —
            // production logs on one device showed offset magnitudes in
            // the tens (|offset| ≫ 1.0) during Gaze warmup, which can
            // only come from faceWidth collapsing to near zero via
            // landmarks[234]/[454]. Logging the raw inputs once per
            // detector-lifetime pinpoints which coordinate is anomalous
            // without turning on the verbose per-frame stream.
            if (neutralSamples.isEmpty()) {
                android.util.Log.d(TAG, "raw $direction: lx=%.4f rx=%.4f noseX=%.4f faceWidth=%.4f offset=%+.4f".format(
                    landmarks[234].x, landmarks[454].x, landmarks[1].x, faceWidth, offset))
            }
            neutralSamples.add(offset)
            if (neutralSamples.size == CALIBRATION_FRAMES) {
                val neutral = neutralOffset ?: 0f
                android.util.Log.d(TAG, "calibrated $direction: neutral=%+.3f → fire when delta%s%.2f".format(
                    neutral, if (direction == GazeDirection.LEFT) "<-" else ">+", OFFSET_THRESHOLD))
            } else {
                android.util.Log.d(TAG, "calibrating $direction: offset=%+.3f (sample %d/%d)".format(offset, neutralSamples.size, CALIBRATION_FRAMES))
            }
            return false
        }

        val neutral = neutralOffset ?: return false
        val delta = offset - neutral

        val meets = when (direction) {
            GazeDirection.LEFT  -> delta < -OFFSET_THRESHOLD
            GazeDirection.RIGHT -> delta >  OFFSET_THRESHOLD
        }

        if (meets) {
            consecutiveFrames++
            if (consecutiveFrames >= MIN_CONSECUTIVE_FRAMES) {
                consecutiveFrames = 0
                android.util.Log.d(TAG, "FIRED $direction: delta=%+.3f (neutral=%+.3f, offset=%+.3f, threshold=%.2f)".format(
                    delta, neutral, offset, OFFSET_THRESHOLD))
                return true
            }
            android.util.Log.v(TAG, "progress $direction: delta=%+.3f, frames=%d/%d".format(delta, consecutiveFrames, MIN_CONSECUTIVE_FRAMES))
        } else {
            if (consecutiveFrames > 0) android.util.Log.v(TAG, "reset $direction: delta=%+.3f (needed %s%.2f)".format(
                delta, if (direction == GazeDirection.LEFT) "<-" else ">+", OFFSET_THRESHOLD))
            consecutiveFrames = 0
        }
        return false
    }

    override fun reset() {
        neutralSamples.clear()
        consecutiveFrames = 0
        framesSeen = 0
    }
}

/**
 * LOOK_LEFT / LOOK_RIGHT (iris-relative) — photo-hardened variant of
 * [GazeDetector]. Instead of measuring nose displacement relative to
 * face width (which MediaPipe reproduces for a yawed printed photo
 * because its 3D face model fits anything face-shaped), this measures
 * iris displacement within one eye socket:
 *
 *   per_eye_offset = (iris_x − eye_center_x) / eye_width
 *
 * The signal is the **ipsilateral** eye only: LEFT challenge reads
 * the left eye (33/133/468), RIGHT challenge reads the right eye
 * (263/362/473). Observed on-device: during an actual rightward gaze
 * the contralateral (left) iris landmark can snap to |L|>1.5 — a
 * MediaPipe misfit under extreme gaze — and corrupt a mean-of-both
 * signal. The ipsilateral eye tracks cleanly in both directions.
 *
 * Why this is more photo-resistant: under whole-head yaw, every eye
 * landmark rotates together so `iris_x − eye_center_x` stays near
 * zero even on a single eye. Only a real eye-pointing motion shifts
 * the ratio. Dropping the contralateral eye costs nothing here — a
 * flat photo doesn't produce coherent single-eye iris-within-socket
 * motion either.
 *
 * Fires when the ipsilateral iris offset is delta-shifted from the
 * per-user calibrated neutral by more than [OFFSET_THRESHOLD] in the
 * chosen direction for [MIN_CONSECUTIVE_FRAMES] frames.
 */
class IrisGazeDetector(val direction: GazeDirection) : GestureDetector {
    companion object {
        const val OFFSET_THRESHOLD = 0.06f
        const val MIN_CONSECUTIVE_FRAMES = 3
        const val CALIBRATION_FRAMES = 10
        const val QUARANTINE_FRAMES = 3

        // Eye-socket anchors + iris centers. Left = user's left eye
        // (MediaPipe convention — same side as [BlinkDetector]'s 33/133).
        const val LEFT_EYE_OUTER = 33
        const val LEFT_EYE_INNER = 133
        const val LEFT_IRIS_CENTER = 468
        const val RIGHT_EYE_OUTER = 263
        const val RIGHT_EYE_INNER = 362
        const val RIGHT_IRIS_CENTER = 473

        /** Minimum eye-corner span in normalized image units. Below this
         *  the socket is likely collapsed (blink mid-cycle or tracker
         *  loss) and the iris ratio is unreliable. Drop the frame rather
         *  than feed garbage into calibration or firing. */
        const val MIN_EYE_WIDTH = 0.01f

        private const val TAG = "OpenLivenessIrisGaze"
    }

    private val samples = mutableListOf<Float>()
    private var consecutiveFrames = 0
    private var framesSeen = 0

    /** Median ipsilateral baseline; null until calibration completes. */
    val neutralOffset: Float?
        get() = if (samples.size >= CALIBRATION_FRAMES) median(samples) else null

    override val isCalibrated: Boolean
        get() = samples.size >= CALIBRATION_FRAMES

    private fun median(xs: List<Float>): Float {
        val sorted = xs.sorted()
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2]
            else (sorted[n / 2 - 1] + sorted[n / 2]) / 2f
    }

    /** Per-eye iris offset; null if the socket is collapsed. */
    private fun eyeOffset(
        landmarks: FaceLandmarks,
        outerIdx: Int,
        innerIdx: Int,
        irisIdx: Int,
    ): Float? {
        val outer = landmarks[outerIdx].x
        val inner = landmarks[innerIdx].x
        val width = abs(outer - inner)
        if (width < MIN_EYE_WIDTH) return null
        val center = (outer + inner) / 2f
        return (landmarks[irisIdx].x - center) / width
    }

    private fun ipsilateralOffset(landmarks: FaceLandmarks): Float? = when (direction) {
        GazeDirection.LEFT  -> eyeOffset(landmarks, LEFT_EYE_OUTER, LEFT_EYE_INNER, LEFT_IRIS_CENTER)
        GazeDirection.RIGHT -> eyeOffset(landmarks, RIGHT_EYE_OUTER, RIGHT_EYE_INNER, RIGHT_IRIS_CENTER)
    }

    private fun contralateralOffset(landmarks: FaceLandmarks): Float? = when (direction) {
        GazeDirection.LEFT  -> eyeOffset(landmarks, RIGHT_EYE_OUTER, RIGHT_EYE_INNER, RIGHT_IRIS_CENTER)
        GazeDirection.RIGHT -> eyeOffset(landmarks, LEFT_EYE_OUTER, LEFT_EYE_INNER, LEFT_IRIS_CENTER)
    }

    fun update(landmarks: FaceLandmarks): Boolean = update(landmarks, 0.0)

    override fun update(landmarks: FaceLandmarks, timestamp: Double): Boolean {
        if (framesSeen < QUARANTINE_FRAMES) {
            framesSeen++
            android.util.Log.v(TAG, "quarantine: frame %d/%d discarded".format(framesSeen, QUARANTINE_FRAMES))
            return false
        }
        val signal = ipsilateralOffset(landmarks)
        val contra = contralateralOffset(landmarks) // diagnostic only
        if (signal == null) {
            // Ipsilateral socket collapsed (blink mid-cycle or tracker
            // glitch) — don't sample, don't advance. Resetting the
            // consecutive counter prevents a mid-challenge blink from
            // chaining stale pre-blink progress.
            consecutiveFrames = 0
            android.util.Log.v(TAG, "socket collapsed (ipsilateral=null) — consecutive reset")
            return false
        }

        if (samples.size < CALIBRATION_FRAMES) {
            if (samples.isEmpty()) {
                android.util.Log.d(TAG, "raw $direction: ipsilateral=%+.4f contralateral=%s".format(
                    signal, contra?.let { "%+.4f".format(it) } ?: "null"))
            }
            samples.add(signal)
            if (samples.size == CALIBRATION_FRAMES) {
                val n = neutralOffset ?: 0f
                android.util.Log.d(TAG, "calibrated $direction: neutral=%+.3f → fire when delta%s%.2f".format(
                    n, if (direction == GazeDirection.LEFT) "<-" else ">+", OFFSET_THRESHOLD))
            } else {
                android.util.Log.d(TAG, "calibrating $direction: ipsilateral=%+.3f (sample %d/%d)".format(
                    signal, samples.size, CALIBRATION_FRAMES))
            }
            return false
        }

        val n = neutralOffset ?: return false
        val delta = signal - n

        // DIAGNOSTIC (Dec 2026): per-frame signal + delta at Log.d so a
        // live-user failed session shows the actual peak delta reached vs
        // OFFSET_THRESHOLD. Contralateral eye is logged for visibility
        // but does not gate firing.
        android.util.Log.d(TAG, "frame $direction: ipsi=%+.3f contra=%s delta=%+.3f (threshold=%.2f)".format(
            signal, contra?.let { "%+.3f".format(it) } ?: "null", delta, OFFSET_THRESHOLD))

        val meets = when (direction) {
            GazeDirection.LEFT  -> delta < -OFFSET_THRESHOLD
            GazeDirection.RIGHT -> delta >  OFFSET_THRESHOLD
        }

        if (meets) {
            consecutiveFrames++
            if (consecutiveFrames >= MIN_CONSECUTIVE_FRAMES) {
                consecutiveFrames = 0
                android.util.Log.d(TAG, "FIRED $direction: delta=%+.3f (threshold=%.2f)".format(delta, OFFSET_THRESHOLD))
                return true
            }
            android.util.Log.d(TAG, "progress $direction: delta=%+.3f, frames=%d/%d".format(delta, consecutiveFrames, MIN_CONSECUTIVE_FRAMES))
        } else {
            if (consecutiveFrames > 0) android.util.Log.d(TAG, "reset $direction: delta=%+.3f".format(delta))
            consecutiveFrames = 0
        }
        return false
    }

    override fun reset() {
        samples.clear()
        consecutiveFrames = 0
        framesSeen = 0
    }
}

/**
 * SMILE — current_mouth_width > neutral_mouth_width × 1.2 for 5+ frames.
 *
 * mouth_width = distance(landmark[61], landmark[291]) (mouth corners).
 * neutral is the MEDIAN mouth_width across the first 10 post-quarantine
 * frames (H-4: eager user can't poison baseline).
 */
class SmileDetector : GestureDetector {
    companion object {
        const val WIDTH_MULTIPLIER = 1.2f
        const val MIN_CONSECUTIVE_FRAMES = 5
        const val CALIBRATION_FRAMES = 10

        /**
         * Frames discarded at the very top of [update] — no calibration
         * sample taken. Mirrors [NodDetector.QUARANTINE_FRAMES] for the
         * same reason one step removed: when the sequencer rotates from a
         * prior challenge (production logs showed Smile calibration
         * starting 19 ms after a Nod fire), the mouth corners are still
         * returning to a neutral pose. Those transient frames poisoned
         * the median baseline high enough to hide a real smile under the
         * 1.2× trigger, or low enough to false-fire the moment the mouth
         * fully relaxed. 3 frames at 30 fps is ~100 ms; keeps the floor
         * aligned with the Nod + Gaze quarantine.
         */
        const val QUARANTINE_FRAMES = 3
        private const val TAG = "OpenLivenessSmile"
    }

    private val neutralSamples = mutableListOf<Float>()
    private var consecutiveFrames = 0
    private var framesSeen = 0

    val neutralMouthWidth: Float?
        get() = if (neutralSamples.size >= CALIBRATION_FRAMES) median(neutralSamples) else null

    override val isCalibrated: Boolean
        get() = neutralSamples.size >= CALIBRATION_FRAMES

    private fun median(xs: List<Float>): Float {
        val sorted = xs.sorted()
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2]
            else (sorted[n / 2 - 1] + sorted[n / 2]) / 2f
    }

    fun update(landmarks: FaceLandmarks): Boolean = update(landmarks, 0.0)

    override fun update(landmarks: FaceLandmarks, timestamp: Double): Boolean {
        // Quarantine the first QUARANTINE_FRAMES frames entirely — don't
        // sample, don't advance any gate. See companion object kdoc for
        // the post-challenge settling motion this guards against.
        if (framesSeen < QUARANTINE_FRAMES) {
            framesSeen++
            android.util.Log.v(TAG, "quarantine: frame %d/%d discarded".format(framesSeen, QUARANTINE_FRAMES))
            return false
        }
        val mouthWidth = distance2D(landmarks[61], landmarks[291])

        if (neutralSamples.size < CALIBRATION_FRAMES) {
            // Skip degenerate frames (face lost, zero-width mouth). Including
            // them would drag the baseline toward 0, after which the 1.2×
            // trigger would fire on any normal mouth motion — a false pass.
            if (mouthWidth <= 0f) {
                android.util.Log.v(TAG, "skip calibrating sample: mouthWidth=0 (face lost)")
                return false
            }
            neutralSamples.add(mouthWidth)
            if (neutralSamples.size == CALIBRATION_FRAMES) {
                val neutral = neutralMouthWidth ?: 0f
                android.util.Log.d(TAG, "calibrated: baseline=%.3f → fireAt>%.3f".format(
                    neutral, neutral * WIDTH_MULTIPLIER))
            } else {
                android.util.Log.d(TAG, "calibrating: mouth=%.3f (sample %d/%d)".format(mouthWidth, neutralSamples.size, CALIBRATION_FRAMES))
            }
            return false
        }

        val neutral = neutralMouthWidth ?: return false
        if (neutral <= 0f) return false
        val ratio = mouthWidth / neutral
        val fireAt = neutral * WIDTH_MULTIPLIER

        if (mouthWidth > fireAt) {
            consecutiveFrames++
            if (consecutiveFrames >= MIN_CONSECUTIVE_FRAMES) {
                consecutiveFrames = 0
                android.util.Log.d(TAG, "FIRED: mouth=%.3f > %.3f (ratio=%.2fx)".format(
                    mouthWidth, fireAt, ratio))
                return true
            }
            android.util.Log.v(TAG, "progress: mouth=%.3f > %.3f, frames=%d/%d".format(mouthWidth, fireAt, consecutiveFrames, MIN_CONSECUTIVE_FRAMES))
        } else {
            if (consecutiveFrames > 0) android.util.Log.v(TAG, "reset: mouth=%.3f <= %.3f (ratio=%.2fx)".format(mouthWidth, fireAt, ratio))
            consecutiveFrames = 0
        }
        return false
    }

    override fun reset() {
        neutralSamples.clear()
        consecutiveFrames = 0
        framesSeen = 0
    }
}

/**
 * NOD — pitch proxy = (chin.y − forehead.y) / face_width. Fires when
 * (max − min) of the proxy within a 1-second window exceeds the threshold.
 * We use a vertical-delta proxy rather than a true atan2 pitch because
 * MediaPipe's z coordinate is a weak depth estimate on 2D camera feeds.
 *
 * Face-width normalization (H-3): the raw y-delta scales with the user's
 * distance from the camera — a close user's face spans ~0.6 of image
 * height, a far user's ~0.2, so a fixed-threshold-in-raw-coords clears
 * trivially for close users and may never clear for far ones. Dividing
 * by face_width (horizontal anchor-to-anchor) cancels the distance factor
 * because both numerator and denominator shrink together as the user
 * moves away. The threshold is now interpreted as "fraction of face
 * width"; frames with a degenerate face_width (<=0) are dropped so we
 * don't divide by zero.
 */
class NodDetector : GestureDetector {
    companion object {
        /** Threshold in units of face-widths. ~0.15 face-widths of
         *  normalized pitch-proxy change inside the 1s window ≈ a
         *  deliberate head nod across user-camera distances. */
        const val PITCH_DELTA_THRESHOLD = 0.15f
        const val WINDOW_SECONDS = 1.0

        /**
         * Hard cap on buffer size. The window filter alone is not enough:
         * non-monotonic or backward-moving timestamps (resumed app, clock
         * jump, same-timestamp frame storm) can keep every sample under
         * the cutoff forever. 240 ≈ 4s at 60fps, comfortably past the 1s
         * window; large enough that normal operation never trims.
         */
        const val MAX_SAMPLES = 240

        /**
         * Minimum samples required in the buffer before a fire is
         * allowed. BlinkDetector / SmileDetector / GazeDetector each have
         * a 10-frame calibration window; NodDetector had none — a burst
         * of 2 samples spanning 0.3s could fire if their pitch delta
         * cleared the threshold, which on-device caused the first-step-
         * -accepts-without-motion failure (camera settling + face re-
         * -acquisition jitter in the first 300ms produced a >0.15 raw
         * pitch delta from nothing). 10 samples at 30fps ≈ 333ms —
         * matches the sibling detectors' warmup cost.
         */
        const val MIN_WARMUP_SAMPLES = 10

        /**
         * Minimum elapsed time between the oldest and newest buffer
         * sample before fire is allowed. Guards the same path from a
         * same-timestamp storm: MIN_WARMUP_SAMPLES alone would be
         * satisfied by 10 frames that all share one timestamp, so a
         * hostile adapter could still produce a zero-time fire. 500 ms
         * is half the 1s detection window — enough to stabilize but
         * still leaves budget for a deliberate nod inside the step.
         */
        const val MIN_WARMUP_SPAN_SECONDS = 0.5

        /**
         * Frames discarded at the very top of the pipeline — no buffer
         * append, no fire. MediaPipe's post-face-DETECTED output has
         * unstable landmarks in the first ~100 ms: production logs showed
         * NOD firing with delta=1.186 (8× threshold) before any user
         * motion, driven by garbage pitch values on frames 1–2. Those
         * garbage frames pass the faceWidth>0 tracking-loss check (landmarks
         * are present, just wrong), so the existing gate doesn't catch
         * them; once in the buffer they survive the warmup gate and
         * poison max/min forever. 3 frames ≈ 100 ms at 30 fps.
         */
        const val QUARANTINE_FRAMES = 3

        private const val TAG = "OpenLivenessNod"
    }

    private data class Sample(val timestamp: Double, val pitch: Float)
    // ArrayDeque instead of ArrayList: `removeFirst()` is O(1), which
    // matters under adversarial cap-trim pressure (same-timestamp storm,
    // backward-walking timestamps). On ArrayList, `removeAt(0)` is O(n)
    // and the cap-trim loop degraded to O(n²) per burst.
    private val buffer: ArrayDeque<Sample> = ArrayDeque()
    private var framesSeen: Int = 0

    override fun update(landmarks: FaceLandmarks, timestamp: Double): Boolean {
        // Quarantine the first QUARANTINE_FRAMES frames entirely — don't
        // compute, don't buffer, don't advance any gate. See companion
        // object kdoc for the production failure this guards against.
        if (framesSeen < QUARANTINE_FRAMES) {
            framesSeen++
            android.util.Log.v(TAG, "quarantine: frame %d/%d discarded".format(framesSeen, QUARANTINE_FRAMES))
            return false
        }
        // Face width = horizontal distance between the two face anchors
        // (same reference used by GazeDetector for consistency). Drop
        // degenerate frames (face lost) so a zero-width frame doesn't
        // divide by zero or inject a bogus sample into the window.
        val faceWidth = abs(landmarks[454].x - landmarks[234].x)
        if (faceWidth <= 0f) {
            android.util.Log.v(TAG, "faceWidth=0 (tracking loss)")
            return false
        }
        val pitch = (landmarks[152].y - landmarks[10].y) / faceWidth
        buffer.addLast(Sample(timestamp, pitch))
        val cutoff = timestamp - WINDOW_SECONDS
        buffer.removeAll { it.timestamp < cutoff }
        // Belt-and-suspenders bound after the window filter so a hostile
        // or buggy stream can't retain unbounded samples (see MAX_SAMPLES).
        // O(1) per removal on ArrayDeque.
        while (buffer.size > MAX_SAMPLES) buffer.removeFirst()

        // Warmup gate: require enough samples AND enough timespan before
        // fire is allowed. Prevents camera-settling / face re-acquisition
        // jitter in the first ~300 ms from producing a spurious 0.15
        // pitch delta without any real head motion.
        if (buffer.size < MIN_WARMUP_SAMPLES) {
            android.util.Log.v(TAG, "warmup: samples=%d/%d".format(buffer.size, MIN_WARMUP_SAMPLES))
            return false
        }
        val span = buffer.last().timestamp - buffer.first().timestamp
        if (span < MIN_WARMUP_SPAN_SECONDS) {
            android.util.Log.v(TAG, "warmup: span=%.3fs < %.3fs".format(span, MIN_WARMUP_SPAN_SECONDS))
            return false
        }

        val minP = buffer.minOfOrNull { it.pitch } ?: return false
        val maxP = buffer.maxOfOrNull { it.pitch } ?: return false
        val delta = maxP - minP
        if (delta > PITCH_DELTA_THRESHOLD) {
            buffer.clear()
            android.util.Log.d(TAG, "FIRED: delta=%.3f (threshold=%.2f)".format(delta, PITCH_DELTA_THRESHOLD))
            return true
        }
        android.util.Log.v(TAG, "pitch=%.3f, delta=%.3f (need > %.2f, buffer=%d)".format(pitch, delta, PITCH_DELTA_THRESHOLD, buffer.size))
        return false
    }

    override fun reset() {
        buffer.clear()
        framesSeen = 0
    }

    override val isCalibrated: Boolean
        get() {
            // Nod's "ready to fire" gate is the same compound condition the
            // update() path enforces: enough samples AND enough time-span.
            // Guarded by the size check so first/last are safe to read.
            if (buffer.size < MIN_WARMUP_SAMPLES) return false
            val span = buffer.last().timestamp - buffer.first().timestamp
            return span >= MIN_WARMUP_SPAN_SECONDS
        }

    // Test-only hook: pins that the cap holds under adversarial timestamp
    // inputs. `internal` keeps this off the public ABI while still visible
    // to the test module. Not for production reads — the buffer's shape
    // is an implementation detail that may change (e.g., ring buffer).
    internal val bufferSizeForTest: Int get() = buffer.size
}
