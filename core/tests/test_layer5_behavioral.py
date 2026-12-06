"""Layer 5 behavioral parity tests."""

from __future__ import annotations

from core.algorithms.layer5_behavioral import (
    DISPLACEMENT_NATURAL_UPPER,
    DISPLACEMENT_SUSPICIOUS_UPPER,
    MICRO_MOVEMENT_WINDOW_FRAMES,
    MICROSACCADE_VELOCITY_THRESHOLD,
    NOSE_BRIDGE_INDICES,
    SCORE_EXCESSIVE,
    SCORE_NATURAL,
    _score_for_mean_displacement,
    detect_microsaccades,
    micro_movement_score,
)

# Enough indices for both nose-bridge (max 10) and left iris (max 472).
_MIN_LANDMARK_COUNT = 478

# Canonical neutral positions for every landmark Layer 5 reads. Mirrors
# `_CANONICAL_LANDMARKS` in `generate_golden_fixtures.py` and the
# `canonical` map in `Layer5BehavioralTest.kt`.
_CANONICAL_LANDMARKS: dict[int, tuple[float, float]] = {
    1:   (0.50, 0.45),
    6:   (0.50, 0.40),
    8:   (0.50, 0.42),
    9:   (0.50, 0.44),
    10:  (0.50, 0.30),
    13:  (0.50, 0.60),
    14:  (0.50, 0.62),
    33:  (0.35, 0.50),
    133: (0.45, 0.50),
    263: (0.65, 0.50),
    362: (0.55, 0.50),
    61:  (0.40, 0.65),
    291: (0.60, 0.65),
    152: (0.50, 0.80),
    234: (0.25, 0.50),
    454: (0.75, 0.50),
    468: (0.40, 0.50),
    469: (0.41, 0.50),
    470: (0.40, 0.51),
    471: (0.39, 0.50),
    472: (0.40, 0.49),
    473: (0.60, 0.50),
}


def _frame(positions: dict[int, tuple[float, float]]):
    """Build a frame as a list of (x, y) tuples with the canonical face
    layout as background, then overlay per-index overrides."""
    frame = [(0.0, 0.0)] * _MIN_LANDMARK_COUNT
    for idx, xy in _CANONICAL_LANDMARKS.items():
        frame[idx] = xy
    for idx, xy in positions.items():
        frame[idx] = xy
    return frame


def _still_frames(n: int):
    """n copies of the canonical frame — zero displacement → NATURAL."""
    return [_frame({}) for _ in range(n)]


def _translated_frames(n: int, step: float):
    """n frames where every canonical landmark shifts by (±step, 0)
    each frame (rigid head translation giving the nose-bridge its
    displacement signal)."""
    frames = []
    for i in range(n):
        dx = step * ((i % 2) * 2 - 1)
        pos = {lid: (cx + dx, cy) for lid, (cx, cy) in _CANONICAL_LANDMARKS.items()}
        frames.append(_frame(pos))
    return frames


# ---- score ladder (direct) ----------------------------------------------

def test_ladder_still_scores_natural():
    assert _score_for_mean_displacement(0.0) == SCORE_NATURAL
    assert _score_for_mean_displacement(0.0001) == SCORE_NATURAL


def test_ladder_mid_band_scores_natural():
    # Dec 2026 ladder removal: the variance gate was deleted once Dec
    # on-device live sessions produced variance up to 7.76e-5, overlapping
    # the photo-min of 5.57e-5. Mid-band displacement now routes to
    # NATURAL uniformly. Photo-attack detection is L2/L3/L4's job.
    for disp in (0.0007, 0.0015, 0.005, 0.0099):
        assert _score_for_mean_displacement(disp) == SCORE_NATURAL


def test_ladder_excessive_displacement_scores_excessive():
    assert _score_for_mean_displacement(DISPLACEMENT_NATURAL_UPPER * 2) == SCORE_EXCESSIVE
    assert _score_for_mean_displacement(1.0) == SCORE_EXCESSIVE


# ---- micro-movement scoring ---------------------------------------------

def test_single_frame_returns_zero():
    assert micro_movement_score(_still_frames(1)) == 0.0


