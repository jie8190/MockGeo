package com.mockgeo.app.overlay

import com.mockgeo.core.data.prefs.AppSettings
import kotlin.math.abs
import kotlin.math.roundToInt

/** Pure speed-stepping, edge-anchoring, and persistence-reconciliation logic for the floating overlay. */
internal object OverlayMath {
    val MIN_SPEED_KMH: Double = AppSettings.ROUTE_SPEED_RANGE_MPS.start * 3.6 // 0.36 km/h
    val MAX_SPEED_KMH: Double = AppSettings.ROUTE_SPEED_RANGE_MPS.endInclusive * 3.6 // 108.0 km/h
    const val SPEED_RECONCILE_TIMEOUT_MS = 2_000L

    fun formatSpeedKmh(kmh: Double): String =
        if (kmh.isFinite() && kmh < 0.5) String.format(java.util.Locale.ROOT, "%.2f km/h", kmh)
        else String.format(java.util.Locale.ROOT, "%.1f km/h", if (kmh.isFinite()) kmh else 0.0)

    /**
     * Steps speed monotonically up or down within [MIN_SPEED_KMH, MAX_SPEED_KMH].
     * Guarantees decrementing never increases speed (e.g. 0.4 km/h -> 0.36 km/h) and incrementing never decreases it.
     */
    fun adjustSpeedKmh(currentKmh: Double, deltaSign: Int): Double {
        if (!currentKmh.isFinite()) return 5.0
        val clamped = currentKmh.coerceIn(MIN_SPEED_KMH, MAX_SPEED_KMH)
        if (deltaSign == 0) return clamped
        return if (deltaSign < 0) {
            if (clamped <= 0.5 + 1e-4) {
                MIN_SPEED_KMH
            } else {
                val stepKmh = when {
                    clamped <= 2.0 -> 0.5
                    clamped <= 10.0 -> 1.0
                    clamped <= 30.0 -> 2.0
                    else -> 5.0
                }
                val raw = clamped - stepKmh
                val snapped = if (stepKmh < 1.0) (raw * 2.0).roundToInt() / 2.0 else raw.roundToInt().toDouble()
                snapped.coerceAtMost(clamped).coerceIn(MIN_SPEED_KMH, MAX_SPEED_KMH)
            }
        } else {
            if (clamped < 0.5 - 1e-4) {
                0.5
            } else {
                val stepKmh = when {
                    clamped < 2.0 -> 0.5
                    clamped < 10.0 -> 1.0
                    clamped < 30.0 -> 2.0
                    else -> 5.0
                }
                val raw = clamped + stepKmh
                val snapped = if (stepKmh < 1.0) (raw * 2.0).roundToInt() / 2.0 else raw.roundToInt().toDouble()
                snapped.coerceAtLeast(clamped).coerceIn(MIN_SPEED_KMH, MAX_SPEED_KMH)
            }
        }
    }

    /**
     * Keeps the overlay anchored to its nearest horizontal screen edge (left or right) when its width
     * changes between collapsed pill and expanded panel.
     */
    fun computeAnchoredX(oldX: Int, oldWidth: Int, newWidth: Int, screenWidth: Int): Int {
        val maxX = (screenWidth - newWidth).coerceAtLeast(0)
        val rightAnchored = (oldX + oldWidth / 2) >= screenWidth / 2
        return if (rightAnchored) {
            val oldRightEdge = (oldX + oldWidth).coerceAtMost(screenWidth)
            (oldRightEdge - newWidth).coerceIn(0, maxX)
        } else {
            oldX.coerceIn(0, maxX)
        }
    }

    /** Computes the horizontal edge-snap destination for a released collapsed pill. */
    fun computeEdgeSnapTargetX(currentX: Int, viewWidth: Int, screenWidth: Int, edgeMarginPx: Int): Int {
        val maxX = (screenWidth - viewWidth).coerceAtLeast(0)
        val margin = edgeMarginPx.coerceIn(0, maxX / 2)
        val snapRight = (currentX + viewWidth / 2) >= screenWidth / 2
        return if (snapRight) (screenWidth - viewWidth - margin).coerceIn(0, maxX)
        else margin.coerceIn(0, maxX)
    }
}

/**
 * Reconciles optimistic local speed edits against asynchronous DataStore emissions.
 * Ignores stale intermediate values until the target is echoed back or the reconciliation window expires.
 */
internal class SpeedReconciler(
    private val timeoutMs: Long = OverlayMath.SPEED_RECONCILE_TIMEOUT_MS,
) {
    private var pendingTargetMps: Double? = null
    private var pendingAtMs: Long = 0L

    fun recordLocalEdit(targetMps: Double, currentMps: Double, nowMs: Long): Boolean {
        val changed = abs(targetMps - currentMps) >= 1e-5
        if (changed || pendingTargetMps != null) {
            pendingTargetMps = targetMps
            pendingAtMs = nowMs
        }
        return changed
    }

    fun onWriteSettled(writtenMps: Double, currentPersistedMps: Double) {
        val pending = pendingTargetMps ?: return
        if (abs(writtenMps - pending) < 1e-4 && abs(currentPersistedMps - pending) < 1e-4) {
            pendingTargetMps = null
        }
    }

    fun onPersistedSpeed(persistedMps: Double, nowMs: Long): Double? {
        val pending = pendingTargetMps ?: return persistedMps
        if (abs(persistedMps - pending) < 1e-4) {
            pendingTargetMps = null
            return persistedMps
        }
        val elapsed = nowMs - pendingAtMs
        if (elapsed !in 0L until timeoutMs) {
            pendingTargetMps = null
            return persistedMps
        }
        return null
    }
}
