package com.mockgeo.core.route

import com.google.common.truth.Truth.assertThat
import com.mockgeo.core.model.JoystickVector
import com.mockgeo.core.model.LatLng
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SmoothMotionTest {

    @Test
    fun `SpeedCurves sineAt matches sine closure across ramp regimes`() {
        for ((ramp, total) in listOf(0.0 to 100.0, 50.0 to 60.0, 20.0 to 500.0)) {
            val closure = SpeedCurves.sine(10.0, ramp, total)
            for (step in 0..10) {
                val progress = total * step / 10.0
                assertThat(SpeedCurves.sineAt(10.0, ramp, total, progress))
                    .isWithin(1e-12)
                    .of(closure(progress))
            }
        }
    }

    @Test
    fun `JoystickMover updateSpeed preserves heading and momentum`() {
        val mover = JoystickMover(speedMps = 5.0, decaySeconds = 1.0)
        val origin = LatLng(39.9, 116.4)
        val east = JoystickVector.fromRaw(1f, 0f)

        val p1 = mover.advance(origin, east, 1.0)
        assertThat(mover.currentBearing()).isWithin(0.5f).of(90f)
        assertThat(origin.distanceTo(p1)).isWithin(0.2).of(5.0)

        mover.updateSpeed(15.0)
        // Heading is preserved even before the next advance.
        assertThat(mover.currentBearing()).isWithin(0.5f).of(90f)
        val p2 = mover.advance(p1, east, 1.0)
        assertThat(mover.currentBearing()).isWithin(0.5f).of(90f)
        assertThat(p1.distanceTo(p2)).isWithin(0.3).of(15.0)

        // Lowering max speed clamps current velocity cleanly.
        mover.updateSpeed(3.0)
        assertThat(mover.currentSpeed()).isAtMost(3.0)
        assertThat(mover.currentBearing()).isWithin(0.5f).of(90f)
    }

    @Test
    fun `JoystickMover resetVelocity clears decay drift and rejects invalid speed`() {
        val mover = JoystickMover(speedMps = 10.0, decaySeconds = 1.0)
        val origin = LatLng(39.9, 116.4)
        val p1 = mover.advance(origin, JoystickVector.fromRaw(0f, -1f), 1.0)
        assertThat(mover.currentSpeed()).isGreaterThan(0.0)

        mover.resetVelocity()
        val p2 = mover.advance(p1, JoystickVector(0f, 0f), 1.0)
        assertThat(p2).isEqualTo(p1)
        assertThat(mover.currentSpeed()).isEqualTo(0.0)

        assertThrows<IllegalArgumentException> { mover.updateSpeed(-1.0) }
        assertThrows<IllegalArgumentException> { mover.updateSpeed(Double.NaN) }
    }
}
