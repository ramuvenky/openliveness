"""Layer 3 POS rPPG parity tests."""

from __future__ import annotations

import math

import numpy as np
import pytest

from core.algorithms.layer3_rppg_pos import (
    BPM_IN_RANGE_HI,
    BPM_IN_RANGE_LO,
    MIN_SAMPLES_NORMAL,
    SNR_THRESHOLD_DB_LOW_LIGHT,
    SNR_THRESHOLD_DB_NORMAL,
    confidence_for_snr,
    pos_rppg,
)


def _synthetic_pulse_rgb(bpm: float, n: int, fs: float = 30.0, snr: float = 20.0) -> np.ndarray:
    """Build an R/G/B stream where G has a strong pulse-band sinusoid.

    POS mixes R/G/B via `3R - 2G` + `1.5R + G - 1.5B`, so a G-only
    oscillation projects into both s1 and s2 and produces a clean peak
    at the expected bpm — same shape a real cheek crop would show.
    """
    rng = np.random.default_rng(42)
    t = np.arange(n) / fs
    freq_hz = bpm / 60.0
    pulse = np.sin(2 * np.pi * freq_hz * t)
    r = 150.0 + 0.5 * rng.standard_normal(n)
    g = 120.0 + snr * pulse + 0.5 * rng.standard_normal(n)
    b = 100.0 + 0.5 * rng.standard_normal(n)
    return np.stack([r, g, b], axis=1)


def test_pulse_in_valid_window_detected():
    rgb = _synthetic_pulse_rgb(bpm=72.0, n=MIN_SAMPLES_NORMAL)
    result = pos_rppg(rgb, fs=30.0)
    assert result is not None
    assert result["pulse_detected"] is True
    assert result["bpm_in_range"] is True
    assert BPM_IN_RANGE_LO <= result["bpm"] <= BPM_IN_RANGE_HI
    # Confidence must be positive when pulse_detected; the anchor
    # guarantees this per `confidence_for_snr`.
    assert result["confidence"] > 0.0


def test_too_few_samples_returns_none():
    rgb = _synthetic_pulse_rgb(bpm=72.0, n=MIN_SAMPLES_NORMAL - 1)
    assert pos_rppg(rgb, fs=30.0) is None


def test_zero_mean_channel_returns_none():
    """A black-frame channel (mean <= 0) collapses POS normalization."""
    n = MIN_SAMPLES_NORMAL
    rgb = _synthetic_pulse_rgb(bpm=72.0, n=n)
    rgb[:, 2] = 0.0  # kill the B channel
    assert pos_rppg(rgb, fs=30.0) is None


def test_low_light_requires_longer_window():
    """MIN_SAMPLES_LOW_LIGHT=600 — a MIN_SAMPLES_NORMAL window must None out."""
    rgb = _synthetic_pulse_rgb(bpm=72.0, n=MIN_SAMPLES_NORMAL)
    assert pos_rppg(rgb, fs=30.0, low_light=True) is None


def test_confidence_mapping_anchors_to_active_threshold():
    """A SNR exactly at the normal threshold yields confidence 0.0;
    at threshold+ramp, confidence 1.0; low_light no longer scales down
    (LOW_LIGHT_CONFIDENCE_SCALE=1.0 since 2026-12-03). Ramp is 7 dB."""
    assert confidence_for_snr(SNR_THRESHOLD_DB_NORMAL, low_light=False) == 0.0
    assert confidence_for_snr(SNR_THRESHOLD_DB_NORMAL + 7, low_light=False) == 1.0
    assert confidence_for_snr(SNR_THRESHOLD_DB_LOW_LIGHT + 7, low_light=True) == pytest.approx(1.0)
    # Mid-ramp sanity: half-way on the ramp lands at 0.5 regardless of
    # ambient. Locks in the 1.0 value of LOW_LIGHT_CONFIDENCE_SCALE.
    assert confidence_for_snr(SNR_THRESHOLD_DB_LOW_LIGHT + 3.5, low_light=True) == pytest.approx(0.5)
    assert confidence_for_snr(0.0, low_light=False) == 0.0  # clamped from negative


def test_out_of_physio_range_pulse_flagged():
    """A 150 BPM pulse (2.5 Hz — above the valid-user ceiling 110 but
    inside the frequency band 42-180) must be pulse_detected=True,
    bpm_in_range=False, AND confidence=0.0. The last part is the gate
    that keeps the orchestrator from counting a hand-sway signal on a
    handheld photo (sways below 45 BPM / 0.75 Hz — same mechanism,
    below the floor instead of above the ceiling) as a live-pulse vote."""
    rgb = _synthetic_pulse_rgb(bpm=150.0, n=MIN_SAMPLES_NORMAL)
    result = pos_rppg(rgb, fs=30.0)
    assert result is not None
    assert result["pulse_detected"] is True
    assert result["bpm_in_range"] is False
    assert result["confidence"] == 0.0


def test_fft_mask_floor_matches_physio_floor():
    """The FFT in-band mask floor (LOW_FREQ_HZ=0.7 Hz) is the real
    low-end protection: at N=MIN_SAMPLES_NORMAL=360, fs=30, bin width
    is 30/360 ≈ 0.0833 Hz and the first in-band bin is at 9·0.0833 =
    0.75 Hz = 45 BPM, which equals BPM_IN_RANGE_LO. A sub-45 input
    therefore cannot survive the mask — the detected bpm snaps up to
    the 45 BPM bin rather than falling below the gate.

    This locks in the invariant that any future lowering of
    BPM_IN_RANGE_LO without matching LOW_FREQ_HZ is dead code: the
    mask is the tighter floor. If someone later lowers LOW_FREQ_HZ,
    this test fails and the gate's low branch becomes live — which is
    exactly when the paired check needs to be rewritten."""
    rgb = _synthetic_pulse_rgb(bpm=44.0, n=MIN_SAMPLES_NORMAL)
    result = pos_rppg(rgb, fs=30.0)
    assert result is not None
    assert result["bpm"] >= BPM_IN_RANGE_LO
