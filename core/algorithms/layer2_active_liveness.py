"""Layer 2 — Active liveness (challenge-response using MediaPipe Face Mesh).

Reference implementation. Mirrors `Layer2ActiveLiveness.kt` detector-
for-detector; the server re-runs this when verifying attestations, so
every threshold and index MUST match the Kotlin and Swift mirrors. See
Spec §1356-1403 and the Kotlin file for anti-abuse rationale behind the
specific thresholds (H-3 face-width normalization, H-4 median baseline).
"""

from __future__ import annotations

import math
from collections import deque
from enum import Enum
from typing import Sequence

EXPECTED_LANDMARK_COUNT = 478

# BLINK (Kotlin BlinkDetector).
BLINK_CLOSED_THRESHOLD = 0.2
BLINK_OPEN_THRESHOLD = 0.25
BLINK_MIN_CLOSED_FRAMES = 2
BLINK_EYE_WIDTH_INDICES = (33, 133)
BLINK_EYE_HEIGHT_INDICES = (159, 145)

# GAZE (Kotlin GazeDetector).
GAZE_OFFSET_THRESHOLD = 0.15
GAZE_MIN_CONSECUTIVE_FRAMES = 3
GAZE_CALIBRATION_FRAMES = 10
# Frames discarded at the top of GazeDetector.update — mirrors
# NOD_QUARANTINE_FRAMES for the same post-challenge settling-motion reason.
# Must match the Kotlin and Swift mirrors byte-for-byte so the server
# attestation re-run doesn't drift from the SDK outcome.
GAZE_QUARANTINE_FRAMES = 3
GAZE_NOSE_INDEX = 1
GAZE_FACE_LEFT_INDEX = 234
GAZE_FACE_RIGHT_INDEX = 454

# IRIS GAZE (Kotlin IrisGazeDetector). Measures iris-within-eye-socket
# displacement instead of nose-vs-face-width. More photo-resistant than
# GazeDetector because whole-head yaw moves iris and socket together.
IRIS_GAZE_OFFSET_THRESHOLD = 0.06
IRIS_GAZE_MIN_CONSECUTIVE_FRAMES = 3
IRIS_GAZE_CALIBRATION_FRAMES = 10
IRIS_GAZE_QUARANTINE_FRAMES = 3
IRIS_GAZE_MIN_EYE_WIDTH = 0.01
IRIS_GAZE_LEFT_EYE_OUTER = 33
IRIS_GAZE_LEFT_EYE_INNER = 133
IRIS_GAZE_LEFT_IRIS_CENTER = 468
IRIS_GAZE_RIGHT_EYE_OUTER = 263
IRIS_GAZE_RIGHT_EYE_INNER = 362
IRIS_GAZE_RIGHT_IRIS_CENTER = 473

# SMILE (Kotlin SmileDetector).
SMILE_WIDTH_MULTIPLIER = 1.2
SMILE_MIN_CONSECUTIVE_FRAMES = 5
SMILE_CALIBRATION_FRAMES = 10
# Frames discarded at the top of SmileDetector.update — mirrors
# NOD_QUARANTINE_FRAMES; production logs showed Smile calibration starting
# 19 ms after a Nod fire, poisoning the median mouth-width baseline with
# transient post-nod frames. Must match Kotlin + Swift byte-for-byte.
SMILE_QUARANTINE_FRAMES = 3
SMILE_MOUTH_INDICES = (61, 291)

