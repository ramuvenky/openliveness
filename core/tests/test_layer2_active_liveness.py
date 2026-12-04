"""Layer 2 active liveness parity tests.

Builds synthetic landmark sequences and runs them through the
per-challenge detectors. Thresholds and indices must match the Kotlin
and Swift mirrors — a drift here means a user who passes on Android
could fail on the server re-run.
"""

from __future__ import annotations

import pytest

from core.algorithms.layer2_active_liveness import (
    BlinkDetector,
    Challenge,
    EXPECTED_LANDMARK_COUNT,
    GAZE_CALIBRATION_FRAMES,
    GAZE_QUARANTINE_FRAMES,
    GazeDetector,
    GazeDirection,
    IRIS_GAZE_CALIBRATION_FRAMES,
    IRIS_GAZE_QUARANTINE_FRAMES,
    IrisGazeDetector,
    NOD_MIN_WARMUP_SAMPLES,
    NOD_MIN_WARMUP_SPAN_SECONDS,
    NOD_QUARANTINE_FRAMES,
    NodDetector,
    SMILE_CALIBRATION_FRAMES,
    SMILE_QUARANTINE_FRAMES,
    SmileDetector,
    detect_challenge,
)


def _frame(positions):
    frame = [(0.0, 0.0)] * EXPECTED_LANDMARK_COUNT
    for idx, xy in positions.items():
        frame[idx] = xy
    return frame


# ---- BLINK ---------------------------------------------------------------

def _eye_frame(ear: float):
    """Build a frame whose EAR = eye_height / eye_width matches `ear`.
    Eye width is landmarks 33↔133; eye height is 159↔145."""
    eye_width = 0.08  # realistic normalized eye width
    eye_height = ear * eye_width
    return _frame({
        33: (0.4, 0.3),
        133: (0.4 + eye_width, 0.3),
        159: (0.4 + eye_width / 2, 0.3),
        145: (0.4 + eye_width / 2, 0.3 + eye_height),
    })


def test_blink_fires_on_close_then_reopen():
    detector = BlinkDetector()
    # Open eye (above both thresholds).
    assert detector.update(_eye_frame(0.3)) is False
    # Two consecutive closed frames.
    assert detector.update(_eye_frame(0.1)) is False
    assert detector.update(_eye_frame(0.1)) is False
    # Reopen above OPEN_THRESHOLD → fire.
    assert detector.update(_eye_frame(0.3)) is True


def test_blink_single_closed_frame_does_not_fire():
    detector = BlinkDetector()
    detector.update(_eye_frame(0.1))  # one closed frame
    assert detector.update(_eye_frame(0.3)) is False


def test_blink_face_tracking_loss_clears_latch():
    """Zero-width eye = face tracking loss. The latch must clear so a
    recovered frame can't fire a fake blink."""
    detector = BlinkDetector()
    detector.update(_eye_frame(0.1))
    detector.update(_eye_frame(0.1))  # waiting_for_reopen=True
    # Face tracking loss.
    bad = _frame({33: (0.4, 0.3), 133: (0.4, 0.3)})  # zero eye width
    detector.update(bad)
    # Now an open frame must NOT fire — the state was cleared.
    assert detector.update(_eye_frame(0.3)) is False


# ---- GAZE ----------------------------------------------------------------

def _gaze_frame(offset_fraction: float):
    """Build a frame where (nose.x - center) / face_width = offset_fraction."""
    face_left_x = 0.3
    face_right_x = 0.7
    face_width = face_right_x - face_left_x
    center_x = (face_left_x + face_right_x) / 2
    nose_x = center_x + offset_fraction * face_width
    return _frame({
        1: (nose_x, 0.5),
        234: (face_left_x, 0.5),
        454: (face_right_x, 0.5),
    })


def _warmup_gaze(detector: GazeDetector, neutral_offset: float = 0.0) -> None:
    """Pass the quarantine, then push GAZE_CALIBRATION_FRAMES neutral frames
    so the detector's median neutral offset is established. Subsequent
    update() calls are then evaluated against this baseline, mirroring the
    Kotlin warmupGaze helper in Layer2ActiveLivenessTest.kt."""
    for _ in range(GAZE_QUARANTINE_FRAMES):
        assert detector.update(_gaze_frame(neutral_offset)) is False
    for _ in range(GAZE_CALIBRATION_FRAMES):
        assert detector.update(_gaze_frame(neutral_offset)) is False


def test_gaze_left_fires_after_three_frames():
    detector = GazeDetector(GazeDirection.LEFT)
    _warmup_gaze(detector)
    frames = [_gaze_frame(-0.2) for _ in range(3)]
    results = [detector.update(f) for f in frames]
    assert results == [False, False, True]


