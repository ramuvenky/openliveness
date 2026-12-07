"""Deterministic cross-language parity fixtures.

Produces JSON files in `core/tests/golden/fixtures/`. Each fixture
captures (a) the inputs to a Python port function, (b) the function's
output as the ground truth, so the Kotlin and Swift mirrors can replay
the same inputs and assert bit-for-bit (or within an epsilon) parity.

**Why JSON instead of pickle**: Kotlin and Swift can read JSON out of
the box; pickle would require language-specific bindings. The size
cost is acceptable — the longest fixture (POS rPPG, 300 RGB triplets)
is ~15 KB.

**Fixture scope**:
- `orchestrator_*`: weight tables + decisions under all four ambient
  permutations plus the hard-fail-on-missed-challenge path.
- `layer3_rppg_*`: synthetic RGB streams that produce known bpm/SNR.
- `layer4_fourier_*`: 80×80 face crops → fourier score.
- `layer5_behavioral_*`: landmark sequences → score + saccade flag.

Layer 2 isn't fixtured here: its detectors are tight state machines
whose Python / Kotlin implementations are already covered by direct
threshold tests on both sides, and a landmark-sequence fixture would
balloon the JSON files without catching anything the two unit test
suites don't already catch independently.

Usage:
    python -m core.tests.golden.generate_golden_fixtures
"""

from __future__ import annotations

import json
from pathlib import Path

import numpy as np

from core.algorithms.layer3_rppg_pos import MIN_SAMPLES_NORMAL, pos_rppg
from core.algorithms.layer4_texture import fourier_score
from core.algorithms.layer5_behavioral import (
    detect_microsaccades,
    micro_movement_score,
)
from core.models.export_tflite import (
    fused_predict_proba_live,
    fused_weights,
)
from core.orchestrator import (
    AmbientConditions,
    LayerScores,
    orchestrate,
    weights_for,
)


FIXTURE_DIR = Path(__file__).resolve().parent / "fixtures"


def _write(name: str, payload: dict) -> None:
    FIXTURE_DIR.mkdir(parents=True, exist_ok=True)
    out = FIXTURE_DIR / f"{name}.json"
    out.write_text(json.dumps(payload, indent=2, sort_keys=True))
    print(f"wrote {out.relative_to(FIXTURE_DIR.parent.parent.parent)}")


# ---- Orchestrator fixtures ----------------------------------------------