def test_still_face_scores_natural():
    # A still subject → mean_disp ≈ 0 → NATURAL. L2 challenges catch the
    # still-photo case (a tripod photo can't complete look_left).
    score = micro_movement_score(_still_frames(MICRO_MOVEMENT_WINDOW_FRAMES))
    assert score == SCORE_NATURAL


def test_natural_motion_scores_natural():
    # 0.004 alternating gives per-frame delta ≈ 0.008 — safely below
    # the 0.010 DISPLACEMENT_NATURAL_UPPER threshold with FP headroom.
    frames = _translated_frames(MICRO_MOVEMENT_WINDOW_FRAMES, step=0.004)
    assert micro_movement_score(frames) == SCORE_NATURAL


def test_excessive_motion_scores_excessive():
    frames = _translated_frames(MICRO_MOVEMENT_WINDOW_FRAMES, step=0.1)
    assert micro_movement_score(frames) == SCORE_EXCESSIVE


def test_slightly_still_live_user_scores_natural():
    # Regression for the Dec 2026 BORDERLINE collapse + variance-gate
    # deletion: a live user whose per-pair displacement lands in the old
    # BORDERLINE band (0.0005..0.001) must route to NATURAL. Previously
    # scored BORDERLINE=0.5 and false-rejected on-device sessions 4 + 6.
    step = (DISPLACEMENT_SUSPICIOUS_UPPER + 0.001) / 2
    frames = _translated_frames(MICRO_MOVEMENT_WINDOW_FRAMES, step=step)
    assert micro_movement_score(frames) == SCORE_NATURAL


# ---- microsaccade detection ---------------------------------------------

def test_still_iris_no_saccades():
    assert detect_microsaccades(_still_frames(10)) is False


def test_four_adjacent_high_velocity_pairs_fire():
    """MIN_PAIR_COUNT=4 → need 5 consecutive over-threshold velocities
    (= 4 qualifying adjacent pairs). Construct 6 iris positions with 5
    big jumps between them. Eye corners stay at canonical, so
    iris − eye_midpoint tracks iris translation 1:1."""
    big_jump = MICROSACCADE_VELOCITY_THRESHOLD * 5
    xs = [0.3 + i * big_jump for i in range(6)]
    frames = []
    for x in xs:
        pos = {l: (x, 0.5) for l in range(468, 473)}
        frames.append(_frame(pos))
    assert detect_microsaccades(frames) is True


def test_rigid_body_translation_no_saccade():
    """Photo-attack regression (Dec 2026 switch to iris − eye_midpoint
    denominator): when iris AND eye corners translate together under
    rigid 2D hand motion of a printed photo, `iris − eye_midpoint` is
    affine-invariant and the detector must stay false even when the
    absolute iris velocity is many × the threshold."""
    big_jump = MICROSACCADE_VELOCITY_THRESHOLD * 5
    frames = []
    for i in range(6):
        shift_x = big_jump * i
        pos = {
            6:  (0.50 + shift_x, 0.40),
            8:  (0.50 + shift_x, 0.42),
            9:  (0.50 + shift_x, 0.44),
            10: (0.50 + shift_x, 0.30),
            33: (0.35 + shift_x, 0.50),
            133: (0.45 + shift_x, 0.50),
        }
        for lid in range(468, 473):
            base_x, base_y = _CANONICAL_LANDMARKS[lid]
            pos[lid] = (base_x + shift_x, base_y)
        frames.append(_frame(pos))
    assert detect_microsaccades(frames) is False


def test_isolated_spike_does_not_fire():
    """A single high-velocity frame = 1 qualifying pair at most, below
    the min-pair-count of 4."""
    small_step = MICROSACCADE_VELOCITY_THRESHOLD / 10
    big_jump = MICROSACCADE_VELOCITY_THRESHOLD * 5
    xs = [0.3, 0.3 + small_step, 0.3 + small_step + big_jump,
          0.3 + small_step + big_jump + small_step,
          0.3 + small_step + big_jump + 2 * small_step]
    frames = []
    for x in xs:
        pos = {l: (x, 0.5) for l in range(468, 473)}
        frames.append(_frame(pos))
    assert detect_microsaccades(frames) is False
