"""Layer 5 — Behavioral biometrics (micro-movements + microsaccades).

Reference implementation per Spec §1465-1515. The Android mirror lives
in `Layer5Behavioral.kt` — thresholds here MUST match that file. The
server re-runs this module from `layer_scores` before issuing a JWT.
"""

from __future__ import annotations

from typing import Sequence

import numpy as np

# Spec §1487 — 60 frames ≈ 2s at 30fps.
MICRO_MOVEMENT_WINDOW_FRAMES = 60

# Spec §1488 — nose bridge landmarks are stable under expression changes
# so their displacement reflects involuntary head micro-tremor only.
NOSE_BRIDGE_INDICES = (6, 8, 9, 10)

# Spec §1497 — left-iris landmarks. The Python ref uses only the left
# iris; the Kotlin mirror does too. Keep in sync.
IRIS_LEFT_INDICES = (468, 469, 470, 471, 472)

# Left-eye corners (33 outer, 133 inner). Used as the microsaccade
# denominator — see `detect_microsaccades` for the coplanarity rationale.
LEFT_EYE_CORNER_INDICES = (33, 133)

# Spec §1523. Per-frame delta of `iris − eye_midpoint(33, 133)`.
MICROSACCADE_VELOCITY_THRESHOLD = 0.005

# Spec §1524 — count adjacent-pair over-threshold instances. Raised 2→4
# in Dec 2026 alongside the denominator switch: real saccades come in
# bursts (10-20 events per ~10s capture → 5-15 qualifying adjacent
# pairs), so a floor of 4 still fires on live comfortably while
# suppressing the isolated tracker-noise spikes that would false-fire
# at count ≥ 2 on a 300+ frame photo capture.
MICROSACCADE_MIN_PAIR_COUNT = 4

# Spec §1488-1491 displacement-to-score ladder.
# Lowered 2026-12-03 from 0.015 to 0.010. On-device meanDisp on this
# release: live={6.15, 8.85}×10⁻³; photo={8.92, 10.2, 15.0, 17.0, 23.7,
# 27.3}×10⁻³. 0.010 catches 5/6 photos as EXCESSIVE while clearing both
# observed live subjects with 1.15e-3 of headroom.
DISPLACEMENT_SUSPICIOUS_UPPER = 0.0005
DISPLACEMENT_NATURAL_UPPER = 0.010

SCORE_NATURAL = 1.0
SCORE_EXCESSIVE = 0.6


def _landmark_xy(landmark) -> tuple[float, float]:
    """Access (x, y) from either a MediaPipe landmark proto (`.x`/`.y`
    attributes) or a plain `(x, y)`/`[x, y]` pair. Tests pass tuples;
    production passes the proto."""
    if hasattr(landmark, "x") and hasattr(landmark, "y"):
        return float(landmark.x), float(landmark.y)
    return float(landmark[0]), float(landmark[1])


def _score_for_mean_displacement(mean_disp: float) -> float:
    """Score ladder from nose-bridge displacement. Mirrors
    ``Layer5Behavioral.scoreForMeanDisplacement`` in the Kotlin SDK — a
    drift breaks the server's `layer_scores` re-run.

    Branch order:

      1. ``mean_disp > NATURAL_UPPER``   → EXCESSIVE (too much motion)
      2. otherwise                       → NATURAL

    The pre-Dec-2026 ladder had a variance gate that routed mid-band
    displacement to SUSPICIOUS when per-landmark motion variance
    exceeded 6e-5. The gate was removed once on-device live sessions
    (Dec 2026) pushed live variance up to 7.76e-5, overlapping the
    photo-min of 5.57e-5: the gate stopped discriminating. L2 (challenge
    completion), L3 (rPPG pulse), and L4 (LBP texture) carry
    photo-attack detection; L5 is purely a motion classifier.
    """
    if mean_disp > DISPLACEMENT_NATURAL_UPPER:
        return SCORE_EXCESSIVE
    return SCORE_NATURAL