def _orchestrator_fixtures() -> None:
    cases = []
    # Perfect scores across all 4 ambient permutations, with and without
    # hw attestation. Covers IAL2 vs software_only + the weight-reweight.
    for low_light in (False, True):
        for motion in (False, True):
            for hw in (False, True):
                scores = LayerScores(
                    layer2_challenge_completed=True,
                    layer2_challenge_score=0.9,
                    layer3_rppg_confidence=0.8,
                    layer4_lbp_score=0.85,
                    layer4_fourier_score=0.9,
                    layer5_behavioral_score=0.7,
                    layer3_pulse_detected=True,
                )
                ambient = AmbientConditions(
                    low_light_detected=low_light,
                    motion_detected=motion,
                )
                result = orchestrate(scores, ambient, hardware_attestation_verified=hw)
                cases.append({
                    "name": f"ll={low_light},motion={motion},hw={hw}",
                    "inputs": {
                        "layer_scores": {
                            "layer2_challenge_completed": scores.layer2_challenge_completed,
                            "layer2_challenge_score": scores.layer2_challenge_score,
                            "layer3_rppg_confidence": scores.layer3_rppg_confidence,
                            "layer3_pulse_detected": scores.layer3_pulse_detected,
                            "layer4_lbp_score": scores.layer4_lbp_score,
                            "layer4_fourier_score": scores.layer4_fourier_score,
                            "layer5_behavioral_score": scores.layer5_behavioral_score,
                        },
                        "ambient_conditions": {
                            "low_light_detected": ambient.low_light_detected,
                            "motion_detected": ambient.motion_detected,
                        },
                        "hardware_attestation_verified": hw,
                    },
                    "expected": {
                        "decision": result.decision,
                        "assurance_level": result.assurance_level,
                        "weighted_score": result.weighted_score,
                        "weights_applied": result.weights_applied,
                    },
                })
    # Hard-fail case.
    scores = LayerScores(
        layer2_challenge_completed=False,
        layer2_challenge_score=0.0,
        layer3_rppg_confidence=0.9,
        layer4_lbp_score=0.9,
        layer4_fourier_score=0.9,
        layer5_behavioral_score=0.9,
    )
    result = orchestrate(scores, AmbientConditions(), hardware_attestation_verified=True)
    cases.append({
        "name": "challenge_missed_hard_fail",
        "inputs": {
            "layer_scores": {
                "layer2_challenge_completed": False,
                "layer2_challenge_score": 0.0,
                "layer3_rppg_confidence": 0.9,
                "layer3_pulse_detected": True,
                "layer4_lbp_score": 0.9,
                "layer4_fourier_score": 0.9,
                "layer5_behavioral_score": 0.9,
            },
            "ambient_conditions": {"low_light_detected": False, "motion_detected": False},
            "hardware_attestation_verified": True,
        },
        "expected": {
            "decision": result.decision,
            "assurance_level": result.assurance_level,
            "weighted_score": result.weighted_score,
            "weights_applied": result.weights_applied,
        },
    })
    # L3 abstention cases — exercise the renormalization path across
    # all 4 ambient permutations. Live-user shape (L2=0.9, L4≈0.5,
    # L5=1.0, L3 abstains) that the 2026-11 calibration was designed
    # to pass. A mirror that drops the renormalization lands these
    # below 0.60 and the parity test catches it.
    for low_light in (False, True):
        for motion in (False, True):
            scores = LayerScores(
                layer2_challenge_completed=True,
                layer2_challenge_score=0.9,
                layer3_rppg_confidence=0.0,
                layer4_lbp_score=0.5,
                layer4_fourier_score=0.5,
                layer5_behavioral_score=1.0,
                layer3_pulse_detected=False,
            )
            ambient = AmbientConditions(
                low_light_detected=low_light,
                motion_detected=motion,
            )
            result = orchestrate(scores, ambient, hardware_attestation_verified=True)
            cases.append({
                "name": f"l3_abstention,ll={low_light},motion={motion}",
                "inputs": {
                    "layer_scores": {
                        "layer2_challenge_completed": True,
                        "layer2_challenge_score": 0.9,
                        "layer3_rppg_confidence": 0.0,
                        "layer3_pulse_detected": False,
                        "layer4_lbp_score": 0.5,
                        "layer4_fourier_score": 0.5,
                        "layer5_behavioral_score": 1.0,
                    },
                    "ambient_conditions": {
                        "low_light_detected": low_light,
                        "motion_detected": motion,
                    },
                    "hardware_attestation_verified": True,
                },
                "expected": {
                    "decision": result.decision,
                    "assurance_level": result.assurance_level,
                    "weighted_score": result.weighted_score,
                    "weights_applied": result.weights_applied,
                },
            })
    # 2026-12-03 photo-attack regression: a held photo satisfied L2,
    # L3's task #330 BPM-in-range gate zeroed confidence on 41.8-BPM
    # sway (pulse_detected=True yet confidence=0), L5 falsely fired
    # micro-saccade on hand-sway parallax. The (a) fix in this release
    # narrows L3 abstention so pulse_detected=True keeps L3 as a 0-vote
    # in the sum instead of renormalizing its weight away.
    #
    # Even with (a), these numbers still pass at 0.765 in low light
    # (0.9*0.50 + 0*0.10 + 0.15*0.10 + 0*0 + 1.0*0.30). This case
    # documents that gap: (a) alone is not enough; L5 must stop false-
    # firing on photo sway for this attack to fail. Tracked by the
    # next L5 microsaccade hardening task.
    photo_scores = LayerScores(
        layer2_challenge_completed=True,
        layer2_challenge_score=0.9,
        layer3_rppg_confidence=0.0,
        layer4_lbp_score=0.15,
        layer4_fourier_score=0.155,
        layer5_behavioral_score=1.0,
        layer3_pulse_detected=True,
    )
    photo_ambient = AmbientConditions(
        low_light_detected=True, motion_detected=False
    )
    result = orchestrate(photo_scores, photo_ambient, hardware_attestation_verified=True)
    cases.append({
        "name": "photo_attack_2026_12_03_a_narrowing_known_gap",
        "inputs": {
            "layer_scores": {
                "layer2_challenge_completed": True,
                "layer2_challenge_score": 0.9,
                "layer3_rppg_confidence": 0.0,
                "layer3_pulse_detected": True,
                "layer4_lbp_score": 0.15,
                "layer4_fourier_score": 0.155,
                "layer5_behavioral_score": 1.0,
            },
            "ambient_conditions": {
                "low_light_detected": True,
                "motion_detected": False,
            },
            "hardware_attestation_verified": True,
        },
        "expected": {
            "decision": result.decision,
            "assurance_level": result.assurance_level,
            "weighted_score": result.weighted_score,
            "weights_applied": result.weights_applied,
        },
    })
    _write("orchestrator", {"cases": cases})


