package com.mockgeo.app.ui.map

import com.google.common.truth.Truth.assertThat
import com.mockgeo.core.model.LatLng
import org.junit.jupiter.api.Test

class MapMotionTest {

    private val origin = LatLng(39.9042, 116.4074)

    @Test
    fun `follow throttle executes every 200ms and 250ms tick without dropping frames`() {
        val throttle = FollowCameraThrottle()
        var now = 1_000L
        repeat(6) { idx ->
            val target = origin.destination(90.0, idx * 2.0)
            val decision = throttle.submit(now, target, animate = true)
            assertThat(decision).isInstanceOf(FollowCameraThrottle.Decision.ExecuteNow::class.java)
            val exec = decision as FollowCameraThrottle.Decision.ExecuteNow
            assertThat(exec.pos).isEqualTo(target)
            if (idx > 0) assertThat(exec.durationMs).isIn(190L..250L)
            now += 200L
        }
    }

    @Test
    fun `follow throttle coalesces burst ticks and flushes final resting position`() {
        val throttle = FollowCameraThrottle()
        val p1 = origin
        val p2 = origin.destination(90.0, 2.0)
        val p3 = origin.destination(90.0, 4.0)

        assertThat(throttle.submit(1_000L, p1, true))
            .isInstanceOf(FollowCameraThrottle.Decision.ExecuteNow::class.java)

        val d2 = throttle.submit(1_040L, p2, true)
        assertThat(d2).isInstanceOf(FollowCameraThrottle.Decision.Defer::class.java)
        assertThat((d2 as FollowCameraThrottle.Decision.Defer).delayMs).isEqualTo(120L)

        // Newer burst overwrites pending position with the final frame p3.
        val d3 = throttle.submit(1_090L, p3, true)
        assertThat(d3).isInstanceOf(FollowCameraThrottle.Decision.Defer::class.java)
        assertThat((d3 as FollowCameraThrottle.Decision.Defer).delayMs).isEqualTo(70L)

        val flushed = throttle.flushPending(1_160L)
        assertThat(flushed).isNotNull()
        assertThat(flushed!!.pos).isEqualTo(p3)
        assertThat(throttle.flushPending(1_200L)).isNull()
    }

    @Test
    fun `cancelPending prevents deferred follow frame from hijacking camera after gesture`() {
        val throttle = FollowCameraThrottle()
        throttle.submit(1_000L, origin, true)
        throttle.submit(1_050L, origin.destination(90.0, 5.0), true)
        throttle.cancelPending()
        assertThat(throttle.flushPending(1_200L)).isNull()
    }

    @Test
    fun `shouldSnapMarker snaps on first placement teleports and loop wraps but glides on motion`() {
        assertThat(MapMotion.shouldSnapMarker(null, origin, 0.0, 0L)).isTrue()

        // Stationary jitter step (<15m) glides; stationary teleport (>15m) snaps.
        assertThat(MapMotion.shouldSnapMarker(origin, origin.destination(90.0, 3.0), 0.0, 1_000L)).isFalse()
        assertThat(MapMotion.shouldSnapMarker(origin, origin.destination(90.0, 40.0), 0.0, 1_000L)).isTrue()

        // High-speed driving (30 m/s over 1s = 30m) glides smoothly.
        assertThat(MapMotion.shouldSnapMarker(origin, origin.destination(90.0, 30.0), 30.0, 1_000L)).isFalse()

        // Walking LOOP wrap (80m jump at 1.4 m/s) snaps cleanly instead of flying across blocks.
        assertThat(MapMotion.shouldSnapMarker(origin, origin.destination(270.0, 80.0), 1.4, 1_000L)).isTrue()

        // Long teleport (>250m) always snaps even at max speed.
        assertThat(MapMotion.shouldSnapMarker(origin, origin.destination(90.0, 500.0), 30.0, 1_000L)).isTrue()
    }

    @Test
    fun `interpolateLatLng handles antimeridian and interpolateBearingDeg uses shortest arc`() {
        val mid = MapMotion.interpolateLatLng(LatLng(0.0, 179.9), LatLng(0.0, -179.9), 0.5f)
        assertThat(kotlin.math.abs(mid.lng)).isWithin(1e-5).of(180.0)

        assertThat(MapMotion.interpolateBearingDeg(355f, 5f, 0.5f)).isWithin(0.01f).of(0f)
        assertThat(MapMotion.interpolateBearingDeg(5f, 355f, 0.5f)).isWithin(0.01f).of(0f)
        assertThat(MapMotion.interpolateBearingDeg(90f, 180f, 0.5f)).isWithin(0.01f).of(135f)

        // Compass bearing clockwise -> CCW map marker rotation
        assertThat(MapMotion.counterClockwiseRotationForBearing(0f)).isWithin(0.01f).of(0f)
        assertThat(MapMotion.counterClockwiseRotationForBearing(90f)).isWithin(0.01f).of(270f)
        assertThat(MapMotion.counterClockwiseRotationForBearing(180f)).isWithin(0.01f).of(180f)
        assertThat(MapMotion.counterClockwiseRotationForBearing(270f)).isWithin(0.01f).of(90f)
        assertThat(MapMotion.angularDeltaDeg(355f, 5f)).isWithin(0.01f).of(10f)
        assertThat(MapMotion.angularDeltaDeg(10f, 190f)).isWithin(0.01f).of(180f)
    }

    @Test
    fun `follow throttle handles zero timestamp non-animated immediate moves and markDispatched`() {
        val throttle = FollowCameraThrottle(minIntervalMs = 160L)
        val p1 = origin
        val p2 = origin.destination(90.0, 3.0)
        val p3 = origin.destination(90.0, 6.0)

        // First call at t=0ms must still record dispatch so t=40ms is properly throttled.
        assertThat(throttle.submit(0L, p1, animate = true))
            .isInstanceOf(FollowCameraThrottle.Decision.ExecuteNow::class.java)
        assertThat(throttle.submit(40L, p2, animate = true))
            .isInstanceOf(FollowCameraThrottle.Decision.Defer::class.java)
        assertThat(throttle.hasPending()).isTrue()

        // Explicit non-animated move bypasses deferral and clears pending deferred frame.
        val snap = throttle.submit(60L, p3, animate = false)
        assertThat(snap).isInstanceOf(FollowCameraThrottle.Decision.ExecuteNow::class.java)
        assertThat((snap as FollowCameraThrottle.Decision.ExecuteNow).animate).isFalse()
        assertThat(throttle.hasPending()).isFalse()

        // markDispatched protects forced/zoom moves from being overridden 10ms later by a follow tick.
        throttle.markDispatched(500L)
        val afterForce = throttle.submit(510L, p1, animate = true)
        assertThat(afterForce).isInstanceOf(FollowCameraThrottle.Decision.Defer::class.java)
        assertThat((afterForce as FollowCameraThrottle.Decision.Defer).delayMs).isEqualTo(150L)
    }
}
