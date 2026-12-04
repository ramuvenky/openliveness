package dev.openliveness.layers

/**
 * Build FaceLandmarks from raw (x,y,z) triples. Factored out of
 * MediaPipeLandmarkStream so a JVM unit test can drive the mirror,
 * rotation, and count-mismatch branches without touching MediaPipe
 * types — the tasks-vision AAR carries native .so files that aren't
 * on the JVM unit-test classpath, so any transitive load of a
 * MediaPipe class from a test crashes with UnsatisfiedLinkError.
 *
 * Returns null for empty input or when the count doesn't match the
 * 478-point MediaPipe Face Mesh contract.
 *
 * **Rotation**: applied *before* the mirror flip. MediaPipe's
 * `ImageProcessingOptions.setRotationDegrees(N)` makes the model
 * detect the face correctly on a sideways sensor frame, but the
 * returned normalized landmarks stay in the pre-rotation (sensor-raw)
 * coordinate space. The gesture detectors measure along x (Gaze) and
 * y (Nod), so landmarks must be in an upright frame or those two
 * silently fire on the wrong axis. We rotate each (x, y) in [0,1]²
 * around the frame center using the same CameraX `rotationDegrees`
 * that was handed to MediaPipe, so landmarks end up in the upright
 * display frame. Only 0/90/180/270 are valid CameraX outputs.
 *
 * **Mirror**: when true, x-coords are flipped to `1 - x` *after*
 * rotation — the front-camera convention the gesture detectors
 * assume (see MediaPipeLandmarkStream kdoc). Order matters: mirror-
 * then-rotate would put the horizontal flip on the wrong axis after
 * a 90° or 270° rotation.
 */
internal fun faceLandmarksFromXYZ(
    xyz: List<Triple<Float, Float, Float>>,
    mirror: Boolean,
    rotationDegrees: Int,
): FaceLandmarks? {
    if (xyz.size != FaceLandmarks.EXPECTED_COUNT) return null
    val converted = ArrayList<FaceLandmark>(xyz.size)
    for ((x, y, z) in xyz) {
        val rx: Float
        val ry: Float
        when (rotationDegrees) {
            0 -> { rx = x;       ry = y }
            90 -> { rx = 1f - y; ry = x }
            180 -> { rx = 1f - x; ry = 1f - y }
            270 -> { rx = y;     ry = 1f - x }
            else -> return null
        }
        val mx = if (mirror) 1f - rx else rx
        converted.add(FaceLandmark(mx, ry, z))
    }
    return FaceLandmarks.tryFrom(converted)
}