def test_gaze_right_requires_consecutive_frames():
    detector = GazeDetector(GazeDirection.RIGHT)
    _warmup_gaze(detector)
    # Interleave past-threshold and neutral frames — the counter resets
    # on every miss, so no three-in-a-row means no fire.
    frames = [
        _gaze_frame(0.2),
        _gaze_frame(0.0),
        _gaze_frame(0.2),
        _gaze_frame(0.0),
    ]
    assert all(detector.update(f) is False for f in frames)


def test_gaze_does_not_fire_on_resting_off_center_head():
    """Primary bug: before calibration, a user whose resting head sits at
    offset 0.12 (just below the 0.15 threshold) could fire LOOK_LEFT with a
    tiny micro-flick. Calibration anchors the baseline to the user's
    actual neutral so only deviation from that neutral counts."""
    detector = GazeDetector(GazeDirection.LEFT)
    # Calibrate at a non-zero resting offset — the user's natural posture.
    _warmup_gaze(detector, neutral_offset=0.12)
    # A tiny flick below the raw threshold absolute value must NOT fire,
    # because the delta from the 0.12 baseline is only ~0.02.
    frames = [_gaze_frame(0.10) for _ in range(3)]
    results = [detector.update(f) for f in frames]
    assert results == [False, False, False]


def test_gaze_calibration_uses_median_that_ignores_minority_outliers():
    """H-4 parity: an eager user who turns during warmup can't poison the
    baseline. Median of 7 relaxed + 3 skewed samples is the relaxed value."""
    detector = GazeDetector(GazeDirection.LEFT)
    # Pass quarantine first so the 7 / 3 split lands in calibration slots.
    for _ in range(GAZE_QUARANTINE_FRAMES):
        detector.update(_gaze_frame(0.0))
    for _ in range(7):
        detector.update(_gaze_frame(0.0))
    for _ in range(3):
        detector.update(_gaze_frame(-0.3))  # turning during calibration
    assert detector.neutral_offset == pytest.approx(0.0)


def test_gaze_skips_zero_face_width_calibration_samples():
    """Face-tracking loss during calibration must not contribute degenerate
    samples to the neutral baseline; the detector only counts valid frames."""
    detector = GazeDetector(GazeDirection.LEFT)
    # Burn the quarantine with valid neutral frames so it doesn't eat any
    # of the face-lost frames below.
    for _ in range(GAZE_QUARANTINE_FRAMES):
        detector.update(_gaze_frame(0.0))
    bad = _frame({1: (0.5, 0.5), 234: (0.4, 0.5), 454: (0.4, 0.5)})  # width=0
    # Ten bad frames: calibration must not complete.
    for _ in range(GAZE_CALIBRATION_FRAMES):
        assert detector.update(bad) is False
    assert detector.neutral_offset is None


def test_gaze_quarantines_first_frames_without_sampling():
    """Mirrors Kotlin: a transient off-neutral pose in the first
    GAZE_QUARANTINE_FRAMES frames (settling motion from a prior challenge)
    must not be absorbed into the median neutral offset."""
    detector = GazeDetector(GazeDirection.LEFT)
    # Transient pose during quarantine: nose at offset -0.3.
    for _ in range(GAZE_QUARANTINE_FRAMES):
        assert detector.update(_gaze_frame(-0.3)) is False
    # Exactly CALIBRATION_FRAMES clean neutral frames afterwards — median
    # must be 0, not shifted by the quarantined transient frames.
    for _ in range(GAZE_CALIBRATION_FRAMES):
        detector.update(_gaze_frame(0.0))
    assert detector.neutral_offset == pytest.approx(0.0)


# ---- IRIS GAZE (prototype) -----------------------------------------------

def _iris_frame(
    left_iris_offset: float,
    right_iris_offset: float,
    *,
    left_eye_outer_x: float = 0.30,
    left_eye_inner_x: float = 0.38,
    right_eye_inner_x: float = 0.62,
    right_eye_outer_x: float = 0.70,
    nose_x: float = 0.50,
    face_left_x: float = 0.20,
    face_right_x: float = 0.80,
):
    """Build a frame with per-eye iris offsets (signed ratio of eye width)
    and matching face anchors. Used to drive IrisGazeDetector; the nose +
    face anchors are populated so the SAME frame can be fed through the
    regular GazeDetector in rigid-body tests below."""
    left_eye_width = left_eye_inner_x - left_eye_outer_x
    right_eye_width = right_eye_outer_x - right_eye_inner_x
    left_eye_center = (left_eye_outer_x + left_eye_inner_x) / 2
    right_eye_center = (right_eye_inner_x + right_eye_outer_x) / 2
    left_iris_x = left_eye_center + left_iris_offset * left_eye_width
    right_iris_x = right_eye_center + right_iris_offset * right_eye_width
    return _frame({
        1: (nose_x, 0.5),
        33: (left_eye_outer_x, 0.35),
        133: (left_eye_inner_x, 0.35),
        263: (right_eye_outer_x, 0.35),
        362: (right_eye_inner_x, 0.35),
        468: (left_iris_x, 0.35),
        473: (right_iris_x, 0.35),
        234: (face_left_x, 0.5),
        454: (face_right_x, 0.5),
    })


