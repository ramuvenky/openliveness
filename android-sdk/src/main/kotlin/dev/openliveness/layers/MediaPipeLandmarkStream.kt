package dev.openliveness.layers

import android.content.Context
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Production LandmarkStream backed by MediaPipe FaceLandmarker in
 * LIVE_STREAM mode. Also implements ImageAnalysis.Analyzer so CameraX
 * can push frames directly: `cameraCapture.bind(owner, previewView,
 * stream)` wires the whole pipeline with no intermediate buffering.
 *
 * The adapter is one-session-use: [close] releases the native
 * FaceLandmarker and shuts the result channel. A second `start()` on
 * CDLSession would need a fresh instance — closing then re-using would
 * require re-initializing the TFLite graph which is slow enough to be
 * worth doing explicitly rather than hiding behind a reuse pattern.
 *
 * Front-camera note: the detectors assume a mirrored view (user looking
 * left → nose.x < face_center → `offset < -0.15`). CameraX ImageAnalysis
 * delivers the raw un-mirrored sensor stream, so `mirrorForFrontCamera`
 * must stay true when the caller binds this to a front-camera analysis
 * use case. The flip is applied to landmark x-coords after inference
 * (`1 - x`) which is cheaper than copying the bitmap per frame and
 * mathematically identical for the ratio-based gesture detectors.
 * No default on the mirror flag: a caller silently using the back camera
 * with mirror=true would get silently-wrong detection, so we force an
 * explicit choice at the call site.
 */
