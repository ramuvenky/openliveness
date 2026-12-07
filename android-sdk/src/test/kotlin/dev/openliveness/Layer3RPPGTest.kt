package dev.openliveness

import dev.openliveness.layers.Layer3RPPG
import dev.openliveness.layers.RGBSample
import kotlin.math.PI
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Phase 4 Step 4 — Layer 3 POS-rPPG unit tests. Mirrors the Python
 * reference in docs/Spec.md §1356-1405.
 *
 * The pure-G-channel sinusoid tests are the load-bearing ones: they
 * exercise the POS projection + DFT math end-to-end on an analytically
 * tractable input (a pure G-only sine projects to `p = -1 - 4k·sin(ωt)`
 * after Step 2 + Step 3, so after the DC subtract the output is a clean
 * single-bin sinusoid at the drive frequency). Any arithmetic drift in
 * the projection coefficients or DFT bin indexing will shift the peak,
 * fail the bpm assertion, and point directly at the broken step.
 *
 * The iOS sibling (Sources/OpenLivenessTests/Layer3RPPGTests.swift, due
 * in Phase 4 iOS mirror) must assert the same numeric branches, so a
 * threshold / coefficient tweak on one platform trips its sibling rather
 * than drifting the server's weighted-score re-run.
 */
class Layer3RPPGTest {

    // Build a session of G-channel sinusoid samples: constant R/B, G
    // modulated at `freqHz` with `(amp/greenMean)` fractional amplitude.
    // Timestamps step by 1/fs so the computed capture rate matches `fs`
    // exactly — tests that want to verify the timestamp-derived path can
    // override `fs` without changing the sample count.
    private fun feedSineG(
        rppg: Layer3RPPG,
        n: Int,
        fs: Float = 30f,
        freqHz: Float = 1f,
        greenMean: Float = 130f,
        amp: Float = 2.6f,
        redMean: Float = 100f,
        blueMean: Float = 90f,
    ) {
        val dt = 1.0 / fs
        for (i in 0 until n) {
            val t = i * dt
            val g = greenMean + amp * sin(2.0 * PI * freqHz * t).toFloat()
            rppg.onSample(RGBSample(red = redMean, green = g, blue = blueMean, timestampSeconds = t))
        }
    }

    // MARK: - Preconditions / null paths

    @Test
    fun `empty compute returns null`() {
        val l = Layer3RPPG()
        assertNull(l.compute())
        assertNull(l.compute(lowLight = true))
    }