# ---- Layer 3 rPPG fixtures ----------------------------------------------

def _rppg_rgb(bpm: float, n: int, fs: float, seed: int) -> np.ndarray:
    rng = np.random.default_rng(seed)
    t = np.arange(n) / fs
    pulse = np.sin(2 * np.pi * (bpm / 60.0) * t)
    r = 150.0 + 0.5 * rng.standard_normal(n)
    g = 120.0 + 20.0 * pulse + 0.5 * rng.standard_normal(n)
    b = 100.0 + 0.5 * rng.standard_normal(n)
    return np.stack([r, g, b], axis=1)


def _layer3_fixtures() -> None:
    cases = []
    for name, bpm in [("resting_72bpm", 72.0), ("fast_100bpm", 100.0)]:
        rgb = _rppg_rgb(bpm, MIN_SAMPLES_NORMAL, fs=30.0, seed=hash(name) & 0xFFFF)
        result = pos_rppg(rgb, fs=30.0, low_light=False)
        assert result is not None
        cases.append({
            "name": name,
            "inputs": {
                "fs": 30.0,
                "low_light": False,
                "rgb": rgb.tolist(),
            },
            "expected": result,
        })
    _write("layer3_rppg", {"cases": cases})


# ---- Layer 4 Fourier fixtures -------------------------------------------

def _gaussian_blob(seed: int = 0) -> np.ndarray:
    rng = np.random.default_rng(seed)
    size = 80
    yy, xx = np.indices((size, size))
    sigma = size / 2.0
    blob = 255.0 * np.exp(-((yy - size / 2) ** 2 + (xx - size / 2) ** 2) / (2 * sigma ** 2))
    # A hint of noise so the fixture is less of a degenerate pattern.
    blob += rng.standard_normal((size, size)) * 2
    return np.clip(blob, 0, 255).astype(np.uint8)


def _screen_pattern(seed: int = 0) -> np.ndarray:
    size = 80
    yy, xx = np.indices((size, size))
    blob = _gaussian_blob(seed).astype(np.float32)
    grid = 80.0 * np.sin(2 * np.pi * xx * 23.0 / size) * np.sin(2 * np.pi * yy * 23.0 / size)
    return np.clip(blob + grid, 0, 255).astype(np.uint8)


def _layer4_fourier_fixtures() -> None:
    cases = []
    for name, img in [
        ("live_blob", _gaussian_blob(seed=1)),
        ("replay_grid", _screen_pattern(seed=1)),
    ]:
        # Convert to BGR 3-channel because fourier_score hits cv2.cvtColor.
        bgr = np.stack([img, img, img], axis=-1)
        score = fourier_score(bgr)
        cases.append({
            "name": name,
            "inputs": {"size": img.shape[0], "gray": img.flatten().tolist()},
            "expected": {"fourier_score": float(score)},
        })
    _write("layer4_fourier", {"cases": cases})


# ---- Layer 5 behavioral fixtures ----------------------------------------

