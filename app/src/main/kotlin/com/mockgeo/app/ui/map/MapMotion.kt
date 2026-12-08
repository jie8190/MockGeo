package com.mockgeo.app.ui.map

import com.mockgeo.core.model.LatLng

/** Pure motion interpolation, heading conversion, and trailing-edge follow scheduling shared by map renderers. */
internal object MapMotion {
    const val MIN_FOLLOW_INTERVAL_MS = 160L
    const val DEFAULT_CAMERA_ANIM_MS = 240L
    const val DEFAULT_MARKER_ANIM_MS = 220L
    private const val IDLE_CADENCE_RESET_MS = 1_800L
    private const val MAX_CONTINUOUS_STEP_M = 250.0
    private const val MIN_INTERPOLATE_STEP_M = 0.05

    fun followAnimationMs(elapsedSinceLastMs: Long): Long =
        if (elapsedSinceLastMs <= 0L || elapsedSinceLastMs > IDLE_CADENCE_RESET_MS) DEFAULT_CAMERA_ANIM_MS
        else (elapsedSinceLastMs * 0.88).toLong().coerceIn(190L, 850L)

    fun markerAnimationMs(elapsedSinceLastMs: Long): Long =
        if (elapsedSinceLastMs <= 0L || elapsedSinceLastMs > IDLE_CADENCE_RESET_MS) DEFAULT_MARKER_ANIM_MS
        else (elapsedSinceLastMs * 0.92).toLong().coerceIn(160L, 950L)

    fun shouldSnapMarker(previous: LatLng?, target: LatLng, speedMps: Double, elapsedMs: Long): Boolean {
        if (previous == null) return true
        val distance = previous.distanceTo(target)
        if (!distance.isFinite() || distance < MIN_INTERPOLATE_STEP_M || distance > MAX_CONTINUOUS_STEP_M) return true
        val dtSec = elapsedMs.coerceIn(100L, 2_500L) / 1000.0
        val maxContinuousDist = if (speedMps > 0.05) {
            (speedMps * dtSec * 2.5 + 18.0).coerceAtMost(MAX_CONTINUOUS_STEP_M)
        } else {
            15.0
        }
        return distance > maxContinuousDist
    }

    fun interpolateLatLng(from: LatLng, to: LatLng, fraction: Float): LatLng {
        val t = fraction.coerceIn(0f, 1f).toDouble()
        val deltaLng = ((to.lng - from.lng + 540.0) % 360.0) - 180.0
        val lng = ((from.lng + deltaLng * t + 540.0) % 360.0) - 180.0
        val lat = (from.lat + (to.lat - from.lat) * t).coerceIn(-90.0, 90.0)
        return LatLng(lat, lng)
    }

    fun normalizeBearingDeg(deg: Float): Float =
        if (deg.isFinite()) ((deg % 360f) + 360f) % 360f else 0f

    fun interpolateBearingDeg(fromDeg: Float, toDeg: Float, fraction: Float): Float {
        val t = fraction.coerceIn(0f, 1f)
        val start = normalizeBearingDeg(fromDeg)
        val end = normalizeBearingDeg(toDeg)
        val delta = (((end - start) % 360f) + 540f) % 360f - 180f
        return normalizeBearingDeg(start + delta * t)
    }

    fun angularDeltaDeg(fromDeg: Float, toDeg: Float): Float {
        val start = normalizeBearingDeg(fromDeg)
        val end = normalizeBearingDeg(toDeg)
        val delta = (((end - start) % 360f) + 540f) % 360f - 180f
        return kotlin.math.abs(delta)
    }

    /**
     * Both AMap (`Marker.setRotateAngle`) and osmdroid (`Marker.setRotation`, which draws with `-mBearing`)
     * interpret rotation counter-clockwise from North; this converts clockwise compass bearing accordingly.
     */
    fun counterClockwiseRotationForBearing(bearingDeg: Float, cameraBearingDeg: Float = 0f): Float =
        normalizeBearingDeg(360f - normalizeBearingDeg(bearingDeg) + cameraBearingDeg)
}

/**
 * Coalesces rapid follow-camera bursts with a trailing-edge flush so 200-250ms ticks execute smoothly
 * without sawtooth drops and the final resting position is never permanently discarded.
 */
internal class FollowCameraThrottle(
    private val minIntervalMs: Long = MapMotion.MIN_FOLLOW_INTERVAL_MS,
) {
    sealed interface Decision {
        data class ExecuteNow(val pos: LatLng, val animate: Boolean, val durationMs: Long) : Decision
        data class Defer(val delayMs: Long) : Decision
    }

    private var hasDispatched = false
    private var lastDispatchedAtMs = 0L
    private var pendingPos: LatLng? = null
    private var pendingAnimate = true

    fun hasPending(): Boolean = pendingPos != null

    fun submit(nowMs: Long, pos: LatLng, animate: Boolean): Decision {
        val elapsed = if (!hasDispatched) Long.MAX_VALUE else nowMs - lastDispatchedAtMs
        if (!animate || elapsed >= minIntervalMs || elapsed < 0L) {
            pendingPos = null
            val duration = MapMotion.followAnimationMs(if (!hasDispatched) 0L else elapsed)
            hasDispatched = true
            lastDispatchedAtMs = nowMs
            return Decision.ExecuteNow(pos, animate, duration)
        }
        pendingPos = pos
        pendingAnimate = animate
        return Decision.Defer((minIntervalMs - elapsed).coerceAtLeast(1L))
    }

    fun flushPending(nowMs: Long): Decision.ExecuteNow? {
        val pos = pendingPos ?: return null
        val animate = pendingAnimate
        pendingPos = null
        val elapsed = if (!hasDispatched) 0L else (nowMs - lastDispatchedAtMs).coerceAtLeast(0L)
        hasDispatched = true
        lastDispatchedAtMs = nowMs
        return Decision.ExecuteNow(pos, animate, MapMotion.followAnimationMs(elapsed))
    }

    fun markDispatched(nowMs: Long) {
        pendingPos = null
        hasDispatched = true
        lastDispatchedAtMs = nowMs
    }

    fun cancelPending() {
        pendingPos = null
    }

    fun reset() {
        pendingPos = null
        hasDispatched = false
        lastDispatchedAtMs = 0L
    }
}