def _warmup_iris_gaze(
    detector: IrisGazeDetector,
    left_neutral: float = 0.0,
    right_neutral: float = 0.0,
) -> None:
    """Pass quarantine + calibration with the given neutral per-eye offsets."""
    for _ in range(IRIS_GAZE_QUARANTINE_FRAMES):
        assert detector.update(_iris_frame(left_neutral, right_neutral)) is False
    for _ in range(IRIS_GAZE_CALIBRATION_FRAMES):
        assert detector.update(_iris_frame(left_neutral, right_neutral)) is False


def test_iris_gaze_left_fires_after_three_frames():
    """Deliberate eye motion: both irises shift inside their sockets."""
    detector = IrisGazeDetector(GazeDirection.LEFT)
    _warmup_iris_gaze(detector)
    frames = [_iris_frame(-0.10, -0.10) for _ in range(3)]
    results = [detector.update(f) for f in frames]
    assert results == [False, False, True]


def test_iris_gaze_whole_head_yaw_does_not_fire():
    """THE photo-resistance guarantee: a rigid-body yaw of the whole face
    (nose + face anchors shifted together with the eye sockets) leaves the
    iris-within-socket ratio unchanged, so the detector MUST NOT fire.

    This is the attack path a printed photo exploits against the regular
    GazeDetector: MediaPipe's 3D face model synthesizes a yawed-head
    landmark set from the rotated photo, and the nose-vs-face-width ratio
    changes exactly like a real head yaw. The iris variant is immune
    because it reads only landmarks WITHIN each eye socket."""
    detector = IrisGazeDetector(GazeDirection.LEFT)
    _warmup_iris_gaze(detector)
    # Simulate rigid-body yaw: everything shifts left by 0.1 in image coords.
    # The regular GazeDetector would see nose offset drop from 0 → past −0.15
    # and fire. The iris detector sees per-eye offsets stay at 0.
    yawed = [
        _iris_frame(
            left_iris_offset=0.0,
            right_iris_offset=0.0,
            left_eye_outer_x=0.30 - 0.10,
            left_eye_inner_x=0.38 - 0.10,
            right_eye_inner_x=0.62 - 0.10,
            right_eye_outer_x=0.70 - 0.10,
            nose_x=0.50 - 0.10,
            face_left_x=0.20,
            face_right_x=0.80,
        )
        for _ in range(10)
    ]
    assert all(detector.update(f) is False for f in yawed)


def test_iris_gaze_quarantines_first_frames_without_sampling():
    """A transient off-neutral iris pose in the first quarantine frames
    (settling motion from a prior challenge) must not be absorbed into the
    median neutral baseline."""
    detector = IrisGazeDetector(GazeDirection.LEFT)
    for _ in range(IRIS_GAZE_QUARANTINE_FRAMES):
        assert detector.update(_iris_frame(-0.3, -0.3)) is False
    for _ in range(IRIS_GAZE_CALIBRATION_FRAMES):
        detector.update(_iris_frame(0.0, 0.0))
    assert detector.neutral_offset == pytest.approx(0.0)


def test_iris_gaze_calibrates_off_center_rest_pose():
    """Some users rest with eyes slightly deflected — calibration should
    anchor to that neutral so only the delta counts, not the absolute."""
    detector = IrisGazeDetector(GazeDirection.LEFT)
    _warmup_iris_gaze(detector, left_neutral=0.05, right_neutral=0.05)
    # A tiny inward flick below the 0.06 delta threshold from a 0.05 rest
    # must NOT fire; delta = −0.02.
    frames = [_iris_frame(0.03, 0.03) for _ in range(3)]
    results = [detector.update(f) for f in frames]
    assert results == [False, False, False]