# NOD (Kotlin NodDetector).
NOD_PITCH_DELTA_THRESHOLD = 0.15
NOD_WINDOW_SECONDS = 1.0
NOD_MAX_SAMPLES = 240
# Warmup gate — see Kotlin NodDetector kdoc for the first-step-accepts-
# -without-motion failure these guard against. Must match byte-for-byte
# so the server attestation re-run doesn't drift from the SDK outcome.
NOD_MIN_WARMUP_SAMPLES = 10
NOD_MIN_WARMUP_SPAN_SECONDS = 0.5
# Frames discarded at the top of NodDetector.update — MediaPipe post-face-
# DETECTED output has unstable landmarks in the first ~100 ms (production
# logs: NOD firing with delta=1.186, 8× threshold, pre-motion). Those
# garbage samples pass the face-tracking-loss check, so this quarantine
# is a separate gate. Must match the Kotlin and Swift mirrors byte-for-
# byte so the server attestation re-run doesn't drift.
NOD_QUARANTINE_FRAMES = 3
NOD_CHIN_INDEX = 152
NOD_FOREHEAD_INDEX = 10


class Challenge(str, Enum):
    BLINK = "BLINK"
    LOOK_LEFT = "LOOK_LEFT"
    LOOK_RIGHT = "LOOK_RIGHT"
    SMILE = "SMILE"
    NOD = "NOD"


def _xy(landmark) -> tuple[float, float]:
    if hasattr(landmark, "x") and hasattr(landmark, "y"):
        return float(landmark.x), float(landmark.y)
    return float(landmark[0]), float(landmark[1])


def _distance_2d(a, b) -> float:
    ax, ay = _xy(a)
    bx, by = _xy(b)
    return math.sqrt((ax - bx) ** 2 + (ay - by) ** 2)


class BlinkDetector:
    """EAR = eye_height / eye_width. Fires on closed→reopened transition."""

    def __init__(self) -> None:
        self._closed_frames = 0
        self._waiting_for_reopen = False

    def update(self, landmarks) -> bool:
        eye_width = _distance_2d(
            landmarks[BLINK_EYE_WIDTH_INDICES[0]],
            landmarks[BLINK_EYE_WIDTH_INDICES[1]],
        )
        if eye_width <= 0:
            # Face-tracking loss: clear the latch so a tracking gap can't
            # fire a fake blink when tracking resumes.
            self._closed_frames = 0
            self._waiting_for_reopen = False
            return False

        ear = _distance_2d(
            landmarks[BLINK_EYE_HEIGHT_INDICES[0]],
            landmarks[BLINK_EYE_HEIGHT_INDICES[1]],
        ) / eye_width

        if self._waiting_for_reopen:
            if ear > BLINK_OPEN_THRESHOLD:
                self._waiting_for_reopen = False
                self._closed_frames = 0
                return True
            return False

        if ear < BLINK_CLOSED_THRESHOLD:
            self._closed_frames += 1
            if self._closed_frames >= BLINK_MIN_CLOSED_FRAMES:
                self._waiting_for_reopen = True
        else:
            self._closed_frames = 0
        return False

    def reset(self) -> None:
        self._closed_frames = 0
        self._waiting_for_reopen = False


class GazeDirection(str, Enum):
    LEFT = "LEFT"
    RIGHT = "RIGHT"


