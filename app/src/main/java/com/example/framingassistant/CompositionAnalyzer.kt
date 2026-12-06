package com.example.framingassistant

import android.graphics.PointF
import android.graphics.RectF
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

enum class Phase { SEARCHING, LOCKED }

/** Immutable snapshot handed to the overlay. ALL coordinates are in VIEW (screen) pixels. */
data class GuidanceState(
    val phase: Phase = Phase.SEARCHING,
    val candidates: List<RectF> = emptyList(),   // every detected object (tap targets)
    val subjectBox: RectF? = null,
    val subjectCenter: PointF? = null,
    val targetPoint: PointF? = null,             // nearest rule-of-thirds intersection
    val primaryMessage: String = "Point camera at a subject",
    val secondaryMessage: String? = null,        // lighting warning shown under the main message
    val isOptimal: Boolean = false,
    val holdProgress: Float = 0f,                // 0..1 towards auto-capture
    val debug: String = ""
)

/**
 * Vision + composition engine. Runs on the single analysis thread.
 *
 *  1. Throttle: max ~4 analysed frames/s (MIN_INTERVAL_MS) + AtomicBoolean "busy" guard.
 *  2. ML Kit object detection (STREAM_MODE -> trackingIds).
 *  3. Map upright frame coords -> view coords (PreviewView FILL_CENTER = scale-to-cover + centre-crop).
 *  4. Rule-of-thirds delta, bbox fill ratio (distance proxy), Y-plane luma (subject vs background).
 *  5. Emits a GuidanceState; fires auto-capture after HOLD_MS of continuous optimal framing.
 */