def test_iris_gaze_socket_collapse_resets_consecutive():
    """A mid-challenge blink collapses the eye socket (|outer-inner|<min).
    The detector must skip the frame AND reset the consecutive counter so
    the user's post-blink progress starts fresh instead of chaining stale
    pre-blink firing samples."""
    detector = IrisGazeDetector(GazeDirection.LEFT)
    _warmup_iris_gaze(detector)
    # Two past-threshold frames, then a collapsed socket, then a third
    # past-threshold frame. MUST NOT fire — the collapse resets the counter.
    detector.update(_iris_frame(-0.10, -0.10))
    detector.update(_iris_frame(-0.10, -0.10))
    collapsed = _frame({
        1: (0.5, 0.5),
        33: (0.4, 0.35), 133: (0.4, 0.35),   # eye width = 0
        263: (0.6, 0.35), 362: (0.6, 0.35),  # eye width = 0
        468: (0.4, 0.35), 473: (0.6, 0.35),
        234: (0.2, 0.5), 454: (0.8, 0.5),
    })
    assert detector.update(collapsed) is False
    assert detector.update(_iris_frame(-0.10, -0.10)) is False


# ---- SMILE ---------------------------------------------------------------

def _smile_frame(mouth_width: float):
    """Mouth corners landmarks 61↔291."""
    return _frame({
        61: (0.5 - mouth_width / 2, 0.6),
        291: (0.5 + mouth_width / 2, 0.6),
    })


def test_smile_calibrates_then_fires_above_multiplier():
    detector = SmileDetector()
    for _ in range(SMILE_QUARANTINE_FRAMES):
        assert detector.update(_smile_frame(0.08)) is False
    # 10 neutral calibration frames.
    for _ in range(SMILE_CALIBRATION_FRAMES):
        assert detector.update(_smile_frame(0.08)) is False
    # Now five frames at > 1.2x neutral.
    wide = 0.08 * 1.5
    results = [detector.update(_smile_frame(wide)) for _ in range(5)]
    assert results == [False, False, False, False, True]


def test_smile_median_baseline_resists_eager_calibration():
    """H-4 fix: median baseline. A user who smiles for 4 of 10 calibration
    frames must not drag the baseline up — the median picks the relaxed
    middle value."""
    detector = SmileDetector()
    for _ in range(SMILE_QUARANTINE_FRAMES):
        detector.update(_smile_frame(0.08))
    # 6 relaxed + 4 smiley during calibration.
    for _ in range(6):
        detector.update(_smile_frame(0.08))
    for _ in range(4):
        detector.update(_smile_frame(0.14))  # smile during calibration
    # Baseline should be the median of these 10 → one of the relaxed
    # 0.08 values (median of sorted = 0.08).
    assert detector.neutral_mouth_width == pytest.approx(0.08)


def test_smile_quarantines_first_frames_without_sampling():
    """Mirrors Kotlin + Nod quarantine: transient wide-mouth samples in the
    first SMILE_QUARANTINE_FRAMES (post-nod settling motion) must not
    poison the median baseline."""
    detector = SmileDetector()
    # Transient pose during quarantine: wide mouth.
    for _ in range(SMILE_QUARANTINE_FRAMES):
        assert detector.update(_smile_frame(0.14)) is False
    # Exactly CALIBRATION_FRAMES clean neutral frames afterwards — median
    # must be 0.08, not biased up by the quarantined wide samples.
    for _ in range(SMILE_CALIBRATION_FRAMES):
        detector.update(_smile_frame(0.08))
    assert detector.neutral_mouth_width == pytest.approx(0.08)


# ---- NOD -----------------------------------------------------------------

def _nod_frame(chin_y: float, forehead_y: float = 0.2):
    return _frame({
        152: (0.5, chin_y),
        10: (0.5, forehead_y),
        234: (0.3, 0.5),
        454: (0.7, 0.5),
    })


def _warmup_nod(detector: NodDetector, start_t: float = 0.0) -> float:
    """Pass quarantine, then push NOD_MIN_WARMUP_SAMPLES neutral chin-y
    samples spanning NOD_MIN_WARMUP_SPAN_SECONDS so both warmup gates are
    satisfied. Returns the timestamp of the last pushed frame so the
    caller can continue the series forward. Mirrors the Kotlin warmupNod
    helper."""
    # Quarantine frames are discarded by the detector and don't advance
    # the buffer or any gate, so their timestamps are arbitrary.
    for _ in range(NOD_QUARANTINE_FRAMES):
        assert detector.update(_nod_frame(0.7), timestamp=start_t) is False
    # Spread N samples evenly across the required span, +1ms slack on the
    # last to cross the exclusive threshold.
    step = NOD_MIN_WARMUP_SPAN_SECONDS / (NOD_MIN_WARMUP_SAMPLES - 1)
    t = start_t
    for i in range(NOD_MIN_WARMUP_SAMPLES):
        assert detector.update(_nod_frame(0.7), timestamp=t) is False
        if i < NOD_MIN_WARMUP_SAMPLES - 1:
            t += step
    # Nudge forward 1ms so the span is strictly > the threshold.
    t += 0.001
    return t