class GazeDetector:
    """Offset of nose tip from face center, normalized by face width.

    Fires after 3+ consecutive frames where the *deviation from the
    user's calibrated neutral offset* passes ±0.15. Calibration takes
    the first 10 valid samples and uses the median (H-4 rationale: an
    eager user who starts turning during warmup can't poison the
    baseline). See the Kotlin GazeDetector kdoc for the on-device
    first-step-accepts-without-motion failure this hardens against.
    """

    def __init__(self, direction: GazeDirection) -> None:
        self.direction = direction
        self._neutral_samples: list[float] = []
        self._consecutive_frames = 0
        self._frames_seen = 0

    @property
    def neutral_offset(self) -> float | None:
        if len(self._neutral_samples) < GAZE_CALIBRATION_FRAMES:
            return None
        s = sorted(self._neutral_samples)
        n = len(s)
        if n % 2 == 1:
            return s[n // 2]
        return (s[n // 2 - 1] + s[n // 2]) / 2.0

    def update(self, landmarks) -> bool:
        # Quarantine first N frames — see GAZE_QUARANTINE_FRAMES docstring
        # for the post-challenge settling motion this guards against.
        if self._frames_seen < GAZE_QUARANTINE_FRAMES:
            self._frames_seen += 1
            return False
        lx, _ = _xy(landmarks[GAZE_FACE_LEFT_INDEX])
        rx, _ = _xy(landmarks[GAZE_FACE_RIGHT_INDEX])
        face_center_x = (lx + rx) / 2.0
        face_width = abs(rx - lx)
        if face_width <= 0:
            # Face-tracking loss — reset consecutive counter so a drop/
            # reacquire can't chain stale progress from pre-loss frames.
            # Calibration samples are not taken from degenerate frames.
            self._consecutive_frames = 0
            return False
        nose_x, _ = _xy(landmarks[GAZE_NOSE_INDEX])
        offset = (nose_x - face_center_x) / face_width

        if len(self._neutral_samples) < GAZE_CALIBRATION_FRAMES:
            self._neutral_samples.append(offset)
            return False

        neutral = self.neutral_offset
        if neutral is None:
            return False
        delta = offset - neutral

        if self.direction == GazeDirection.LEFT:
            meets = delta < -GAZE_OFFSET_THRESHOLD
        else:
            meets = delta > GAZE_OFFSET_THRESHOLD

        if meets:
            self._consecutive_frames += 1
            if self._consecutive_frames >= GAZE_MIN_CONSECUTIVE_FRAMES:
                self._consecutive_frames = 0
                return True
        else:
            self._consecutive_frames = 0
        return False

    def reset(self) -> None:
        self._neutral_samples.clear()
        self._consecutive_frames = 0
        self._frames_seen = 0


class IrisGazeDetector:
    """Iris-within-eye-socket displacement — photo-hardened gaze.

    Mirrors Kotlin IrisGazeDetector. Instead of nose-vs-face-width
    (which MediaPipe reproduces for a yawed printed photo via its 3D
    face model), this measures iris offset within one socket:

        per_eye = (iris_x - eye_center_x) / eye_width

    The signal is the **ipsilateral** eye only: LEFT challenge reads
    the left eye (33/133/468), RIGHT challenge reads the right eye
    (263/362/473). Observed on-device: during an actual rightward
    gaze the contralateral (left) iris landmark can snap to |L|>1.5
    — a MediaPipe misfit under extreme gaze — and corrupt a
    mean-of-both signal. The ipsilateral eye tracks cleanly in both
    directions.
    """

    def __init__(self, direction: GazeDirection) -> None:
        self.direction = direction
        self._samples: list[float] = []
        self._consecutive_frames = 0
        self._frames_seen = 0

    @staticmethod
    def _median(xs: list[float]) -> float:
        s = sorted(xs)
        n = len(s)
        if n % 2 == 1:
            return s[n // 2]
        return (s[n // 2 - 1] + s[n // 2]) / 2.0

    @property
    def neutral_offset(self) -> float | None:
        if len(self._samples) < IRIS_GAZE_CALIBRATION_FRAMES:
            return None
        return self._median(self._samples)

    def _eye_offset(
        self,
        landmarks,
        outer_idx: int,
        inner_idx: int,
        iris_idx: int,
    ) -> float | None:
        outer_x, _ = _xy(landmarks[outer_idx])
        inner_x, _ = _xy(landmarks[inner_idx])
        width = abs(outer_x - inner_x)
        if width < IRIS_GAZE_MIN_EYE_WIDTH:
            return None
        center = (outer_x + inner_x) / 2.0
        iris_x, _ = _xy(landmarks[iris_idx])
        return (iris_x - center) / width

    def _ipsilateral_offset(self, landmarks) -> float | None:
        if self.direction == GazeDirection.LEFT:
            return self._eye_offset(
                landmarks,
                IRIS_GAZE_LEFT_EYE_OUTER,
                IRIS_GAZE_LEFT_EYE_INNER,
                IRIS_GAZE_LEFT_IRIS_CENTER,
            )
        return self._eye_offset(
            landmarks,
            IRIS_GAZE_RIGHT_EYE_OUTER,
            IRIS_GAZE_RIGHT_EYE_INNER,
            IRIS_GAZE_RIGHT_IRIS_CENTER,
        )

    def update(self, landmarks) -> bool:
        if self._frames_seen < IRIS_GAZE_QUARANTINE_FRAMES:
            self._frames_seen += 1
            return False
        signal = self._ipsilateral_offset(landmarks)
        if signal is None:
            self._consecutive_frames = 0
            return False

        if len(self._samples) < IRIS_GAZE_CALIBRATION_FRAMES:
            self._samples.append(signal)
            return False

        n = self.neutral_offset
        if n is None:
            return False
        delta = signal - n

        if self.direction == GazeDirection.LEFT:
            meets = delta < -IRIS_GAZE_OFFSET_THRESHOLD
        else:
            meets = delta > IRIS_GAZE_OFFSET_THRESHOLD

        if meets:
            self._consecutive_frames += 1
            if self._consecutive_frames >= IRIS_GAZE_MIN_CONSECUTIVE_FRAMES:
                self._consecutive_frames = 0
                return True
        else:
            self._consecutive_frames = 0
        return False

    def reset(self) -> None:
        self._samples.clear()
        self._consecutive_frames = 0
        self._frames_seen = 0


class SmileDetector:
    """mouth_width > neutral * 1.2 for 5+ frames.

    Neutral baseline is the MEDIAN mouth width across the first 10
    post-quarantine frames (H-4 fix).
    """

    def __init__(self) -> None:
        self._neutral_samples: list[float] = []
        self._consecutive_frames = 0
        self._frames_seen = 0

    @property
    def neutral_mouth_width(self) -> float | None:
        if len(self._neutral_samples) < SMILE_CALIBRATION_FRAMES:
            return None
        s = sorted(self._neutral_samples)
        n = len(s)
        if n % 2 == 1:
            return s[n // 2]
        return (s[n // 2 - 1] + s[n // 2]) / 2.0

    def update(self, landmarks) -> bool:
        # Quarantine first N frames — see SMILE_QUARANTINE_FRAMES docstring
        # for the post-challenge settling motion this guards against.
        if self._frames_seen < SMILE_QUARANTINE_FRAMES:
            self._frames_seen += 1
            return False
        mouth_width = _distance_2d(
            landmarks[SMILE_MOUTH_INDICES[0]],
            landmarks[SMILE_MOUTH_INDICES[1]],
        )
        if len(self._neutral_samples) < SMILE_CALIBRATION_FRAMES:
            if mouth_width <= 0:
                return False
            self._neutral_samples.append(mouth_width)
            return False

        neutral = self.neutral_mouth_width
        if neutral is None or neutral <= 0:
            return False

        if mouth_width > neutral * SMILE_WIDTH_MULTIPLIER:
            self._consecutive_frames += 1
            if self._consecutive_frames >= SMILE_MIN_CONSECUTIVE_FRAMES:
                self._consecutive_frames = 0
                return True
        else:
            self._consecutive_frames = 0
        return False

    def reset(self) -> None:
        self._neutral_samples.clear()
        self._consecutive_frames = 0
        self._frames_seen = 0


class NodDetector:
    """pitch_proxy = (chin.y - forehead.y) / face_width. Fires when
    (max - min) within a 1s window exceeds 0.15 face-widths.

    Warmup gate: fire is only allowed once the buffer holds
    [NOD_MIN_WARMUP_SAMPLES] samples spanning at least
    [NOD_MIN_WARMUP_SPAN_SECONDS] of real time. Prevents camera-settling
    / face-reacquisition jitter in the first ~300 ms from producing a
    spurious 0.15 pitch delta without any real head motion. See the
    Kotlin NodDetector kdoc for the on-device failure these guard
    against.
    """

    def __init__(self) -> None:
        self._buffer: deque[tuple[float, float]] = deque()
        self._frames_seen = 0

    def update(self, landmarks, timestamp: float) -> bool:
        # Quarantine first N frames — see NOD_QUARANTINE_FRAMES docstring
        # for the production failure this guards against.
        if self._frames_seen < NOD_QUARANTINE_FRAMES:
            self._frames_seen += 1
            return False
        lx, _ = _xy(landmarks[GAZE_FACE_LEFT_INDEX])
        rx, _ = _xy(landmarks[GAZE_FACE_RIGHT_INDEX])
        face_width = abs(rx - lx)
        if face_width <= 0:
            return False
        _, chin_y = _xy(landmarks[NOD_CHIN_INDEX])
        _, fore_y = _xy(landmarks[NOD_FOREHEAD_INDEX])
        pitch = (chin_y - fore_y) / face_width

        self._buffer.append((timestamp, pitch))
        cutoff = timestamp - NOD_WINDOW_SECONDS
        # Drop stale samples (filter instead of a simple popleft because
        # pathological backward-walking timestamps may require pruning
        # from either end).
        while self._buffer and self._buffer[0][0] < cutoff:
            self._buffer.popleft()
        # Belt-and-suspenders cap: same intent as Kotlin MAX_SAMPLES
        # — a timestamp storm must not grow the buffer without bound.
        while len(self._buffer) > NOD_MAX_SAMPLES:
            self._buffer.popleft()

        if len(self._buffer) < NOD_MIN_WARMUP_SAMPLES:
            return False
        span = self._buffer[-1][0] - self._buffer[0][0]
        if span < NOD_MIN_WARMUP_SPAN_SECONDS:
            return False

        if not self._buffer:
            return False
        pitches = [p for _, p in self._buffer]
        if max(pitches) - min(pitches) > NOD_PITCH_DELTA_THRESHOLD:
            self._buffer.clear()
            return True
        return False

    def reset(self) -> None:
        self._buffer.clear()
        self._frames_seen = 0


def _detector_for(challenge: Challenge):
    if challenge == Challenge.BLINK:
        return BlinkDetector()
    # LOOK_LEFT / LOOK_RIGHT: iris-relative prototype in place of the
    # nose-vs-face-width GazeDetector. Must stay in sync with the Kotlin
    # ChallengeSequencer.makeDetector mapping — the server re-runs this
    # module from `layer_scores` and a detector-type mismatch between SDK
    # and server would make attestations fail verification.
    if challenge == Challenge.LOOK_LEFT:
        return IrisGazeDetector(GazeDirection.LEFT)
    if challenge == Challenge.LOOK_RIGHT:
        return IrisGazeDetector(GazeDirection.RIGHT)
    if challenge == Challenge.SMILE:
        return SmileDetector()
    if challenge == Challenge.NOD:
        return NodDetector()
    raise ValueError(f"Unknown challenge: {challenge!r}")


def detect_challenge(
    landmarks_history: Sequence,
    challenge: Challenge | str,
    timestamps: Sequence[float] | None = None,
) -> bool:
    """Return True iff the detector for `challenge` fires anywhere in
    `landmarks_history`. The sequence is one landmark set per frame; for
    NOD, `timestamps` is required (same shape as `landmarks_history`).

    This mirrors `ChallengeSequencer`'s run-until-fire semantics: the
    detector is fed frame-by-frame and the first True short-circuits.
    """
    challenge_enum = Challenge(challenge) if isinstance(challenge, str) else challenge
    detector = _detector_for(challenge_enum)

    if challenge_enum == Challenge.NOD:
        if timestamps is None or len(timestamps) != len(landmarks_history):
            raise ValueError("NOD challenge requires timestamps aligned with landmarks_history")
        for frame, ts in zip(landmarks_history, timestamps):
            if detector.update(frame, ts):
                return True
        return False

    for frame in landmarks_history:
        if detector.update(frame):
            return True
    return False