class CompositionAnalyzer(
    private val analysisExecutor: Executor,   // MUST be the same single-thread executor used by ImageAnalysis
    private val listener: Listener
) : ImageAnalysis.Analyzer {

    interface Listener {
        fun onGuidance(state: GuidanceState)
        fun onAutoCaptureTriggered()
    }

    companion object {
        // ---- performance ----
        const val MIN_INTERVAL_MS = 250L          // 4 fps (allowed range 3-5 fps => 333..200 ms)
        // ---- composition ----
        const val ALIGN_TOLERANCE = 0.05f         // |error| < 5% of screen size
        const val FILL_MIN = 0.15f                // subject should cover 15%..40% of the visible frame
        const val FILL_MAX = 0.40f
        const val FILL_REF = 0.25f                // fill ratio assumed to correspond to REF_DISTANCE_M
        const val REF_DISTANCE_M = 1.5f           // calibrate per use-case (portrait ~1.5 m, object ~0.5 m)
        // ---- lighting (0..255 luma) ----
        const val BACKLIGHT_RATIO = 1.5f
        const val BACKLIGHT_DELTA = 50f
        const val OVEREXPOSED = 215f
        const val UNDEREXPOSED = 45f
        // ---- auto capture ----
        const val HOLD_MS = 1500L
        const val COOLDOWN_MS = 4000L
        // ---- tracking ----
        const val MAX_MISSED_FRAMES = 6
        const val REACQUIRE_FRACTION = 0.15f      // of screen diagonal
        const val TAP_TTL_MS = 1500L
        const val SMOOTHING = 0.6f                // box EMA factor (higher = more responsive)
        const val BG_GRID_COLS = 20
        const val BG_GRID_ROWS = 28
        const val SUBJECT_GRID = 10
    }

    private data class Candidate(val id: Int?, val rect: RectF)

    // Low-latency tracking mode; multiple objects so the user can pick one by tapping.
    private val detector = ObjectDetection.getClient(
        ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableMultipleObjects()
            .build()
    )

    private val busy = AtomicBoolean(false)
    private var lastAnalyzedMs = 0L

    // Written from UI thread
    @Volatile private var viewW = 0f
    @Volatile private var viewH = 0f
    @Volatile private var pendingTap: PointF? = null
    @Volatile private var pendingTapAt = 0L
    @Volatile private var clearRequested = false

    // Analysis-thread-only state
    private var isLocked = false
    private var lockedId: Int? = null
    private var lastCenter: PointF? = null
    private var smoothed: RectF? = null
    private var missed = 0
    private var lostNotice = false
    private var holdStart = 0L
    private var captureArmed = true
    private var lastCaptureMs = 0L

    // ---------------------------------------------------------------- public API (UI thread)
    fun setViewSize(w: Float, h: Float) { viewW = w; viewH = h }
    fun requestLock(x: Float, y: Float) { pendingTap = PointF(x, y); pendingTapAt = SystemClock.elapsedRealtime() }
    fun clearLock() { clearRequested = true }
    fun release() { detector.close() }

    // ---------------------------------------------------------------- frame entry point
    @OptIn(androidx.camera.core.ExperimentalGetImage::class)   // ImageProxy.image is flagged experimental
    override fun analyze(image: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        // Throttle FIRST (cheap), then take the busy flag. Skipped frames are closed immediately.
        if (viewW <= 0f || now - lastAnalyzedMs < MIN_INTERVAL_MS || !busy.compareAndSet(false, true)) {
            image.close(); return
        }
        lastAnalyzedMs = now
        val media = image.image
        if (media == null) { busy.set(false); image.close(); return }

        val rotation = image.imageInfo.rotationDegrees
        val input = InputImage.fromMediaImage(media, rotation)   // ML Kit boxes come back UPRIGHT
        detector.process(input)
            .addOnSuccessListener(analysisExecutor) { objects ->
                try { handleResult(image, objects, rotation) }
                catch (t: Throwable) { android.util.Log.e("Analyzer", "handleResult failed", t) }
                finally { image.close(); busy.set(false) }       // image must stay open until luma is read
            }
            .addOnFailureListener(analysisExecutor) { image.close(); busy.set(false) }
    }

    // ---------------------------------------------------------------- core logic
    private fun handleResult(image: ImageProxy, objects: List<DetectedObject>, rotation: Int) {
        val vw = viewW; val vh = viewH
        if (vw <= 0f || vh <= 0f) return
        val now = SystemClock.elapsedRealtime()

        // --- frame -> view transform (PreviewView FILL_CENTER) ---
        val rawW = image.width; val rawH = image.height
        val upW = if (rotation % 180 == 0) rawW else rawH
        val upH = if (rotation % 180 == 0) rawH else rawW
        val scale = max(vw / upW, vh / upH)
        val offX = (vw - upW * scale) / 2f
        val offY = (vh - upH * scale) / 2f

        val candidates = objects.map {
            val b = it.boundingBox
            Candidate(it.trackingId, RectF(b.left * scale + offX, b.top * scale + offY,
                                           b.right * scale + offX, b.bottom * scale + offY))
        }

        if (clearRequested) { clearRequested = false; unlock(lost = false) }

        // --- tap-to-lock: smallest detected box containing the tap point ---
        val tap = pendingTap
        if (tap != null) {
            if (now - pendingTapAt > TAP_TTL_MS) pendingTap = null
            else {
                val hit = candidates.filter { it.rect.contains(tap.x, tap.y) }
                    .minByOrNull { it.rect.width() * it.rect.height() }
                if (hit != null) { lockOn(hit); pendingTap = null }
            }
        }

        // --- find the locked subject in this frame ---
        var current: Candidate? = null
        if (isLocked) {
            current = candidates.firstOrNull { lockedId != null && it.id == lockedId }
            if (current == null) {   // trackingId changed/occluded: reacquire the nearest box to the last position
                val lc = lastCenter
                if (lc != null) {
                    val near = candidates.minByOrNull { hypot(it.rect.centerX() - lc.x, it.rect.centerY() - lc.y) }
                    if (near != null && hypot(near.rect.centerX() - lc.x, near.rect.centerY() - lc.y) <=
                        REACQUIRE_FRACTION * hypot(vw, vh)) { current = near; lockedId = near.id }
                }
            }
            if (current == null) { missed++; if (missed > MAX_MISSED_FRAMES) unlock(lost = true) } else missed = 0
        }

        val allRects = candidates.map { it.rect }
        if (!isLocked) {
            resetHold()
            val msg = when {
                lostNotice -> "Subject lost - tap to re-lock"
                candidates.isEmpty() -> "Point camera at a subject"
                else -> "Tap a subject to lock"
            }
            listener.onGuidance(GuidanceState(Phase.SEARCHING, allRects, primaryMessage = msg))
            return
        }
        if (current == null) {   // brief dropout while locked
            resetHold()
            listener.onGuidance(GuidanceState(Phase.LOCKED, allRects, subjectBox = smoothed?.let { RectF(it) },
                primaryMessage = "Reacquiring subject..."))
            return
        }

        // --- smoothed subject box + centre ---
        val box = smooth(current.rect)
        val cx = box.centerX(); val cy = box.centerY()
        lastCenter = PointF(cx, cy)

        // --- rule of thirds: nearest intersection (grid is separable, so pick each axis independently) ---
        val tx = if (cx < vw / 2f) vw / 3f else 2f * vw / 3f
        val ty = if (cy < vh / 2f) vh / 3f else 2f * vh / 3f
        val ndx = (tx - cx) / vw          // +ve: subject must move RIGHT in frame
        val ndy = (ty - cy) / vh          // +ve: subject must move DOWN in frame
        val err = hypot(ndx, ndy)

        // --- distance proxy: bbox area / visible frame area ---
        val clipped = RectF(box)
        val fill = if (clipped.intersect(0f, 0f, vw, vh)) (clipped.width() * clipped.height()) / (vw * vh) else 0f
        val distMsg = distanceMessage(fill)

        // --- luma ---
        val luma = measureLuma(image, rotation, rawW, rawH, upW, upH, scale, offX, offY, clipped, vw, vh)
        val s = luma[0]; val b = luma[1]
        val lightMsg = when {
            b > s * BACKLIGHT_RATIO && b - s > BACKLIGHT_DELTA -> "Backlit: turn so light hits the subject"
            s > OVEREXPOSED -> "Overexposed: reduce light or shade subject"
            s < UNDEREXPOSED -> "Too dark: move to more light"
            else -> null
        }

        val posMsg = if (err < ALIGN_TOLERANCE) null else positionMessage(ndx, ndy)
        val optimal = distMsg == null && posMsg == null && lightMsg == null

        // --- auto-capture hold timer ---
        var progress = 0f
        if (optimal) {
            if (holdStart == 0L) holdStart = now
            progress = ((now - holdStart).toFloat() / HOLD_MS).coerceAtMost(1f)
            if (progress >= 1f && captureArmed) {
                captureArmed = false; lastCaptureMs = now
                listener.onAutoCaptureTriggered()
            }
        } else {
            resetHold()
            if (!captureArmed && now - lastCaptureMs > COOLDOWN_MS) captureArmed = true   // re-arm only after leaving "optimal"
        }

        val primary = when {
            now - lastCaptureMs < 1200L && lastCaptureMs != 0L -> "Captured!"
            distMsg != null -> distMsg
            posMsg != null -> posMsg
            lightMsg != null -> lightMsg
            progress < 1f -> "Perfect Composition! Hold still..."
            else -> "Perfect Composition!"
        }
        val secondary = if (distMsg != null || posMsg != null) lightMsg else null

        listener.onGuidance(GuidanceState(
            phase = Phase.LOCKED, candidates = allRects, subjectBox = RectF(box),
            subjectCenter = PointF(cx, cy), targetPoint = PointF(tx, ty),
            primaryMessage = primary, secondaryMessage = secondary,
            isOptimal = optimal, holdProgress = progress,
            debug = String.format(Locale.US, "fill %.0f%%  err %.1f%%  luma S%.0f/B%.0f",
                fill * 100f, err * 100f, s, b)
        ))
    }

    // ---------------------------------------------------------------- helpers
    private fun lockOn(c: Candidate) {
        isLocked = true; lockedId = c.id; smoothed = null; lastCenter = null
        missed = 0; lostNotice = false; resetHold(); captureArmed = true
    }

    private fun unlock(lost: Boolean) {
        isLocked = false; lockedId = null; smoothed = null; lastCenter = null
        missed = 0; lostNotice = lost; resetHold()
    }

    private fun resetHold() { holdStart = 0L }

    /** Exponential moving average to calm ML Kit box jitter. */
    private fun smooth(r: RectF): RectF {
        val s = smoothed
        if (s == null) {
            val fresh = RectF(r); smoothed = fresh; return RectF(fresh)
        }
        s.left += (r.left - s.left) * SMOOTHING; s.top += (r.top - s.top) * SMOOTHING
        s.right += (r.right - s.right) * SMOOTHING; s.bottom += (r.bottom - s.bottom) * SMOOTHING
        return RectF(s)
    }

    /**
     * Heuristic: linear size ~ 1/distance  =>  area ~ 1/distance^2  =>  distance ~ REF * sqrt(FILL_REF / fill).
     * Absolute metres depend on real subject size, so treat the number as a coaching hint, not a measurement.
     */
    private fun distanceMessage(fill: Float): String? {
        val ratio = sqrt(FILL_REF / fill.coerceAtLeast(0.001f))
        return when {
            fill > FILL_MAX -> "Step Back ${meters(REF_DISTANCE_M * (1f - ratio))}m"
            fill < FILL_MIN -> "Step Closer ${meters(REF_DISTANCE_M * (ratio - 1f))}m"
            else -> null
        }
    }

    private fun meters(m: Float): String =
        String.format(Locale.US, "%.1f", (round(m * 2f) / 2f).coerceIn(0.5f, 3f))

    /** Messages describe the CAMERA motion (subject must move right in frame => move camera left). */
    private fun positionMessage(ndx: Float, ndy: Float): String =
        if (abs(ndx) >= abs(ndy)) { if (ndx > 0f) "Move Left" else "Move Right" }
        else { if (ndy > 0f) "Tilt Up" else "Tilt Down" }

    /**
     * Mean luma of subject box vs. everything else, sampled on a sparse grid of the Y plane
     * (~800 reads per analysed frame: negligible CPU). Sampling happens in VIEW space and each
     * sample is mapped view -> upright frame -> raw sensor buffer, so only the VISIBLE area counts.
     * Returns [subjectLuma, backgroundLuma].
     */
    private fun measureLuma(
        image: ImageProxy, rotation: Int, rawW: Int, rawH: Int, upW: Int, upH: Int,
        scale: Float, offX: Float, offY: Float, box: RectF, vw: Float, vh: Float
    ): FloatArray {
        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixStride = plane.pixelStride

        fun sample(vx: Float, vy: Float): Int {
            val ux = ((vx - offX) / scale).toInt().coerceIn(0, upW - 1)
            val uy = ((vy - offY) / scale).toInt().coerceIn(0, upH - 1)
            // upright -> raw (inverse of the clockwise rotation CameraX reports)
            val idx = when (rotation) {
                0 -> uy * rowStride + ux * pixStride
                90 -> (rawH - 1 - ux) * rowStride + uy * pixStride
                180 -> (rawH - 1 - uy) * rowStride + (rawW - 1 - ux) * pixStride
                else -> ux * rowStride + (rawW - 1 - uy) * pixStride   // 270
            }
            return buf.get(idx).toInt() and 0xFF
        }

        var bSum = 0L; var bN = 0
        for (r in 0 until BG_GRID_ROWS) {
            val y = (r + 0.5f) * vh / BG_GRID_ROWS
            for (c in 0 until BG_GRID_COLS) {
                val x = (c + 0.5f) * vw / BG_GRID_COLS
                if (box.contains(x, y)) continue
                bSum += sample(x, y); bN++
            }
        }
        var sSum = 0L; var sN = 0
        if (box.width() > 1f && box.height() > 1f) {
            for (r in 0 until SUBJECT_GRID) {
                val y = box.top + (r + 0.5f) * box.height() / SUBJECT_GRID
                for (c in 0 until SUBJECT_GRID) {
                    val x = box.left + (c + 0.5f) * box.width() / SUBJECT_GRID
                    sSum += sample(x, y); sN++
                }
            }
        }
        val subj = if (sN > 0) sSum.toFloat() / sN else 128f
        val bg = if (bN > 0) bSum.toFloat() / bN else subj   // subject fills screen -> no background to compare
        return floatArrayOf(subj, bg)
    }
}