def test_nod_fires_within_one_second_window():
    detector = NodDetector()
    t = _warmup_nod(detector)
    # After warmup, a chin move producing > 0.15 face-widths delta must fire.
    # face_width = 0.4; warmup chin at 0.7 (pitch=1.25); jump to 0.8 (pitch=1.5).
    assert detector.update(_nod_frame(0.8), timestamp=t) is True


def test_nod_stale_samples_outside_window_dropped():
    detector = NodDetector()
    t = _warmup_nod(detector)
    # 2s after warmup end, all warmup samples are outside the 1s window and
    # a new chin position alone can't establish a delta > threshold.
    assert detector.update(_nod_frame(0.8), timestamp=t + 2.0) is False


def test_nod_does_not_fire_on_face_lost_reacquired_jitter_in_first_frames():
    """Face-tracking jitter in the first few frames (~300 ms) must not fire
    — quarantine drops the first NOD_QUARANTINE_FRAMES, and the warmup gate
    requires NOD_MIN_WARMUP_SAMPLES samples AND NOD_MIN_WARMUP_SPAN_SECONDS
    of real time thereafter. This is the spurious-nod path that fired at
    delta=1.186 pre-fix."""
    detector = NodDetector()
    # Nine samples over 240 ms — quarantine drops first 3, remaining 6 are
    # below the sample floor.
    results = []
    for i in range(9):
        chin = 0.7 if i % 2 == 0 else 0.85  # oscillating > threshold
        results.append(detector.update(_nod_frame(chin), timestamp=i * 0.03))
    assert all(r is False for r in results)


def test_nod_does_not_fire_with_fewer_than_min_warmup_samples():
    """Sample-count gate alone: span can be huge, but if the buffer holds
    fewer than NOD_MIN_WARMUP_SAMPLES samples, no fire."""
    detector = NodDetector()
    # Pass the quarantine so these samples reach the buffer.
    for _ in range(NOD_QUARANTINE_FRAMES):
        assert detector.update(_nod_frame(0.7), timestamp=0.0) is False
    # Only 3 buffered samples but spanning 0.8 s — still below the sample gate.
    assert detector.update(_nod_frame(0.7), timestamp=0.0) is False
    assert detector.update(_nod_frame(0.85), timestamp=0.4) is False
    assert detector.update(_nod_frame(0.7), timestamp=0.8) is False


def test_nod_does_not_fire_when_span_below_min_warmup_span_seconds():
    """Span gate alone: 10 samples packed into 200 ms — count gate passes
    but the real-time span is below NOD_MIN_WARMUP_SPAN_SECONDS, so no fire."""
    detector = NodDetector()
    for _ in range(NOD_QUARANTINE_FRAMES):
        assert detector.update(_nod_frame(0.7), timestamp=0.0) is False
    for i in range(NOD_MIN_WARMUP_SAMPLES):
        chin = 0.7 if i % 2 == 0 else 0.85
        assert detector.update(_nod_frame(chin), timestamp=i * 0.02) is False


def test_nod_quarantines_first_frames_regardless_of_pitch_delta():
    """Production root-cause guard — the delta=1.186 first-frames fire.
    Garbage pitch samples in the first NOD_QUARANTINE_FRAMES frames must
    be dropped BEFORE the buffer, not after, so they can't poison max/min
    once the warmup gates open."""
    detector = NodDetector()
    # Alternating extreme chin positions would blow past 0.15 easily if
    # they reached the buffer.
    for i in range(NOD_QUARANTINE_FRAMES):
        chin = 0.1 if i % 2 == 0 else 0.95
        assert detector.update(_nod_frame(chin), timestamp=i * 0.01) is False
    # Buffer should still be empty — quarantined frames are not appended.
    assert len(detector._buffer) == 0


# ---- top-level detect_challenge -----------------------------------------

def test_detect_challenge_runs_blink_end_to_end():
    frames = [
        _eye_frame(0.3),   # open
        _eye_frame(0.1),   # closing
        _eye_frame(0.1),   # closed
        _eye_frame(0.3),   # reopened → fire
    ]
    assert detect_challenge(frames, Challenge.BLINK) is True


def test_detect_challenge_runs_nod_requires_timestamps():
    with pytest.raises(ValueError):
        detect_challenge([_nod_frame(0.7)], Challenge.NOD)