# Canonical neutral positions for every landmark Layer 5 reads. Picked
# to approximate a face centered at (0.5, 0.5) with the MediaPipe index
# layout the production pipeline sees. Keeps the generator honest: the
# variance check compares motion vectors across these indices, so each
# one has to be populated with a plausible position for the synthetic
# test to exercise the rigid-body vs articulated discrimination.
_CANONICAL_LANDMARKS = {
    1:   (0.50, 0.45),    # nose tip
    6:   (0.50, 0.40),    # nose bridge (upper)
    8:   (0.50, 0.42),
    9:   (0.50, 0.44),
    10:  (0.50, 0.30),    # forehead (per NodDetector)
    13:  (0.50, 0.60),    # upper lip center
    14:  (0.50, 0.62),    # lower lip center
    33:  (0.35, 0.50),    # left eye outer corner
    133: (0.45, 0.50),    # left eye inner corner
    263: (0.65, 0.50),    # right eye outer corner
    362: (0.55, 0.50),    # right eye inner corner
    61:  (0.40, 0.65),    # mouth corner left
    291: (0.60, 0.65),    # mouth corner right
    152: (0.50, 0.80),    # chin
    234: (0.25, 0.50),    # face anchor left
    454: (0.75, 0.50),    # face anchor right
    468: (0.40, 0.50),    # left iris center
    469: (0.41, 0.50),
    470: (0.40, 0.51),
    471: (0.39, 0.50),
    472: (0.40, 0.49),
    473: (0.60, 0.50),    # right iris center
}


def _landmark_sequence(
    n_frames: int,
    step: float,
    iris_step: float,
    seed: int,
    articulation: float = 0.0,
):
    """Build a synthetic 478-point landmark sequence for L5 fixtures.

    - `step` is the per-frame x oscillation amplitude (sign-alternating)
      applied to EVERY sampled landmark — a rigid head translation
      component that gives the nose-bridge its displacement signal.
    - `iris_step` is the *head-relative* iris saccade component layered
      on top of head motion; iris landmarks get an extra `iris_step * i`
      x-displacement so head-relative velocity = iris_step per frame.
    - `articulation` is a per-frame per-landmark random jitter amplitude
      applied to non-nose-bridge landmarks only. Kept as a parameter so
      microsaccade seed-replay stays byte-identical with the pre-Dec-2026
      fixtures; the score ladder itself no longer consumes per-landmark
      variance.
    """
    rng = np.random.default_rng(seed)
    nose_bridge = {6, 8, 9, 10}
    frames = []
    for i in range(n_frames):
        dx = step * ((i % 2) * 2 - 1)
        frame = [[0.0, 0.0]] * 478
        for lid, (cx, cy) in _CANONICAL_LANDMARKS.items():
            if lid in nose_bridge:
                frame[lid] = [cx + dx, cy]
                continue
            jx = float(rng.standard_normal()) * articulation if articulation > 0 else 0.0
            jy = float(rng.standard_normal()) * articulation if articulation > 0 else 0.0
            frame[lid] = [cx + dx + jx, cy + jy]
        # Iris saccade component layered on top of the canonical fill so
        # the saccade signal isn't absorbed by the articulation jitter.
        for lid in range(468, 473):
            base_x, base_y = _CANONICAL_LANDMARKS[lid]
            jx = float(rng.standard_normal()) * articulation if articulation > 0 else 0.0
            jy = float(rng.standard_normal()) * articulation if articulation > 0 else 0.0
            frame[lid] = [base_x + dx + iris_step * i + jx, base_y + jy]
        frames.append(frame)
    return frames


# ---- Layer 4 LBP fixtures -----------------------------------------------
#
# The Kotlin and Swift mirrors need to reproduce `lbp_histogram` byte-for-
# byte, because any drift against skimage's `local_binary_pattern(P=8, R=1,
# method='uniform')` flows into the Dense(59→5→1) TFLite model as a
# different feature vector and the "probability of live" diverges from the
# server's re-run. The fixture captures:
#   - 80×80 uint8 face crops (same shape the inference path sees)
#   - the Python-ground-truth 59-bin L1-normalized histogram
#   - the TFLite model's live-probability output (via the pure-numpy fused
#     replay — the two agreed to 1.5e-8 at export time, see export_tflite.py)
#
# Fixture is skipped silently if the trained classifier isn't on disk:
# Phase 5 Step 3 shipped the .tflite into the android-sdk assets but the
# .pkl is a model-registry artifact and may not be present in every clone.
# The Kotlin test must also tolerate a missing fixture (same reason).

