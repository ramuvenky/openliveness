package dev.openliveness

import android.content.Context
import android.util.Log
import dev.openliveness.attestation.AttestationBuilder
import dev.openliveness.attestation.PlayIntegrityClient
import dev.openliveness.attestation.PlayIntegrityService
import dev.openliveness.layers.ChallengeResult
import dev.openliveness.layers.ChallengeSequencer
import dev.openliveness.layers.LandmarkStream
import dev.openliveness.layers.Layer2Runner
import dev.openliveness.layers.Layer3RPPG
import dev.openliveness.layers.Layer4Texture
import dev.openliveness.layers.Layer5Behavioral
import dev.openliveness.sensors.AmbientConditionsSampler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.MessageDigest
// java.util.Base64 (not android.util.Base64) so the hash helper also
// works under JVM unit tests — android.util.* returns stubs when
// `isReturnDefaultValues = true`, which would silently produce null for
// the hash and mask a real bug.
import java.util.Base64

/**
 * Entry point for the Android side of a CDL session. Construct from the
 * scanned QRPayload and a Context, call start(), and the SDK walks the
 * full flow: open WebSocket → wait for session_acknowledged → run
 * liveness → POST signed attestation → return relay response.
 */
class CDLSession(
    val payload: QRPayload,
    context: Context,
    /** Overridable so tests can exercise the timeout path without waiting 30 s. */
    private val ackTimeoutMs: Long = DEFAULT_ACK_TIMEOUT_MS,
    /** Google Cloud project number for Play Integrity Standard. Required
     *  for hardware attestation — Standard's `prepareIntegrityToken` call
     *  rejects the warm-up without it. Pass `null` to opt out of hardware
     *  attestation entirely; `requestDeviceAttestation` short-circuits to
     *  `HwStatus.UNSUPPORTED` without ever touching Play Services (the
     *  relay then clusters the session as software_only). Integrators
     *  running on an AOSP-only fleet or during Phase-1 e2e CI should pass
     *  null; everyone shipping to Play Store must pass their real project
     *  number. Find it in Cloud Console → Project Settings → "Project
     *  number" (the all-digit value, not the alphanumeric project ID). */
    private val cloudProjectNumber: Long? = null,
    /** Overridable so tests can stub the Play Integrity dependency, which is
     *  unavailable off-device. Default resolves against the real service
     *  when [cloudProjectNumber] is non-null; when null, the stub below is
     *  never consulted because `requestDeviceAttestation` short-circuits
     *  before reaching the client. */
    playIntegrity: PlayIntegrityClient? = null,
    /** Live-camera landmark source. Required: a CDLSession without a
     *  landmark stream cannot produce real liveness scores. In production
     *  callers construct this via [CDLSession.withFrontCamera], which
     *  guarantees it is pre-wired to the matching Layer3RPPG + Layer4Texture.
     *  Tests may inject a [LandmarkStream] fake directly. */
    private val landmarkStream: LandmarkStream,
    /** Layer-3 POS-rPPG collector. Must be the SAME instance passed as
     *  `rgbSink` to [landmarkStream] — the init-time [checkLayer3Wiring]
     *  enforces reference equality so a drift in the two constructions
     *  can't silently route samples away from the scorer.
     *
     *  **One-session-use**: the collector accumulates monotonically up to
     *  [Layer3RPPG.MAX_SAMPLES]. Create a fresh instance per session the
     *  same way [MediaPipeLandmarkStream] is one-session-use, or call
     *  `.reset()` before re-binding. When `compute()` returns null (not
     *  enough samples / degenerate signal), the attestation reports
     *  Layer-3 as failed (pulseDetected=false, bpmInRange=false,
     *  confidence=0f) — honest failure, not an optimistic fallback. */
    private val layer3: Layer3RPPG,
    /** Layer-4 texture analyser. Must be the SAME instance passed as
     *  `faceCropSink` to [landmarkStream] — the init-time [checkLayer4Wiring]
     *  enforces reference equality for the same drift-prevention reason
     *  as [layer3]. Reads [Layer4Texture.lbpScore] + [Layer4Texture.fourierScore]
     *  at session end and folds them into layerScores. */
    private val layer4: Layer4Texture,
    /** Optional ambient sampler. When non-null, [start] registers the
     *  light + accelerometer listeners around the capture lifecycle and
     *  the orchestrator reads real `low_light_detected` /
     *  `motion_detected` flags from the device sensors. When null (the
     *  default and pre-Phase-4 behavior), ambient flags stay at their
     *  safe defaults (both false) so the orchestrator's ambient-aware
     *  branches are inert — a known-conservative path kept for
     *  harnesses that haven't opted in yet.
     *
     *  Threading: the sampler's `start()` / `stop()` + `snapshot()` are
     *  all safe from any thread (see [AmbientConditionsSampler] kdoc),
     *  so we don't need a dispatch hop. */
    private val ambientSampler: AmbientConditionsSampler? = null,
    /** UI-side progress callback. Fired on every WS processing_update
     *  with the same (progress, currentLayer) pair the server sees, so
     *  the sample app's prompt overlay can advance in lockstep with the
     *  server view. Invoked on the IO dispatcher — implementations that
     *  touch Views must post to main themselves. Default null so unit
     *  tests and headless callers aren't forced to supply one. */
    private val onProgress: ((progress: Float, currentLayer: String) -> Unit)? = null,
    /** Upper bound on how long [runLiveness] keeps the camera stream
     *  open AFTER the Layer-2 challenge completes, waiting for Layer-3
     *  POS-rPPG to accumulate [Layer3RPPG.MIN_SAMPLES_NORMAL] (or
     *  _LOW_LIGHT) samples. Needed because the challenge can finish in
     *  under 3s while Layer 3 needs ≥10s of frames to lock a pulse —
     *  without this wait, Layer 3 silently abstains and a screen-
     *  replay attack bypasses the one defense designed to spot screens
     *  (displays have no blood flow). Overridable so JVM unit tests
     *  with FakeStream (which never pushes samples via CameraX) can
     *  pass 0 to skip the wait entirely; production callers must use
     *  the default. */
    private val layer3CaptureExtensionMs: Long = DEFAULT_LAYER3_CAPTURE_EXTENSION_MS,
) {

    // Pin to applicationContext so the session never retains an Activity.
    // Phase 2's PlayIntegrityService captures this reference for the
    // lifetime of the request; if a caller passed an Activity we'd leak
    // the whole Activity + view hierarchy once start() suspends.
    private val context: Context = context.applicationContext ?: context
    private val playIntegrity: PlayIntegrityClient? = when {
        playIntegrity != null -> playIntegrity
        cloudProjectNumber != null -> PlayIntegrityService(this.context, cloudProjectNumber)
        // Null when the integrator opted out of hardware attestation
        // (cloudProjectNumber == null) AND no test stub was injected;
        // requestDeviceAttestation reads this directly and short-circuits.
        else -> null
    }

    private val relay = RelayClient(payload.relay_http)
    private var webSocket: WebSocket? = null

    init {
        checkLayer3Wiring(layer3, landmarkStream)
        checkLayer4Wiring(layer4, landmarkStream)
    }

    suspend fun start(): RelayClient.CompleteResponse {
        // Register sensors as early as possible so the first readings
        // land well before `snapshot()` fires. The outer try/finally
        // guarantees `.stop()` runs even if openWebSocket or
        // waitForAcknowledgement throw — a session that fails mid-ack
        // must not leak sensor registrations.
        ambientSampler?.start()
        try {
            openWebSocket()
            try {
                waitForAcknowledgement()

                // Phase 4 Step 8 — real ambient reading when a sampler
                // was wired; falls back to the default-false
                // AmbientConditions when the caller opted out. Snapshot
                // happens AFTER waitForAcknowledgement so the sensors
                // have had time to fire a first event tick during the
                // WS handshake (TYPE_LIGHT @ SENSOR_DELAY_NORMAL fires
                // every ~200ms; the handshake alone is usually enough).
                // Taken just once per session — a 10-15s liveness run
                // doesn't warrant re-sampling.
                val ambient = ambientSampler?.snapshot() ?: AmbientConditions()
                val (scores, challengeResult) = runLiveness(ambient)
                // Pre-compute the decision once so the attestation payload and
                // the signed assertion (future Phase 2+ platforms that need
                // signed client data) stay in sync even if the decision function
                // ever becomes non-deterministic.
                val decision = LivenessOrchestrator().orchestrate(scores, ambient).decision
                Log.i(
                    LOG_TAG,
                    "liveness scores: " +
                    "l2(completed=${scores.layer2ChallengeCompleted} score=${"%.3f".format(scores.layer2ChallengeScore)}) " +
                    "l3(pulse=${scores.layer3PulseDetected} bpm=${scores.layer3BpmInRange} conf=${"%.3f".format(scores.layer3RppgConfidence)}) " +
                    "l4(lbp=${"%.3f".format(scores.layer4LbpScore)} fourier=${"%.3f".format(scores.layer4FourierScore)}) " +
                    "l5(behavioral=${"%.3f".format(scores.layer5BehavioralScore)} microsaccade=${scores.layer5MicrosaccadeDetected}) " +
                    "ambient(lowLight=${ambient.lowLightDetected} motion=${ambient.motionDetected}) " +
                    "→ decision=$decision"
                )
                val hw = requestDeviceAttestation(decision)
                val attestation = AttestationBuilder.build(
                    context = context,
                    session = this,
                    layerScores = scores,
                    ambient = ambient,
                    livenessDecision = decision,
                    deviceAttestation = hw.token,
                    hwAttestationStatus = hw.status,
                    challengeResult = challengeResult,
                )
                return relay.submitAttestation(payload.session_id, attestation)
            } finally {
                closeWebSocket()
            }
        } finally {
            ambientSampler?.stop()
        }
    }

    /**
     * Returns real Layer-2 scores + the sequencer's ChallengeResult. All
     * detection layers are required to be wired by the constructor — the
     * builder guarantees the attestation always carries real detector
     * output.
     */
    internal suspend fun runLiveness(ambient: AmbientConditions): Pair<LayerScores, ChallengeResult> {
        // Clear any residual samples before a (re)run — in practice the
        // init-time wiring check forbids re-using a Layer3RPPG whose
        // compute() has already finalised (its `finalised` latch would
        // reject new samples anyway), but a caller who legitimately re-
        // invokes start() on the same CDLSession must not inherit stale
        // samples from the earlier run. Calling reset() also clears the
        // finalised latch so a fresh buffer actually accepts samples.
        layer3.reset()
        Log.d(LOG_TAG, "l3 gate: CLOSE (reset, sampleCount=${layer3.sampleCount})")
        // Close the Layer-3 ingest gate for the active-challenge window.
        // Deliberate head-rotation / blink / smile motion lands in the
        // POS-rPPG FFT as broadband noise in 0.7-3 Hz and pins SNR below
        // the 3 dB detection threshold — observed on-device as L3
        // abstaining even after the 20s extension window, because the
        // extension FFT still sees the motion-contaminated prefix. Gating
        // those frames OUT at ingest means compute() runs on the clean
        // post-challenge window only. Reopened the instant runner.run()
        // returns so [awaitLayer3Samples]'s polling window actually
        // receives samples.
        layer3.setGateOpen(false)
        val stream = landmarkStream
        val sequencer = ChallengeSequencer.fromWire(payload.challenge_sequence)
        val layer5 = Layer5Behavioral()
        val runner = Layer2Runner(sequencer, stream, layer5) { progress, layer ->
            sendProcessingUpdate(progress, layer)
            // Isolate integrator-supplied callback: a thrown View touch
            // or state check must not fail the session. CancellationException
            // still propagates (see invokeProgressCallbackSafely kdoc).
            val callbackError = invokeProgressCallbackSafely(onProgress, progress, layer)
            if (callbackError != null) {
                Log.w(LOG_TAG, "onProgress callback threw; continuing session", callbackError)
            }
        }
        val result = try {
            val challengeResult = runner.run()
            // Challenge is over — open the ingest gate so the extension
            // window (and any late analyzer-thread frames, if the
            // challenge failed and we skip the extension) can contribute
            // to the FFT. See the setGateOpen(false) call above.
            layer3.setGateOpen(true)
            Log.d(LOG_TAG, "l3 gate: OPEN (post-challenge, sampleCount=${layer3.sampleCount} completed=${challengeResult.completed})")
            // v0.2.1 screen-attack hardening: after the challenge
            // completes, keep the stream open (and the CameraX analyzer
            // pumping frames into [layer3] via rgbSink) until Layer-3
            // POS-rPPG has enough samples to produce a real vote. The
            // challenge can finish in under 3s — at 30fps that leaves
            // Layer 3 at ~90 samples, well below MIN_SAMPLES_NORMAL=360
            // — so compute() would return null → confidence=0 →
            // isLayer3Abstaining → L3 renormalized out of the weighted
            // sum. A screen-replay attack (attacker's phone showing a
            // live camera feed pointed at the victim's SDK) exploits
            // that silent abstention: L2/L4/L5 can pass on a display,
            // but no display has blood flow. Giving Layer 3 a real
            // chance to vote closes the gap. Only waits when the
            // challenge actually completed — a timed-out / failed
            // challenge already short-circuits the orchestrator's
            // hard-fail path, so the extra wait would be pure latency.
            if (challengeResult.completed && layer3CaptureExtensionMs > 0) {
                awaitLayer3Samples(ambient.lowLightDetected)
            }
            challengeResult
        } finally {
            // Release MediaPipe FaceLandmarker + result channel the
            // moment the sequencer finishes (or the stream errors out).
            // The default close() on LandmarkStream is a no-op so test
            // fakes aren't affected; production MediaPipeLandmarkStream
            // uses this to tear down native resources promptly rather
            // than waiting on GC.
            stream.close()
        }

        // Phase 4 Step 5 — Layer 3 compute() runs AFTER runner.run()
        // (and after the stream close in the finally above) so the
        // sample buffer is complete and no new onSample callbacks race
        // the snapshot. A null result (not enough samples / degenerate
        // signal) collapses to pulseDetected=false + confidence=0f,
        // which is the honest-failure signal the server expects.
        Log.d(LOG_TAG, "l3 compute: sampleCount=${layer3.sampleCount} lowLight=${ambient.lowLightDetected}")
        val layer3Result = layer3.compute(ambient.lowLightDetected)
        // Block briefly so Layer 4 can land at least one inference before
        // we snapshot its scores. The ~3.8s DFT runs asynchronously on
        // Layer4Texture's worker (see Layer4Texture kdoc), so a session
        // shorter than the DFT would otherwise ship the 0.85 baseline and
        // let a static photo coast through the relay's texture gate.
        // 5s covers one full DFT + a safety margin; returns immediately
        // on sessions where the worker already caught up during the
        // challenge window (the common case now that face-crop sampling
        // starts on the first landmark frame).
        val layer4Landed = layer4.awaitFirstInference(LAYER4_INFERENCE_WAIT_MS)
        if (!layer4Landed) {
            Log.w(LOG_TAG, "layer4 inference did not complete within ${LAYER4_INFERENCE_WAIT_MS}ms; shipping baseline scores")
        }
        val scores = LayerScores(
            layer2ChallengeCompleted = result.completed,
            layer2ChallengeScore = if (result.completed) result.score else 0f,
            layer3PulseDetected = layer3Result?.pulseDetected == true,
            layer3BpmInRange = layer3Result?.bpmInRange == true,
            layer3RppgConfidence = layer3Result?.confidence ?: 0f,
            layer4LbpScore = layer4.lbpScore,
            layer4FourierScore = layer4.fourierScore,
            layer5BehavioralScore = layer5.behavioralScore,
            layer5MicrosaccadeDetected = layer5.microsaccadeDetected,
        )
        // Surface meanDisp inline for post-mortem telemetry. Not part of
        // the attestation schema — behavioralScore already encodes the
        // ladder's decision.
        Log.d(
            LOG_TAG,
            "l5 meanDisp=${"%.2e".format(layer5.meanDisplacement)}"
        )
        return scores to result
    }

    /**
     * Suspend until [layer3] has at least `MIN_SAMPLES_NORMAL` (or
     * `MIN_SAMPLES_LOW_LIGHT`) samples, or [layer3CaptureExtensionMs]
     * elapses. Polls `layer3.sampleCount` at [LAYER3_POLL_INTERVAL_MS]
     * because CameraX pushes frames into Layer-3 via the analyzer
     * thread, not via `nextFrame()` — a `while (nextFrame() != null)`
     * pump would block on the result channel instead. On timeout we
     * fall through: [Layer3RPPG.compute] will return null, CDLSession
     * publishes confidence=0, and the orchestrator's screen-attack
     * hardening treats the abstention as an IAL2 blocker. So an
     * attacker who holds a screen past the extended window still can't
     * earn IAL2; the timeout just caps session latency.
     */
    private suspend fun awaitLayer3Samples(lowLight: Boolean) {
        val minSamples = if (lowLight) Layer3RPPG.MIN_SAMPLES_LOW_LIGHT
                                        else Layer3RPPG.MIN_SAMPLES_NORMAL
        withTimeoutOrNull(layer3CaptureExtensionMs) {
            while (layer3.sampleCount < minSamples) {
                delay(LAYER3_POLL_INTERVAL_MS)
            }
        }
    }

    /**
     * Encode and send a processing_update frame. Silent-fails if the WS
     * is already closed — a lost progress frame must not fail the
     * session; the server's state machine advances on /complete, not on
     * progress breadcrumbs.
     */
    private fun sendProcessingUpdate(progress: Float, currentLayer: String) {
        // M-2: capture `webSocket` into a local before anything else so a
        // concurrent `closeWebSocket()` that nulls the property can't make
        // our `ws.send(...)` NPE on a torn read. OkHttp's WebSocket.send
        // is itself thread-safe and returns false on a closing connection
        // rather than throwing, so the local-capture pattern is sufficient
        // defense here — no explicit lock needed.
        val ws = webSocket ?: return
        val payload = JSONObject().apply {
            put("type", "processing_update")
            put("progress", progress.toDouble())
            put("current_layer", currentLayer)
        }
        // OkHttp's WebSocket.send returns false when the outbound buffer is
        // full or the socket is closing. Progress frames are advisory so we
        // still proceed — but a silent drop makes "why did the browser UI
        // freeze at 1/3?" un-diagnosable. DEBUG level since this is noise on
        // a healthy session; relevant only during triage. Rate-limited to
        // at most one line per DROP_LOG_INTERVAL_MS so a sustained congestion
        // doesn't flood logcat.
        if (!ws.send(payload.toString())) {
            val now = System.currentTimeMillis()
            if (now - lastDropLogMs >= DROP_LOG_INTERVAL_MS) {
                lastDropLogMs = now
                Log.d(LOG_TAG, "processing_update dropped (ws buffer full or closing)")
            }
        }
    }

    private var lastDropLogMs: Long = 0L

    /**
     * Result of the hardware-attestation attempt. `token` is non-null only
     * when `status == OK`; the status field lets the relay distinguish
     * "device cannot attest" (unsupported) from "device could attest but
     * the call failed" (failed) — the second is a downgrade-attack signal
     * when it clusters on previously-ok devices.
     */
    data class HardwareAttestationResult(val token: String?, val status: HwStatus)

    enum class HwStatus(val wire: String) {
        OK("ok"), UNSUPPORTED("unsupported"), FAILED("failed")
    }

    /**
     * Attempts hardware attestation via Play Integrity Standard. Takes the
     * final `livenessDecision` (already produced by `LivenessOrchestrator`
     * or the stub rule) so it can bind the decision into the hardware-
     * signed verdict via Standard's `requestHash`. Any failure downgrades
     * to `software_only` so the session stays alive, but the status tag
     * tells the server which bucket the fallback came from.
     *
     * When [cloudProjectNumber] is null (and no test stub was injected)
     * the method short-circuits to UNSUPPORTED without ever touching
     * Play Services. This is how an integrator opts out of hardware
     * attestation entirely (AOSP fleet, Phase-1 e2e CI).
     *
     * CancellationException MUST re-throw: Kotlin coroutines' structured
     * concurrency relies on it to unwind nested suspends. Catching
     * `Exception` would swallow it and leave the parent scope believing
     * the child completed normally.
     */
    internal suspend fun requestDeviceAttestation(livenessDecision: String): HardwareAttestationResult {
        val client = playIntegrity ?: return HardwareAttestationResult(null, HwStatus.UNSUPPORTED)
        return try {
            val nonce = relay.requestIntegrityNonce(payload.session_id)
            // Standard API binds this hash into the hardware-signed verdict.
            // The relay recomputes it at /complete time from (stored nonce,
            // posted decision, session_id, challenge_id); a tampered
            // liveness_decision between here and the relay fails that
            // recompute → ERR_GOOGLE_INTEGRITY_NONCE.
            val requestHash = computeRequestHash(
                nonce = nonce,
                decision = livenessDecision,
                sessionId = payload.session_id,
                challengeId = payload.challenge_id,
            )
            val token = client.requestIntegrityToken(requestHash)
            HardwareAttestationResult(token, HwStatus.OK)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PlayIntegrityUnavailableException) {
            // Environmental — device cannot do hardware attestation at all
            // (missing Play Services, outdated Play Store, etc.). Not a
            // downgrade signal: tag UNSUPPORTED so the server-side clustering
            // heuristic doesn't light up for every non-Play Android device.
            // Log at INFO because this is expected on AOSP / Huawei / etc.
            Log.i(LOG_TAG, "hardware attestation unavailable; tagging UNSUPPORTED", e)
            HardwareAttestationResult(null, HwStatus.UNSUPPORTED)
        } catch (e: Exception) {
            // The server sees a bucket label (ok / unsupported / failed) but no
            // detail — without a local log the `failed` bucket is opaque in
            // triage. The exception message is a system-API string (Play Services
            // status, OkHttp network error), not user data, so logging at WARN is
            // safe. Downstream treatment is still a soft downgrade to FAILED.
            Log.w(LOG_TAG, "hardware attestation failed; downgrading to FAILED", e)
            HardwareAttestationResult(null, HwStatus.FAILED)
        }
    }

    // MARK: - WebSocket

    private val acknowledged = CompletableDeferred<Unit>()

    private suspend fun openWebSocket() = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(payload.relay_ws).build()
        webSocket = relay.http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(ws: WebSocket, text: String) {
                val type = runCatching { JSONObject(text).optString("type") }.getOrNull()
                if (type == "session_acknowledged" && !acknowledged.isCompleted) {
                    acknowledged.complete(Unit)
                }
            }

            // The onClosing/onClosed overrides are load-bearing: without them a
            // peer that closes cleanly before sending session_acknowledged
            // would leave `acknowledged` dangling forever and start() would
            // suspend indefinitely.
            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                failIfPending(CDLException("WebSocket closing before acknowledgement ($code: $reason)"))
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                failIfPending(CDLException("WebSocket closed before acknowledgement ($code: $reason)"))
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                // okhttp passes a non-null `response` when the handshake
                // got an HTTP reply that wasn't a valid 101 upgrade (404,
                // 403, 500, ...). Surface the code + reason so a payload
                // pointing at the wrong WS path doesn't produce an
                // opaque "unexpected end of stream" — the actual HTTP
                // status is what tells the integrator which end to fix.
                val detail = if (response != null) {
                    "HTTP ${response.code} ${response.message}"
                } else {
                    "${t.javaClass.simpleName}: ${t.message ?: "no message"}"
                }
                failIfPending(CDLException("WebSocket failure ($detail)"))
            }

            private fun failIfPending(e: CDLException) {
                if (!acknowledged.isCompleted) {
                    acknowledged.completeExceptionally(e)
                }
            }
        })
    }

    /// Overall deadline for session_acknowledged. Together with the
    /// onClosing/onClosed overrides above this guarantees waitForAcknowledgement
    /// terminates — the listener covers "peer closed cleanly without an ack"
    /// and the timeout covers "peer went silent".
    private suspend fun waitForAcknowledgement() {
        try {
            withTimeout(ackTimeoutMs) {
                acknowledged.await()
            }
        } catch (e: TimeoutCancellationException) {
            throw CDLException("timeout waiting for session_acknowledged")
        }
    }

    private fun closeWebSocket() {
        webSocket?.close(1000, null)
        webSocket = null
    }

    companion object {
        const val DEFAULT_ACK_TIMEOUT_MS: Long = 30_000
        private const val LOG_TAG = "OpenLiveness"

        /** Upper bound on how long [runLiveness] blocks for Layer 4's
         *  worker to land its first inference before snapshotting scores.
         *  The full DFT+LBP pass is ~3.8s on Snapdragon 8 Gen 2; 5s leaves
         *  a safety margin without stalling a session whose worker got
         *  wedged on something pathological. On timeout the attestation
         *  ships the baseline 0.85, same as a session that never produced
         *  a face — the relay's threshold then decides. */
        internal const val LAYER4_INFERENCE_WAIT_MS: Long = 5_000

        /** Default post-challenge wait so Layer-3 POS-rPPG can reach
         *  [Layer3RPPG.MIN_SAMPLES_NORMAL] (360 samples ≈ 12s at 30fps)
         *  or [Layer3RPPG.MIN_SAMPLES_LOW_LIGHT] (600 samples ≈ 20s).
         *  22s covers the low-light worst case with margin — observed
         *  on-device at ~29.95 fps the 20s cap landed us 1 frame short
         *  (599 of 600 samples) in every low-light run. 2s of headroom
         *  gives ~60 extra frames vs needing 1, so transient fps dips
         *  don't starve compute(). Normal-light sessions exit the wait
         *  much earlier when the 360-sample threshold hits. See
         *  [awaitLayer3Samples] for the full rationale. */
        const val DEFAULT_LAYER3_CAPTURE_EXTENSION_MS: Long = 22_000

        /** Poll cadence inside [awaitLayer3Samples]. 10 Hz is cheap
         *  (one AtomicInt read + a 100ms coroutine sleep) and gives
         *  the wait sub-150ms tail latency once the sample buffer
         *  tips over the threshold. */
        private const val LAYER3_POLL_INTERVAL_MS: Long = 100

        /**
         * Derives the Play Integrity Standard `requestHash` from the server-
         * issued nonce and the attestation fields the SDK is about to post.
         * The relay recomputes this exact hash at /complete time — any drift
         * between the fields hashed here and the fields in the posted
         * attestation fails the recompute and returns ERR_GOOGLE_INTEGRITY_NONCE.
         *
         * Field order and separator are part of the wire contract: both
         * sides must agree. Changes here require a matching edit in
         * `relay/src/attestation/google.ts::computeExpectedRequestHash`.
         *
         * Why `|` as a separator: all four fields are URL-safe strings (no
         * pipes) so delimiter collisions can't let an attacker construct a
         * different (nonce, decision, session, challenge) tuple that
         * produces the same concatenation.
         *
         * `@JvmStatic` + `internal` so the unit test can pin the encoding
         * without constructing a full session.
         */
        @JvmStatic
        internal fun computeRequestHash(
            nonce: String,
            decision: String,
            sessionId: String,
            challengeId: String,
        ): String {
            val material = "$nonce|$decision|$sessionId|$challengeId"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(material.toByteArray(Charsets.UTF_8))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        /** Minimum spacing between processing_update-dropped log lines. One
         *  per second is enough to see a congestion event in triage without
         *  spamming 30 lines/sec on a chronically-stuck WS. */
        private const val DROP_LOG_INTERVAL_MS: Long = 1_000

        /**
         * Pre-run wiring check for the Layer-3 injection. The pre-fix API
         * let an integrator construct Layer3RPPG twice (once for `rgbSink`
         * on the stream, once passed into CDLSession) — the stream fed
         * samples to one, CDLSession.compute() read the other, and the
         * attestation always reported confidence=0 / pulseDetected=false.
         * This check converts that footgun into a loud construction-time
         * failure.
         *
         * Reference equality (`!==`) is deliberate: two Layer3RPPG
         * instances are never semantically equal, and the one receiving
         * samples is the one whose buffer gets filled. An override of
         * [LandmarkStream.rgbSink] that returned `null` while samples
         * were actually flowing elsewhere would also trip this check,
         * which is the correct behavior.
         */
        @JvmStatic
        internal fun checkLayer3Wiring(layer3: Layer3RPPG, stream: LandmarkStream) {
            val sink = stream.rgbSink
            if (sink !== layer3) {
                throw IllegalArgumentException(
                    "layer3 must be the SAME instance as landmarkStream.rgbSink " +
                    "(got layer3=$layer3, stream.rgbSink=$sink). Pass the Layer3RPPG " +
                    "into both MediaPipeLandmarkStream.fromAsset(rgbSink = ...) and " +
                    "CDLSession(layer3 = ...) — a mismatch would silently route samples " +
                    "to one instance and read scores from the other."
                )
            }
        }

        /**
         * Pre-run wiring check for the Layer-4 injection — exact same
         * footgun story as [checkLayer3Wiring], one tier down the stack.
         * Pre-fix: an integrator could instantiate `Layer4Texture(classifier)`
         * twice (once as the stream's `faceCropSink`, once as `CDLSession
         * (layer4 = …)`); the stream would feed crops to the first and the
         * attestation would read scores off the second, which never saw a
         * frame. The reference-equality assertion converts that to a
         * construction-time error.
         */
        @JvmStatic
        internal fun checkLayer4Wiring(layer4: Layer4Texture, stream: LandmarkStream) {
            val sink = stream.faceCropSink
            if (sink !== layer4) {
                throw IllegalArgumentException(
                    "layer4 must be the SAME instance as landmarkStream.faceCropSink " +
                    "(got layer4=$layer4, stream.faceCropSink=$sink). Pass the Layer4Texture " +
                    "into both MediaPipeLandmarkStream.fromAsset(faceCropSink = ...) and " +
                    "CDLSession(layer4 = ...) — a mismatch would silently route crops " +
                    "to one instance and read scores from the other."
                )
            }
        }
    }
}