class MediaPipeLandmarkStream private constructor(
    private val landmarker: FaceLandmarker,
    private val channel: Channel<LandmarkFrame>,
    /** Optional Layer-3 RGB tap. When non-null, [analyze] computes
     *  mean R/G/B across the three skin ROIs defined by
     *  [SkinRegionExtractor] and forwards an [RGBSample] per frame.
     *  Null (default) skips the extraction entirely so sessions that
     *  never consume rPPG pay no per-frame bitmap-scan cost.
     *
     *  Exposed via [LandmarkStream.rgbSink] so [CDLSession] can verify
     *  the Layer3RPPG it was handed is the SAME sink receiving frames,
     *  not a drift-silent second instance. */
    override val rgbSink: RGBSampleSink?,
    /** Shared with the result listener so [analyze] can read the most
     *  recently detected landmarks for its RGB + face-crop ROI math.
     *  One-frame lag (<33ms at 30fps) is well below the pulse band
     *  Layer 3 operates in (0.7-3 Hz → period 333-1430ms), so the lag
     *  doesn't degrade signal; it just avoids buffering bitmaps keyed
     *  by timestamp.
     *
     *  **Coordinate space**: these landmarks are in the **sensor-raw
     *  frame** — i.e., *un-rotated, un-mirrored*, matching the raw
     *  bitmap's pixel grid directly. The transformed (upright +
     *  mirrored) landmarks the gesture detectors consume are shipped
     *  separately via the result channel. Keeping the two spaces
     *  distinct lets pixel-ROI code index into the sensor-raw bitmap
     *  without carrying a rotation-aware extractor path. */
    private val latestLandmarks: AtomicReference<FaceLandmarks?>,
    /** Retained for session configuration and the public mirror flag.
     *  Previously carried into [tapRgb] as `flipX` back when
     *  [latestLandmarks] stored mirrored landmarks; the taps now use
     *  sensor-raw landmarks so no un-flipping is needed and this flag
     *  is no longer a per-frame knob. */
    private val mirrorForFrontCamera: Boolean,
    /** Optional Layer-4 face-crop tap. When non-null, [analyze] extracts
     *  an 80×80 grayscale face crop at [FACE_CROP_INTERVAL_MS] cadence
     *  and forwards it. Null (default) skips the extraction entirely
     *  so sessions that haven't adopted Layer 4 pay no per-frame cost. */
    override val faceCropSink: FaceCropSink?,
    /** Shared with the result listener for the pipeline-framerate log.
     *  See `recordAnalyzeTimings`. */
    private val faceFrames: java.util.concurrent.atomic.AtomicLong,
    /** Shared with the result listener for the pipeline-framerate log.
     *  See `recordAnalyzeTimings`. */
    private val noFaceFrames: java.util.concurrent.atomic.AtomicLong,
    /** Shared with the result listener for the landmark rotation.
     *  [analyze] writes `image.imageInfo.rotationDegrees` every frame;
     *  the listener reads it when converting MediaPipe output to our
     *  [LandmarkFrame]. MediaPipe accepts the same value via
     *  [ImageProcessingOptions.setRotationDegrees] to detect faces on a
     *  sideways sensor frame, but returns landmarks in the pre-rotation
     *  coordinate space — so Gaze (x-axis) and Nod (y-axis) silently
     *  fire on the wrong axis unless we rotate the landmarks ourselves.
     *  -1 means "no frame processed yet"; the listener treats it as 0
     *  (identity). In practice CameraX rotation is session-stable, so
     *  the AtomicInteger is written once and read many times. */
    private val cameraRotation: AtomicInteger,
) : LandmarkStream, ImageAnalysis.Analyzer {

    private val gate = ClosableGate()
    private val timestamps = TimestampMonotonizer()

    /** One-shot diagnostic: on the first analyze() entry, log the
     *  rotation metadata + bitmap dimensions CameraX hands us. If the
     *  survey log showed the face rotated 90° but this log shows
     *  rotationDegrees=0, the ImageAnalysis use case was bound without
     *  a target-rotation hint and MediaPipe is getting sensor-raw
     *  landscape frames. Fires at most once per stream lifetime. */
    private val rotationLogged = AtomicBoolean(false)

    /** One-shot latches for tapRgb short-circuit paths. Debugging on-
     *  device L3 regressions where the sample buffer stays at 0 despite
     *  the ingest gate being open: the pipeline summary's `taps=0ms`
     *  avg tells us tapRgb exits BEFORE getPixels but not WHICH guard
     *  fires. These latches log the first miss per stream so one
     *  session reveals the culprit. */
    private val tapRgbNoSinkLogged = AtomicBoolean(false)
    private val tapRgbNoLandmarksLogged = AtomicBoolean(false)
    private val tapRgbDegenerateBitmapLogged = AtomicBoolean(false)
    private val tapRgbNoRgbLogged = AtomicBoolean(false)
    private val tapRgbFirstPushLogged = AtomicBoolean(false)

    /** Reusable buffer for Bitmap.getPixels() — reallocated only if the
     *  camera stream's resolution changes. The ARGB_8888 contract packs
     *  each pixel into one int, so this is width*height ints (~1.2 MB
     *  for 640x480, the CameraX ImageAnalysis default). Allocating
     *  fresh per frame produced sustained GC pressure in the Layer2
     *  profile — amortising keeps 30fps on mid-range devices. */
    private var pixelsBuf: IntArray? = null

    /** Timestamp (ms, same clock as the one driving [analyze]) at which
     *  the last 80×80 crop was handed to [faceCropSink]. Layer 4 is a
     *  static-image classifier — feeding it at the camera's 30 fps would
     *  burn battery with no signal gain, so [tapFaceCrop] rate-limits to
     *  one call per [FACE_CROP_INTERVAL_MS]. @Volatile because the field
     *  is written on the analyzer executor and may be read by debug/
     *  observability code on another thread. */
    @Volatile
    private var lastFaceCropMs: Long = 0L

    // Framerate diagnostic counters. See `maybeLogPipelineSummary`.
    // Written on the analyzer thread only, so plain Long is fine.
    private var analyzeEntries: Long = 0
    private var analyzeMsTotal: Long = 0
    private var toBitmapMsTotal: Long = 0
    private var tapsMsTotal: Long = 0
    private var inferDispatchMsTotal: Long = 0
    private var lastPipelineLogMs: Long = 0L
    private var lastAnalyzeEntries: Long = 0
    private var lastFaceFrames: Long = 0
    private var lastNoFaceFrames: Long = 0

    override suspend fun nextFrame(): LandmarkFrame? =
        channel.receiveCatching().getOrNull()

    override fun analyze(image: ImageProxy) {
        val analyzeStartNs = System.nanoTime()
        try {
            gate.ifOpen {
                // MediaPipe LIVE_STREAM requires monotonically-increasing
                // timestamps in milliseconds. ImageProxy.timestamp is
                // SystemClock.elapsedRealtimeNanos (monotonic by contract),
                // but nanos→ms division collapses sub-millisecond gaps —
                // the monotonizer bumps duplicates by +1 ms, below the
                // detectors' temporal resolution.
                val tsMs = timestamps.advance(image.imageInfo.timestamp / 1_000_000L)
                val toBitmapStart = System.nanoTime()
                val bitmap = image.toBitmap()
                val toBitmapEnd = System.nanoTime()
                val rot = image.imageInfo.rotationDegrees
                // Published for the result listener's post-inference
                // rotation of landmarks into upright frame. MediaPipe's
                // own rotation hint (below) rotates only for inference,
                // leaving output coordinates in the pre-rotation frame.
                cameraRotation.set(rot)
                if (rotationLogged.compareAndSet(false, true)) {
                    Log.d(TAG, "rotation survey: rotationDegrees=$rot " +
                        "imageProxy=${image.width}x${image.height} bitmap=${bitmap.width}x${bitmap.height}")
                }
                tapRgb(bitmap, tsMs)
                tapFaceCrop(bitmap, tsMs)
                val tapsEnd = System.nanoTime()
                val mpImage = BitmapImageBuilder(bitmap).build()
                // Rotation is handed to MediaPipe as metadata so we avoid a
                // bitmap copy. MediaPipe uses this hint internally to detect
                // a sideways face correctly, but returns normalized landmarks
                // in the pre-rotation (sensor-raw) coordinate space — see
                // [faceLandmarksFromXYZ] for the compensating transform.
                // The horizontal mirror is applied downstream on the landmark
                // coordinates themselves inside the result listener.
                val ipo = ImageProcessingOptions.builder()
                    .setRotationDegrees(rot)
                    .build()
                landmarker.detectAsync(mpImage, ipo, tsMs)
                val inferEnd = System.nanoTime()
                recordAnalyzeTimings(
                    analyzeStartNs = analyzeStartNs,
                    toBitmapNs = toBitmapEnd - toBitmapStart,
                    tapsNs = tapsEnd - toBitmapEnd,
                    inferDispatchNs = inferEnd - tapsEnd,
                    analyzeEndNs = inferEnd,
                    bitmapW = bitmap.width,
                    bitmapH = bitmap.height,
                )
            }
        } catch (e: Throwable) {
            // Fail the stream cleanly rather than rethrowing — a thrown
            // analyzer propagates through CameraX's analysis executor
            // with implementation-defined behaviour (previous versions
            // tore down the preview). The runner sees a closed channel
            // and surfaces a terminal result to the orchestrator.
            Log.w(TAG, "analyze failed; closing stream", e)
            closeInternal()
        } finally {
            image.close()
        }
    }

    /**
     * Pull the current frame's pixels into [pixelsBuf], run the skin-
     * region extractor against the most-recently-detected landmarks,
     * and forward an [RGBSample] to [rgbSink]. No-ops when the sink is
     * null, no face has been detected yet, or the extractor returns
     * null (face off-frame, zero face width, etc.). Short-circuits
     * before `getPixels` to avoid the bitmap copy when there's no sink.
     *
     * **Coordinate space**: [latestLandmarks] holds **sensor-raw**
     * (un-rotated, un-mirrored) landmarks — matching the bitmap's pixel
     * grid directly. This keeps the extractor orientation-blind: it
     * doesn't need to know what rotation/mirror is downstream in detector
     * space, it just maps normalized coords to pixel indices 1:1. The
     * transformed (upright + mirrored) landmarks the detectors consume
     * ship separately via the result channel.
     */
    private fun tapRgb(bitmap: android.graphics.Bitmap, tsMs: Long) {
        val sink = rgbSink
        if (sink == null) {
            if (tapRgbNoSinkLogged.compareAndSet(false, true)) {
                Log.d(TAG, "tapRgb short-circuit: rgbSink is null (first miss)")
            }
            return
        }
        val landmarks = latestLandmarks.get()
        if (landmarks == null) {
            if (tapRgbNoLandmarksLogged.compareAndSet(false, true)) {
                Log.d(TAG, "tapRgb short-circuit: latestLandmarks null — MediaPipe hasn't published a face yet (first miss)")
            }
            return
        }
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) {
            if (tapRgbDegenerateBitmapLogged.compareAndSet(false, true)) {
                Log.d(TAG, "tapRgb short-circuit: degenerate bitmap ${w}x${h} (first miss)")
            }
            return
        }
        val need = w * h
        // Reallocate when (a) no buffer yet, (b) too small for the
        // current frame, OR (c) the current buffer is more than 2× the
        // frame area — a camera that briefly bumped to 4K preview and
        // then dropped back to 480p would otherwise retain a ~8 MB
        // IntArray indefinitely. 2× hysteresis keeps us from thrashing
        // on normal small variations.
        val existing = pixelsBuf
        val buf = if (existing == null || existing.size < need || existing.size > need * 2) {
            IntArray(need).also { pixelsBuf = it }
        } else {
            existing
        }
        bitmap.getPixels(buf, 0, w, 0, 0, w, h)
        val rgb = SkinRegionExtractor.meanSkinRgb(
            pixels = buf,
            width = w,
            height = h,
            landmarks = landmarks,
            flipX = false,
        )
        if (rgb == null) {
            if (tapRgbNoRgbLogged.compareAndSet(false, true)) {
                Log.d(TAG, "tapRgb short-circuit: SkinRegionExtractor.meanSkinRgb returned null — face_width ≤ 0 or all ROIs clipped out (first miss)")
            }
            return
        }
        if (tapRgbFirstPushLogged.compareAndSet(false, true)) {
            Log.d(TAG, "tapRgb first push: R=%.1f G=%.1f B=%.1f tsMs=%d".format(rgb[0], rgb[1], rgb[2], tsMs))
        }
        sink.onSample(RGBSample(
            red = rgb[0],
            green = rgb[1],
            blue = rgb[2],
            timestampSeconds = tsMs / 1000.0,
        ))
    }

    /**
     * Rate-limited counterpart to [tapRgb]: extracts an 80×80 grayscale
     * face crop and forwards it to [faceCropSink]. No-ops when the sink
     * is null, no face has been detected yet, we're inside the
     * [FACE_CROP_INTERVAL_MS] cooldown, or the extractor returns null
     * (face off-frame). Short-circuits before `getPixels` on all three
     * paths so a session without a Layer-4 wire-up pays nothing per
     * frame beyond one field read + one subtract.
     *
     * **Why re-read pixels when [tapRgb] already did**: writing a
     * second `getPixels(buf, …)` call here keeps the two taps
     * independent — a session that opts into Layer 4 but not Layer 3,
     * or vice versa, still works unchanged. The 1 Hz cadence means the
     * extra copy fires ~once per 30 analyzed frames; the fused cost is
     * dwarfed by MediaPipe's own per-frame mesh inference.
     *
     * **Coordinate space**: same convention as [tapRgb] — landmarks are
     * sensor-raw (un-rotated, un-mirrored) and the bitmap is sensor-raw,
     * so [FaceCropExtractor] maps normalized coords to pixel indices
     * without any un-rotation / un-mirror pass.
     */
    private fun tapFaceCrop(bitmap: android.graphics.Bitmap, tsMs: Long) {
        val sink = faceCropSink ?: return
        if (tsMs - lastFaceCropMs < FACE_CROP_INTERVAL_MS) return
        val landmarks = latestLandmarks.get() ?: return
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return
        val need = w * h
        val existing = pixelsBuf
        val buf = if (existing == null || existing.size < need || existing.size > need * 2) {
            IntArray(need).also { pixelsBuf = it }
        } else {
            existing
        }
        bitmap.getPixels(buf, 0, w, 0, 0, w, h)
        val gray = FaceCropExtractor.extractGrayFaceCrop(
            pixels = buf,
            width = w,
            height = h,
            landmarks = landmarks,
            flipX = false,
        ) ?: return
        // Rotate the 80×80 crop into upright orientation. The crop came
        // from the sensor-raw bitmap, so on a portrait phone (sensor
        // rotation 270°) the face lies on its side inside the buffer —
        // LBP was trained on upright MSU-MFSD faces and a sideways crop
        // collapses the Dense score. Cheaper to rotate 6400 floats here
        // than to rotate the whole source bitmap.
        val rot = cameraRotation.get().let { if (it < 0) 0 else it }
        val upright = FaceCropExtractor.rotateGrayCrop(gray, FaceCropExtractor.OUT_SIZE, rot)
            ?: return
        // Set *after* a successful extraction so a transient face-lost
        // frame doesn't reset the clock and skip the next good frame.
        lastFaceCropMs = tsMs
        sink.onFrame(upright, FaceCropExtractor.OUT_SIZE)
    }

    // Framerate triage: emit a one-liner every ~2s with (a) analyze() entry
    // count since last emit, (b) MediaPipe result callback counts (face +
    // no-face), and (c) average time breakdown inside analyze(). This lets
    // a developer tell apart: CameraX under-delivering frames to analyze()
    // (low analyze count), analyze() itself blocking (high avgAnalyzeMs),
    // and MediaPipe inference stalling (analyze count >> result count).
    // Runs on the analyzer thread; `faceFrames`/`noFaceFrames` are atomic
    // because they're written on MediaPipe's callback thread.
    private fun recordAnalyzeTimings(
        analyzeStartNs: Long,
        toBitmapNs: Long,
        tapsNs: Long,
        inferDispatchNs: Long,
        analyzeEndNs: Long,
        bitmapW: Int,
        bitmapH: Int,
    ) {
        analyzeEntries++
        analyzeMsTotal += (analyzeEndNs - analyzeStartNs) / 1_000_000L
        toBitmapMsTotal += toBitmapNs / 1_000_000L
        tapsMsTotal += tapsNs / 1_000_000L
        inferDispatchMsTotal += inferDispatchNs / 1_000_000L
        val nowMs = System.currentTimeMillis()
        if (lastPipelineLogMs == 0L) lastPipelineLogMs = nowMs
        if (nowMs - lastPipelineLogMs < 2000L) return
        val windowMs = nowMs - lastPipelineLogMs
        val entriesInWindow = analyzeEntries - lastAnalyzeEntries
        val faceNow = faceFrames.get()
        val noFaceNow = noFaceFrames.get()
        val faceInWindow = faceNow - lastFaceFrames
        val noFaceInWindow = noFaceNow - lastNoFaceFrames
        val resultsInWindow = faceInWindow + noFaceInWindow
        val safeEntries = if (entriesInWindow == 0L) 1L else entriesInWindow
        val avgAnalyzeMs = analyzeMsTotal / safeEntries
        val avgBitmapMs = toBitmapMsTotal / safeEntries
        val avgTapsMs = tapsMsTotal / safeEntries
        val avgDispatchMs = inferDispatchMsTotal / safeEntries
        Log.d(
            TAG,
            "pipeline ${windowMs}ms: analyze=$entriesInWindow results=$resultsInWindow " +
                "(face=$faceInWindow noFace=$noFaceInWindow) size=${bitmapW}x${bitmapH} " +
                "avgMs analyze=$avgAnalyzeMs bitmap=$avgBitmapMs taps=$avgTapsMs dispatch=$avgDispatchMs"
        )
        lastPipelineLogMs = nowMs
        lastAnalyzeEntries = analyzeEntries
        lastFaceFrames = faceNow
        lastNoFaceFrames = noFaceNow
        analyzeMsTotal = 0
        toBitmapMsTotal = 0
        tapsMsTotal = 0
        inferDispatchMsTotal = 0
    }

    override fun close() = closeInternal()

    private fun closeInternal() {
        gate.close {
            try { landmarker.close() } catch (_: Throwable) {}
            channel.close()
        }
    }

    companion object {
        private const val TAG = "OpenLivenessMP"

        /**
         * Default channel capacity. Small on purpose: at 30fps the
         * sequencer consumes well faster than frames arrive, so the
         * channel is almost always empty. 16 gives a cushion for
         * transient scheduler stalls; DROP_OLDEST prevents a backlog
         * growing if the sequencer stalls while MediaPipe keeps producing.
         */
        private const val CHANNEL_CAPACITY = 16

        /**
         * Minimum interval between face-crop sink calls, in milliseconds.
         * Layer 4 is a static-image classifier evaluated once per frame
         * handed in — pushing it at the full camera rate (~30 fps) would
         * waste cycles since the LBP + Dense output is dominated by
         * texture statistics that change far slower than that.
         *
         * 1000 ms matches the "~1 Hz in production" note in
         * [FaceCropSink]'s threading docs and roughly tracks the
         * CDL challenge beat (each turn/blink step averages ~2 s), so
         * every challenge window produces 1-2 fresh scores to feed into
         * the final attestation.
         */
        const val FACE_CROP_INTERVAL_MS: Long = 1000L

        /**
         * Build a stream from a model file bundled in the app's assets.
         * The caller is responsible for shipping `face_landmarker.task`
         * (the float16 variant, ~3.8 MB) at the given asset path.
         *
         * **Blocking:** reads the asset bytes synchronously when
         * [expectedSha256] is supplied, and MediaPipe's native loader
         * mmaps + parses the ~3.8 MB TFLite graph before this returns.
         * Call off the main thread (e.g. inside `withContext(Dispatchers.IO)`).
         *
         * @param mirrorForFrontCamera `true` when the caller binds this
         *   to a `DEFAULT_FRONT_CAMERA` analysis use case. No default:
         *   silent wrongness on a back-camera binding is nastier than
         *   the one extra arg at the call site.
         * @param expectedSha256 optional lowercase hex SHA-256 (64 chars).
         *   When supplied, the asset bytes are verified before the native
         *   loader runs; a mismatch throws `IllegalArgumentException` so
         *   a swapped-model supply-chain attack fails fast.
         */
        fun fromAsset(
            context: Context,
            modelAssetPath: String,
            mirrorForFrontCamera: Boolean,
            expectedSha256: String? = null,
            numFaces: Int = 1,
            rgbSink: RGBSampleSink? = null,
            faceCropSink: FaceCropSink? = null,
        ): MediaPipeLandmarkStream {
            if (expectedSha256 != null) {
                val bytes = context.assets.open(modelAssetPath).use { it.readBytes() }
                require(verifyModelSha256(bytes, expectedSha256)) {
                    "model sha256 mismatch at asset path: $modelAssetPath"
                }
            }
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(modelAssetPath)
                .build()
            return fromBaseOptions(
                context = context,
                baseOptions = baseOptions,
                mirrorForFrontCamera = mirrorForFrontCamera,
                numFaces = numFaces,
                rgbSink = rgbSink,
                faceCropSink = faceCropSink,
            )
        }

        /**
         * Advanced factory. Use this when the model lives on disk (e.g.
         * downloaded on first run) and you want to pass a direct
         * ByteBuffer or FileDescriptor via BaseOptions yourself.
         */
        fun fromBaseOptions(
            context: Context,
            baseOptions: BaseOptions,
            mirrorForFrontCamera: Boolean,
            numFaces: Int = 1,
            rgbSink: RGBSampleSink? = null,
            faceCropSink: FaceCropSink? = null,
        ): MediaPipeLandmarkStream {
            val channel = Channel<LandmarkFrame>(
                capacity = CHANNEL_CAPACITY,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
            val dropLogged = AtomicBoolean(false)
            // One-shot diagnostic: dump a dozen named landmark indices
            // (raw + mirrored) on the first successful face detection.
            // Added after a production session showed landmarks 234/454
            // clustering within 0.006 of each other, collapsing Gaze's
            // face_width normalizer and false-firing LOOK_LEFT with no
            // user motion. The survey tells us which indices correspond
            // to which physical face features in the specific 478-point
            // model we ship — if 234/454 are not actually at the face
            // widest points, Gaze needs to switch to a different pair.
            val surveyLogged = AtomicBoolean(false)
            val latestLandmarks = AtomicReference<FaceLandmarks?>(null)
            // Diagnostic counters — every face transition and a periodic
            // summary are logged at Log.d(TAG) so a developer running
            // `adb logcat -s $TAG:D` can tell "MediaPipe sees my face" vs
            // "MediaPipe gets zero landmarks" apart. When Layer-2 detectors
            // don't fire, this is the first fork in the triage tree: if
            // face-detected logs stream, the detectors are at fault; if
            // they don't, the camera / model path is. Permanent not debug-
            // only — the cost is a few ints per frame plus a line of log
            // on transition, which is tiny next to MediaPipe inference.
            val faceFrames = java.util.concurrent.atomic.AtomicLong(0)
            val noFaceFrames = java.util.concurrent.atomic.AtomicLong(0)
            val hadFaceLast = AtomicBoolean(false)
            // Written by analyze() each frame, read by the result listener
            // when converting the current result's landmarks into upright
            // frame. -1 sentinel = "no frame yet"; listener treats as 0
            // (identity) so an early callback before any analyze() can't
            // null-pointer or mis-rotate.
            val cameraRotation = AtomicInteger(-1)
            // Capture-before-use: setResultListener fires on MediaPipe's
            // own thread, so we can't close over `this` from the Builder
            // chain — we route the result through the channel instead,
            // which is thread-safe by Channel's own contract.
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumFaces(numFaces)
                .setResultListener { result, _ ->
                    val rawFaces = result.faceLandmarks()
                    val firstSize = rawFaces.firstOrNull()?.size ?: 0
                    val gotFace = firstSize == FaceLandmarks.EXPECTED_COUNT
                    if (gotFace) faceFrames.incrementAndGet() else noFaceFrames.incrementAndGet()
                    // Transition-only logs so a user with a stable face
                    // doesn't see 30 lines/sec; same when the face is
                    // consistently absent. Regression bait if someone ever
                    // changes EXPECTED_COUNT — they'll see "wrong point
                    // count: got X" in logs the next time they run.
                    if (gotFace != hadFaceLast.getAndSet(gotFace)) {
                        if (gotFace) {
                            Log.d(TAG, "face DETECTED (frames with face=${faceFrames.get()}, without=${noFaceFrames.get()})")
                        } else {
                            val detail = if (rawFaces.isEmpty()) "no faces" else "wrong point count: got $firstSize, expected ${FaceLandmarks.EXPECTED_COUNT}"
                            Log.d(TAG, "face LOST ($detail; frames with face=${faceFrames.get()}, without=${noFaceFrames.get()})")
                        }
                    }
                    val rot = cameraRotation.get().let { if (it < 0) 0 else it }
                    // Extract raw (x, y, z) once; use it to build both the
                    // sensor-raw landmarks for pixel taps (L3 skin ROIs,
                    // L4 face crop) and the upright + mirrored landmarks
                    // for the detectors. Landmarks that go to the pixel
                    // taps MUST stay in the bitmap's coordinate frame —
                    // the extractors do a 1:1 normalized-to-pixel map and
                    // can't un-rotate. The detectors want display-space
                    // (upright, mirrored) coords so Gaze's x-axis and
                    // Nod's y-axis match the user's actual motion.
                    if (!gotFace) return@setResultListener
                    val first = rawFaces.first()
                    val xyz = ArrayList<Triple<Float, Float, Float>>(first.size)
                    for (p in first) xyz.add(Triple(p.x(), p.y(), p.z()))
                    val rawLandmarks = faceLandmarksFromXYZ(xyz, mirror = false, rotationDegrees = 0)
                        ?: return@setResultListener
                    val transformed = faceLandmarksFromXYZ(xyz, mirrorForFrontCamera, rot)
                        ?: return@setResultListener
                    val frame = LandmarkFrame(transformed, result.timestampMs() / 1000.0)
                    // Publish sensor-raw landmarks BEFORE channel send so
                    // an analyze() racing on another thread sees landmarks
                    // no older than this frame — the staleness bound stays
                    // at 1 frame.
                    latestLandmarks.set(rawLandmarks)
                    // See `surveyLogged` kdoc. Fires at most once per
                    // stream lifetime; two D-lines (raw + mirrored) so
                    // we can distinguish "the model places the index
                    // where we didn't expect" from "our mirror pass
                    // flipped the wrong axis".
                    if (surveyLogged.compareAndSet(false, true)) {
                        val raw = rawFaces.firstOrNull()
                        val lm = frame.landmarks
                        val indices = intArrayOf(1, 10, 33, 61, 127, 133, 152, 234, 263, 291, 356, 454, 468, 473)
                        if (raw != null) {
                            val rawStr = indices.joinToString(" ") { i ->
                                "$i=(%.3f,%.3f)".format(raw[i].x(), raw[i].y())
                            }
                            Log.d(TAG, "landmark survey raw: $rawStr")
                        }
                        val mirStr = indices.joinToString(" ") { i ->
                            "$i=(%.3f,%.3f)".format(lm[i].x, lm[i].y)
                        }
                        Log.d(TAG, "landmark survey mirror=$mirrorForFrontCamera: $mirStr")
                    }
                    val sendResult = channel.trySend(frame)
                    // trySend can fail if the channel is closed (shutting
                    // down) or — with DROP_OLDEST — never for buffer-full,
                    // but we log the first failure anyway so a mis-wired
                    // listener doesn't silently drop every frame. Logged
                    // once per stream; subsequent drops are suppressed to
                    // avoid flooding logcat.
                    if (sendResult.isFailure && dropLogged.compareAndSet(false, true)) {
                        Log.d(TAG, "landmark channel send failed; further drops suppressed")
                    }
                }
                .setErrorListener { _ ->
                    // MediaPipe inference errors are terminal per-frame
                    // on live stream mode. Close the channel so the
                    // runner sees end-of-stream and finalises with a
                    // not-completed ChallengeResult rather than hanging.
                    channel.close()
                }
                .build()
            val landmarker = try {
                FaceLandmarker.createFromOptions(context, options)
            } catch (t: Throwable) {
                // Native init failed (corrupt model, wrong task file,
                // out-of-memory on an underpowered device). The channel
                // was already open by the time we got here, so close it
                // explicitly to avoid leaking a Kotlin coroutine resource
                // on the way out.
                channel.close()
                throw t
            }
            return MediaPipeLandmarkStream(
                landmarker = landmarker,
                channel = channel,
                rgbSink = rgbSink,
                latestLandmarks = latestLandmarks,
                mirrorForFrontCamera = mirrorForFrontCamera,
                faceCropSink = faceCropSink,
                faceFrames = faceFrames,
                noFaceFrames = noFaceFrames,
                cameraRotation = cameraRotation,
            )
        }

    }
}