def micro_movement_score(landmarks_history: Sequence) -> float:
    """Score the mean nose-bridge displacement over a frame window.

    Returns 0.0 for an under-length window; the orchestrator reads this
    as "no evidence either way" (safe default: adjacent weights absorb
    the slack via the normal weighted sum).
    """
    if landmarks_history is None or len(landmarks_history) < 2:
        return 0.0

    displacements = []
    for i in range(1, len(landmarks_history)):
        prev_frame = landmarks_history[i - 1]
        cur_frame = landmarks_history[i]
        frame_disp = []
        for lid in NOSE_BRIDGE_INDICES:
            px, py = _landmark_xy(prev_frame[lid])
            cx, cy = _landmark_xy(cur_frame[lid])
            frame_disp.append(np.sqrt((cx - px) ** 2 + (cy - py) ** 2))
        # Spec §1483 — per-frame mean across the 4 nose-bridge indices,
        # then mean-of-means across pairs. Matches the Kotlin reduction.
        displacements.append(float(np.mean(frame_disp)))

    mean_disp = float(np.mean(displacements))
    return _score_for_mean_displacement(mean_disp)


def detect_microsaccades(landmarks_history: Sequence, fps: int = 30) -> bool:
    """Spec §1494-1515. Return True once ≥ MICROSACCADE_MIN_PAIR_COUNT
    adjacent-frame pairs both exceed `MICROSACCADE_VELOCITY_THRESHOLD`.

    Velocity is the per-frame delta of the vector `iris_center −
    eye_midpoint(33, 133)`. The pre-Dec-2026 detector used `iris −
    nose_bridge`, which failed on a photo because the nose is ~3cm
    forward of the eye plane in 3D — photo hand-rotation produces
    parallax between the two, mimicking a real saccade. The iris and
    eye-corner landmarks on a flat printed photo are coplanar pixels,
    so under any affine 2D hand motion (translation, roll, tilt)
    `iris − eye_midpoint` is invariant. On a live face the iris moves
    inside the eye socket during genuine microsaccades, which is
    exactly the signal this threshold is picking up. The Kotlin mirror
    in `Layer5Behavioral.kt` applies the same math — a drift breaks
    the server re-run.

    `fps` is accepted for signature parity with the spec but not used —
    the threshold is a per-frame normalized value (matching the Kotlin
    comment at `Layer5Behavioral.kt:49-50`).
    """
    _ = fps
    if landmarks_history is None or len(landmarks_history) < 2:
        return False

    velocities = []
    for i in range(1, len(landmarks_history)):
        prev_frame = landmarks_history[i - 1]
        cur_frame = landmarks_history[i]
        cur_iris = np.mean(
            [_landmark_xy(cur_frame[l]) for l in IRIS_LEFT_INDICES], axis=0
        )
        prev_iris = np.mean(
            [_landmark_xy(prev_frame[l]) for l in IRIS_LEFT_INDICES], axis=0
        )
        cur_eye = np.mean(
            [_landmark_xy(cur_frame[l]) for l in LEFT_EYE_CORNER_INDICES], axis=0
        )
        prev_eye = np.mean(
            [_landmark_xy(prev_frame[l]) for l in LEFT_EYE_CORNER_INDICES], axis=0
        )
        # `iris − eye_midpoint` is the iris position expressed in the
        # eye-socket frame. On a flat photo it is affine-invariant to
        # any 2D hand motion; on a live face it only changes when the
        # eyeball physically rotates inside the socket (a saccade).
        cur_iris_in_eye = cur_iris - cur_eye
        prev_iris_in_eye = prev_iris - prev_eye
        velocities.append(
            float(np.linalg.norm(cur_iris_in_eye - prev_iris_in_eye))
        )

    count = sum(
        1
        for i in range(len(velocities) - 1)
        if velocities[i] > MICROSACCADE_VELOCITY_THRESHOLD
        and velocities[i + 1] > MICROSACCADE_VELOCITY_THRESHOLD
    )
    return count >= MICROSACCADE_MIN_PAIR_COUNT