LBP_PKL = Path(__file__).resolve().parents[3] / "core" / "models" / "lbp_classifier.pkl"


def _random_face_crop(seed: int) -> np.ndarray:
    """80×80 uint8 image with a dim face-sized blob plus noise. The LBP
    output is dominated by the noise, which is the point — we want the
    fixture to exercise all 59 histogram bins (noise → mixed uniform +
    non-uniform codes) rather than a flat blob that collapses to a single
    bin."""
    rng = np.random.default_rng(seed)
    size = 80
    yy, xx = np.indices((size, size))
    blob = 180.0 * np.exp(-((yy - 40) ** 2 + (xx - 40) ** 2) / (2 * 25.0 ** 2))
    noise = rng.integers(-20, 20, size=(size, size))
    img = np.clip(blob + noise, 0, 255).astype(np.uint8)
    return img


def _layer4_lbp_fixtures() -> None:
    if not LBP_PKL.exists():
        print(f"skip layer4_lbp fixture — {LBP_PKL} not present")
        return
    import joblib  # local import so fixture gen w/o joblib still runs other sections
    from skimage.feature import local_binary_pattern

    model = joblib.load(LBP_PKL)
    w1, b1, w2, b2 = fused_weights(model)

    cases = []
    for seed in (1, 2, 3):
        img = _random_face_crop(seed)
        lbp = local_binary_pattern(img, P=8, R=1, method="uniform")
        hist, _ = np.histogram(lbp.ravel(), bins=59, range=(0, 59))
        total = int(hist.sum())
        hist_norm = (hist.astype(np.float64) / total) if total > 0 else hist.astype(np.float64)
        score = float(fused_predict_proba_live(hist_norm[None, :].astype(np.float32), w1, b1, w2, b2)[0])
        cases.append({
            "name": f"random_seed_{seed}",
            "inputs": {"size": int(img.shape[0]), "gray": img.flatten().tolist()},
            "expected": {
                "histogram": hist_norm.tolist(),
                "lbp_score": score,
            },
        })
    _write("layer4_lbp", {"cases": cases})


def _layer5_fixtures() -> None:
    cases = []
    # Dec 2026 ladder is 2 branches:
    #   - mean_disp > DISPLACEMENT_NATURAL_UPPER (0.010) → EXCESSIVE (0.6)
    #   - otherwise                                      → NATURAL (1.0)
    # The pre-Dec-2026 variance gate was removed once live on-device
    # variance overlapped the photo-min; L2/L3/L4 carry photo detection.
    # `step` was lowered 0.005 → 0.003 alongside the Dec 2026 threshold
    # drop (0.015 → 0.010) so natural-motion scenarios stay firmly below
    # EXCESSIVE with float-precision headroom; the Dec 2026 microsaccade
    # switch to `iris − eye_midpoint` also needed a smaller articulation
    # value (0.003 → 0.001) so eye-corner jitter doesn't dominate the
    # iris-in-eye velocity signal.
    scenarios = [
        ("natural_jitter_no_saccade",     {"step": 0.003, "iris_step": 0.0001, "frames": 60, "articulation": 0.001}),
        ("still_face_no_saccade",         {"step": 0.0,   "iris_step": 0.0,    "frames": 60, "articulation": 0.0}),
        ("natural_with_saccade",          {"step": 0.003, "iris_step": 0.03,   "frames": 10, "articulation": 0.003}),
    ]
    for name, cfg in scenarios:
        frames = _landmark_sequence(
            cfg["frames"],
            cfg["step"],
            cfg["iris_step"],
            seed=1,
            articulation=cfg["articulation"],
        )
        score = micro_movement_score(frames)
        saccade = detect_microsaccades(frames)
        cases.append({
            "name": name,
            "inputs": {"landmarks": frames},
            "expected": {
                "behavioral_score": score,
                "microsaccade_detected": saccade,
            },
        })
    _write("layer5_behavioral", {"cases": cases})


def main() -> None:
    _orchestrator_fixtures()
    _layer3_fixtures()
    _layer4_fourier_fixtures()
    _layer4_lbp_fixtures()
    _layer5_fixtures()


if __name__ == "__main__":
    main()