    @Test
    fun `insufficient samples normal returns null`() {
        val l = Layer3RPPG()
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_NORMAL - 1)
        assertEquals(Layer3RPPG.MIN_SAMPLES_NORMAL - 1, l.sampleCount)
        assertNull(l.compute())
    }

    @Test
    fun `insufficient samples low-light returns null`() {
        val l = Layer3RPPG()
        // Enough for normal mode, not enough for low-light. Confirms the
        // low-light threshold is actually applied (not silently reusing
        // the normal 360-sample bar).
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_LOW_LIGHT - 1)
        assertNull(l.compute(lowLight = true))
        // Same samples DO suffice in normal mode.
        assertNotNull(l.compute(lowLight = false))
    }

    @Test
    fun `zero red mean returns null`() {
        val l = Layer3RPPG()
        // Red = 0 across the whole window → meanR = 0 → the Step-1
        // division would NaN out. Null is the contract.
        for (i in 0 until Layer3RPPG.MIN_SAMPLES_NORMAL) {
            l.onSample(RGBSample(red = 0f, green = 130f, blue = 90f, timestampSeconds = i / 30.0))
        }
        assertNull(l.compute())
    }

    @Test
    fun `constant input returns null via zero std guard`() {
        val l = Layer3RPPG()
        // Every channel is constant → s2 is constant → stdS2 = 0 → the
        // alpha division would be degenerate. Null guards the pipeline.
        for (i in 0 until Layer3RPPG.MIN_SAMPLES_NORMAL) {
            l.onSample(RGBSample(red = 100f, green = 130f, blue = 90f, timestampSeconds = i / 30.0))
        }
        assertNull(l.compute())
    }

    // MARK: - Core signal detection

    @Test
    fun `pure G-channel 1Hz sinusoid detects at 60 BPM in-range`() {
        val l = Layer3RPPG()
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_NORMAL, fs = 30f, freqHz = 1f)
        val r = l.compute()
        assertNotNull(r)
        r!!
        // Bin resolution 30/360 ≈ 0.0833 Hz → 1 Hz lands on bin 12 exactly.
        // bpm = 0.0833 * 12 * 60 = 60 — expect no float wobble beyond ~0.5.
        assertEquals(60f, r.bpm, 0.5f)
        assertTrue(r.pulseDetected, "pure sine should clear 3 dB threshold")
        assertTrue(r.bpmInRange, "60 BPM is inside [50, 110]")
        // SNR for a pure monochromatic peak over ~27 in-band bins is
        // ~10·log10(27) ≈ 14.3 dB — well past the +10 dB ramp top → 1.0.
        assertEquals(1f, r.confidence, 0.001f)
    }

    @Test
    fun `out-of-range frequency flags bpmInRange false and zeroes confidence`() {
        val l = Layer3RPPG()
        // 2.5 Hz = 150 BPM — inside the valid detection band [0.7, 3.0 Hz]
        // but outside the valid-user window [45, 110 BPM]. Must ALSO
        // zero confidence so the orchestrator (which only reads
        // confidence from LayerScores) can't count out-of-band motion
        // as a live-pulse vote. The same gate applies on the low end
        // (<45 BPM, e.g. a very slow photo sway); here we exercise the
        // ceiling branch because 150 BPM is easy to synthesise from a
        // pure sinusoid and the gate's symmetry is validated at both
        // boundaries by the Python mirror tests.
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_NORMAL, fs = 30f, freqHz = 2.5f)
        val r = l.compute()
        assertNotNull(r)
        r!!
        assertEquals(150f, r.bpm, 0.5f)
        assertTrue(r.pulseDetected)
        assertFalse(r.bpmInRange)
        assertEquals(0f, r.confidence, 1e-6f)
    }

    // MARK: - fs is derived from timestamps, not nominal

    @Test
    fun `fs derived from timestamps - 60Hz actual still peaks at 60 BPM`() {
        val l = Layer3RPPG()
        // MIN_SAMPLES_NORMAL samples spanning (N-1)/fs seconds → derived
        // fs ≈ 60 Hz. If the code wrongly used NOMINAL_FS = 30, the bin
        // at the 1-Hz drive would compute as bpm = 30, not 60. This test
        // is specifically the "did fs come from timestamps" assertion.
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_NORMAL, fs = 60f, freqHz = 1f)
        val r = l.compute()
        assertNotNull(r)
        r!!
        assertEquals(60f, r.bpm, 1f)
    }

    // MARK: - Low-light mode scales confidence

    @Test
    fun `low-light mode scales confidence by 0_7`() {
        val l = Layer3RPPG()
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_LOW_LIGHT, fs = 30f, freqHz = 1f)
        val normal = l.compute(lowLight = false)
        val lowLight = l.compute(lowLight = true)
        assertNotNull(normal)
        assertNotNull(lowLight)
        normal!!
        lowLight!!
        // Both see the same signal → same bpm / snrDb / pulseDetected.
        assertEquals(normal.bpm, lowLight.bpm, 0.01f)
        assertEquals(normal.snrDb, lowLight.snrDb, 0.01f)
        assertTrue(normal.pulseDetected && lowLight.pulseDetected)
        // Confidence ramp hits 1.0 in normal mode on a pure sine. Since
        // LOW_LIGHT_CONFIDENCE_SCALE=1.0 (2026-12-03 — see Layer3RPPG
        // constant kdoc), low-light tracks normal exactly when both
        // clear their respective threshold+ramp.
        assertEquals(1f, normal.confidence, 0.001f)
        assertEquals(1f, lowLight.confidence, 0.001f)
    }

    // MARK: - State management

    @Test
    fun `MAX_SAMPLES cap prevents unbounded growth`() {
        val l = Layer3RPPG()
        // Push well past the cap. All further samples should be dropped
        // on the floor — a stuck sink can't eat heap unbounded.
        feedSineG(l, n = Layer3RPPG.MAX_SAMPLES + 500)
        assertEquals(Layer3RPPG.MAX_SAMPLES, l.sampleCount)
    }

    @Test
    fun `reset clears samples and allows reuse`() {
        val l = Layer3RPPG()
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_NORMAL)
        assertEquals(Layer3RPPG.MIN_SAMPLES_NORMAL, l.sampleCount)
        assertNotNull(l.compute())
        l.reset()
        assertEquals(0, l.sampleCount)
        assertNull(l.compute())
        // After reset the same instance should accept a fresh session.
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_NORMAL, freqHz = 1.5f)
        val r = l.compute()
        assertNotNull(r)
        assertEquals(90f, r!!.bpm, 0.5f)
    }

    // MARK: - DFT math pinned directly

    // MARK: - confidenceForSnr helper (anchored to active threshold)

    @Test
    fun `confidenceForSnr normal mode ramps linearly from active threshold`() {
        // Ramp zeros at the active threshold (3 dB in normal mode) and
        // hits 1.0 at threshold+CONFIDENCE_RAMP_DB (7 dB → tops at 10 dB).
        // 2026-12-03: ramp shortened from 10→7 dB after live-user conf
        // was stuck at 0.5-0.7 for honest pulses — see constant kdoc.
        assertEquals(0f, Layer3RPPG.confidenceForSnr(3f, lowLight = false), 1e-6f)
        // Ramp midpoint: at (3 + 7/2) = 6.5 dB → 0.5.
        assertEquals(0.5f, Layer3RPPG.confidenceForSnr(6.5f, lowLight = false), 1e-6f)
        assertEquals(1f, Layer3RPPG.confidenceForSnr(10f, lowLight = false), 1e-6f)
        // Below threshold → clamped to 0. Above ramp top → clamped to 1.
        assertEquals(0f, Layer3RPPG.confidenceForSnr(0f, lowLight = false), 1e-6f)
        assertEquals(1f, Layer3RPPG.confidenceForSnr(50f, lowLight = false), 1e-6f)
    }

    @Test
    fun `confidenceForSnr low-light mode anchors at low-light threshold`() {
        // Low-light threshold = 2 dB; ramp = 7 dB wide;
        // LOW_LIGHT_CONFIDENCE_SCALE=1.0 since 2026-12-03 (the threshold
        // relaxation already accounts for noise — no extra damp). A
        // session right at the low-light detection bar must report
        // confidence=0, not a bogus positive from the old normal-anchor
        // formula.
        assertEquals(0f, Layer3RPPG.confidenceForSnr(2f, lowLight = true), 1e-6f)
        // Ramp midpoint: at (2 + 7/2) = 5.5 dB → 0.5.
        assertEquals(0.5f, Layer3RPPG.confidenceForSnr(5.5f, lowLight = true), 1e-6f)
        // Ramp top: at 9 dB → 1.0 (scale is a no-op).
        assertEquals(1f, Layer3RPPG.confidenceForSnr(9f, lowLight = true), 1e-6f)
    }

    // MARK: - Finalise latch (idempotent compute + frozen onSample)

    @Test
    fun `compute freezes the sample buffer against late onSample`() {
        // M2+L6: Pre-fix, a late analyzer-thread frame arriving after
        // CDLSession had already read scores could grow sampleCount
        // past MIN_SAMPLES — making a next compute() report a BPM
        // shifted by a different-length DFT than the one the server
        // got told about. The latch inside snapshotAndFinalise freezes
        // the buffer at the first compute() call.
        val l = Layer3RPPG()
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_NORMAL, fs = 30f, freqHz = 1f)
        val first = l.compute()
        assertNotNull(first)
        val preCount = l.sampleCount
        // Push 500 more late-arriving frames. Pre-fix, sampleCount
        // would jump by 500; post-fix it must stay at preCount.
        for (i in 0 until 500) {
            l.onSample(RGBSample(red = 100f, green = 999f, blue = 90f, timestampSeconds = 100.0 + i))
        }
        assertEquals(preCount, l.sampleCount, "post-compute onSample must be a no-op")
        // Same input + same lowLight → bitwise-equal result on the
        // second call because the sample buffer is frozen.
        val second = l.compute()
        assertEquals(first, second)
    }

    @Test
    fun `reset clears finalised latch so onSample resumes accepting`() {
        // L6: reset() must also clear the finalised flag or re-using
        // the instance after reset would produce silent zero-sample
        // sessions.
        val l = Layer3RPPG()
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_NORMAL)
        assertNotNull(l.compute())
        l.reset()
        // Post-reset onSample must take effect again.
        l.onSample(RGBSample(red = 100f, green = 130f, blue = 90f, timestampSeconds = 0.0))
        assertEquals(1, l.sampleCount)
    }

    // MARK: - Ingest gate (motion-period exclusion)

    @Test
    fun `ingest gate defaults open so direct onSample use works unchanged`() {
        // Fresh instance must accept samples without any explicit
        // setGateOpen(true) call — all existing tests + any direct
        // consumer (unit tests, offline tooling) depend on this default.
        val l = Layer3RPPG()
        l.onSample(RGBSample(red = 100f, green = 130f, blue = 90f, timestampSeconds = 0.0))
        assertEquals(1, l.sampleCount)
    }

    @Test
    fun `closed ingest gate drops samples on the floor`() {
        // CDLSession closes the gate around the Layer-2 challenge window
        // so motion frames never enter the FFT buffer. The drop must be
        // a no-op: no buffer growth, no timestamp side effects — a frame
        // arriving during a gaze turn must leave zero trace.
        val l = Layer3RPPG()
        l.setGateOpen(false)
        for (i in 0 until 100) {
            l.onSample(RGBSample(red = 100f, green = 130f, blue = 90f, timestampSeconds = i / 30.0))
        }
        assertEquals(0, l.sampleCount)
    }

    @Test
    fun `re-opening gate resumes sample acceptance mid-session`() {
        // The production flow is: gate OPEN → reset() → gate CLOSED
        // (challenge) → gate OPEN (extension). Samples collected after
        // the re-open must land normally. Also verifies that closing
        // then reopening doesn't accidentally leave the finalised latch
        // in a bad state — compute on a fresh post-reopen window must
        // return a non-null result.
        val l = Layer3RPPG()
        l.setGateOpen(false)
        feedSineG(l, n = 60)                 // noise during "challenge"; all dropped
        assertEquals(0, l.sampleCount)
        l.setGateOpen(true)
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_NORMAL, freqHz = 1f)
        assertEquals(Layer3RPPG.MIN_SAMPLES_NORMAL, l.sampleCount)
        val r = l.compute()
        assertNotNull(r)
        assertEquals(60f, r!!.bpm, 0.5f, "post-reopen DFT must see clean sine, not gated prefix")
    }

    @Test
    fun `reset re-opens the gate`() {
        // reset() is the session-restart hook; a stuck-closed gate would
        // produce silent zero-sample sessions on the second run. Must
        // restore to the fresh-instance default.
        val l = Layer3RPPG()
        l.setGateOpen(false)
        l.reset()
        l.onSample(RGBSample(red = 100f, green = 130f, blue = 90f, timestampSeconds = 0.0))
        assertEquals(1, l.sampleCount, "reset must leave the gate open")
    }

    // MARK: - fs physical sanity bounds (M3)

    @Test
    fun `fs above physical cap returns null`() {
        val l = Layer3RPPG()
        // 150 Hz is above MAX_PHYSICAL_FS (90 Hz) — a timestamp-collapse
        // bug that packs MIN_SAMPLES_NORMAL into ~2.4 seconds. Pre-fix
        // the DFT would run with a nonsense frequency axis and silently
        // report the wrong BPM.
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_NORMAL, fs = 150f, freqHz = 1f)
        assertNull(l.compute())
    }

    @Test
    fun `fs below physical floor returns null`() {
        val l = Layer3RPPG()
        // 10 Hz is below MIN_PHYSICAL_FS (15 Hz) — a stuck sampler on
        // a thermal-throttled device. Signal is unusable regardless.
        feedSineG(l, n = Layer3RPPG.MIN_SAMPLES_NORMAL, fs = 10f, freqHz = 1f)
        assertNull(l.compute())
    }

    @Test
    fun `powerSpectrum peaks at expected bin for pure sinusoid`() {
        val l = Layer3RPPG()
        val n = 128
        val targetBin = 7
        val x = FloatArray(n) { sin(2.0 * PI * targetBin * it / n).toFloat() }
        val powers = l.powerSpectrum(x)
        // DC bin must be ~0 (zero-mean sine) — not just small.
        assertTrue(powers[0] < 1e-3f, "DC bin should be ~0 for zero-mean sine, got ${powers[0]}")
        // Peak should land exactly at targetBin.
        var peakBin = 0
        var peakPower = powers[0]
        for (k in 1 until powers.size) {
            if (powers[k] > peakPower) {
                peakPower = powers[k]
                peakBin = k
            }
        }
        assertEquals(targetBin, peakBin)
        // Energy is tightly concentrated — the next-strongest bin should
        // be orders of magnitude smaller (float round-off, not leakage,
        // because targetBin divides n evenly).
        var secondPeak = 0f
        for (k in powers.indices) {
            if (k != peakBin && powers[k] > secondPeak) secondPeak = powers[k]
        }
        assertTrue(peakPower > 1e6f * secondPeak, "peak=$peakPower second=$secondPeak")
    }
}
