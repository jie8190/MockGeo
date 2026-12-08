package com.mockgeo.app.overlay

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class OverlayMathTest {

    @Test
    fun `adjustSpeedKmh steps down cleanly to 0_36 kmh floor and stays monotonic`() {
        // Bug regression: tapping '-' at 0.4 km/h must decrease to 0.36, never jump up to 0.5.
        assertThat(OverlayMath.adjustSpeedKmh(0.4, -1)).isWithin(1e-6).of(OverlayMath.MIN_SPEED_KMH)
        assertThat(OverlayMath.adjustSpeedKmh(0.5, -1)).isWithin(1e-6).of(OverlayMath.MIN_SPEED_KMH)
        assertThat(OverlayMath.adjustSpeedKmh(OverlayMath.MIN_SPEED_KMH, -1)).isWithin(1e-6).of(OverlayMath.MIN_SPEED_KMH)

        // Stepping up from 0.36 hits 0.5, 1.0, 1.5, 2.0, 3.0...
        assertThat(OverlayMath.adjustSpeedKmh(OverlayMath.MIN_SPEED_KMH, +1)).isWithin(1e-6).of(0.5)
        assertThat(OverlayMath.adjustSpeedKmh(0.5, +1)).isWithin(1e-6).of(1.0)
        assertThat(OverlayMath.adjustSpeedKmh(2.0, +1)).isWithin(1e-6).of(3.0)
        assertThat(OverlayMath.adjustSpeedKmh(2.0, -1)).isWithin(1e-6).of(1.5)
        assertThat(OverlayMath.adjustSpeedKmh(108.0, +1)).isWithin(1e-6).of(108.0)

        // Monotonicity sweep across entire valid speed range.
        assertThat(OverlayMath.MIN_SPEED_KMH / 3.6).isWithin(1e-12).of(0.1)
        var v = OverlayMath.MIN_SPEED_KMH
        while (v <= OverlayMath.MAX_SPEED_KMH) {
            assertThat(OverlayMath.adjustSpeedKmh(v, -1)).isAtMost(v)
            assertThat(OverlayMath.adjustSpeedKmh(v, +1)).isAtLeast(v)
            v += 0.37
        }
    }

    @Test
    fun `computeAnchoredX keeps right edge pinned on right half and left edge pinned on left half`() {
        // Screen 1080px, expanded panel 700px parked near right edge (x = 360, rightEdge = 1060).
        // Collapsing to 300px pill must preserve rightEdge = 1060 -> x = 760.
        assertThat(OverlayMath.computeAnchoredX(oldX = 360, oldWidth = 700, newWidth = 300, screenWidth = 1080))
            .isEqualTo(760)
        // Expanding back from 300px at x = 760 -> x = 360 (same rightEdge = 1060).
        assertThat(OverlayMath.computeAnchoredX(oldX = 760, oldWidth = 300, newWidth = 700, screenWidth = 1080))
            .isEqualTo(360)

        // Left half: parked at x = 24 -> keeps left edge at 24.
        assertThat(OverlayMath.computeAnchoredX(oldX = 24, oldWidth = 700, newWidth = 300, screenWidth = 1080))
            .isEqualTo(24)
        assertThat(OverlayMath.computeAnchoredX(oldX = 24, oldWidth = 300, newWidth = 700, screenWidth = 1080))
            .isEqualTo(24)
    }

    @Test
    fun `computeEdgeSnapTargetX snaps collapsed pill to nearest horizontal edge with margin`() {
        assertThat(OverlayMath.computeEdgeSnapTargetX(currentX = 200, viewWidth = 240, screenWidth = 1080, edgeMarginPx = 24))
            .isEqualTo(24)
        assertThat(OverlayMath.computeEdgeSnapTargetX(currentX = 500, viewWidth = 240, screenWidth = 1080, edgeMarginPx = 24))
            .isEqualTo(1080 - 240 - 24)
    }

    @Test
    fun `SpeedReconciler ignores stale older emissions until target echoes or timeout expires`() {
        val reconciler = SpeedReconciler(timeoutMs = 2_000L)

        // External emission applies immediately when idle.
        assertThat(reconciler.onPersistedSpeed(2.0, nowMs = 100L)).isEqualTo(2.0)

        // Rapid local edits: 2.0 -> 3.0 -> 4.0 -> 5.0
        assertThat(reconciler.recordLocalEdit(3.0, 2.0, nowMs = 200L)).isTrue()
        assertThat(reconciler.recordLocalEdit(4.0, 3.0, nowMs = 240L)).isTrue()
        assertThat(reconciler.recordLocalEdit(5.0, 4.0, nowMs = 280L)).isTrue()

        // Stale intermediate emissions (3.0, 4.0) are ignored even > 400ms later.
        assertThat(reconciler.onPersistedSpeed(3.0, nowMs = 800L)).isNull()
        assertThat(reconciler.onPersistedSpeed(4.0, nowMs = 1_000L)).isNull()

        // Matching echo clears pending target; subsequent external edit applies immediately.
        assertThat(reconciler.onPersistedSpeed(5.0, nowMs = 1_100L)).isEqualTo(5.0)
        assertThat(reconciler.onPersistedSpeed(1.5, nowMs = 1_150L)).isEqualTo(1.5)

        // Unmatched write eventually reconciles after timeout.
        assertThat(reconciler.recordLocalEdit(8.0, 1.5, nowMs = 2_000L)).isTrue()
        assertThat(reconciler.onPersistedSpeed(1.5, nowMs = 3_999L)).isNull()
        assertThat(reconciler.onPersistedSpeed(1.5, nowMs = 4_000L)).isEqualTo(1.5)

        // Rapid A -> B -> A conflated back to existing A clears pending once write settles.
        assertThat(reconciler.recordLocalEdit(3.0, 1.5, nowMs = 5_000L)).isTrue()
        assertThat(reconciler.recordLocalEdit(1.5, 3.0, nowMs = 5_020L)).isTrue()
        reconciler.onWriteSettled(writtenMps = 1.5, currentPersistedMps = 1.5)
        assertThat(reconciler.onPersistedSpeed(9.0, nowMs = 5_100L)).isEqualTo(9.0)
    }

    @Test
    fun `formatSpeedKmh distinguishes sub-0_5 floor from 0_4`() {
        assertThat(OverlayMath.formatSpeedKmh(OverlayMath.MIN_SPEED_KMH)).isEqualTo("0.36 km/h")
        assertThat(OverlayMath.formatSpeedKmh(0.4)).isEqualTo("0.40 km/h")
        assertThat(OverlayMath.formatSpeedKmh(0.5)).isEqualTo("0.5 km/h")
        assertThat(OverlayMath.formatSpeedKmh(5.04)).isEqualTo("5.0 km/h")
    }
}
