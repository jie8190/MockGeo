package com.mockgeo.app.sim

import com.google.common.truth.Truth.assertThat
import com.mockgeo.core.data.prefs.AppSettings
import com.mockgeo.core.engine.*
import com.mockgeo.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SimControllerTest {
    private class Sink : InjectionEngine {
        val snapshots = mutableListOf<SimConfig>()
        val events = mutableListOf<String>()
        val state = MutableStateFlow<EngineState>(EngineState.Idle)
        var stopFails = false
        override suspend fun capability() = EngineCapability("test", "Test", false, false, true, true)
        override suspend fun selfCheck() = emptyList<CheckResult>()
        override fun state() = state
        override suspend fun start(cfg: SimConfig): Result<Unit> {
            snapshots += cfg; events += "start"; state.value = EngineState.Running(0, cfg)
            return Result.success(Unit)
        }
        override suspend fun update(cfg: SimConfig): Result<Unit> {
            snapshots += cfg; events += "update"; state.value = EngineState.Running(0, cfg)
            return Result.success(Unit)
        }
        override suspend fun stop(): Result<Unit> {
            events += "stop"
            if (stopFails) return Result.failure(IllegalStateException("stop failed"))
            state.value = EngineState.Idle
            return Result.success(Unit)
        }
    }
    private fun TestScope.controller(sink: Sink): SimController {
        val clock = object : Clock {
            override fun currentTimeMillis() = testScheduler.currentTime
            override fun elapsedRealtime() = testScheduler.currentTime
            override fun elapsedRealtimeNanos() = testScheduler.currentTime * 1_000_000
        }
        val log = RingSimLogger()
        return SimController(SimulationSession(sink, clock, log, backgroundScope), clock, log, backgroundScope)
    }
    private val a = LatLng(39.9, 116.4)
    private val b = a.destination(90.0, 1000.0)

    @Test fun `smooth loop continues through multiple endpoints and pauses without adding laps`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(sineSpeedCurve = true, jitterEnabled = false, stepCadenceSpm = 120))
        controller.startRoute(listOf(a, a.destination(90.0, 12.0)), RouteMode.LOOP, 4.0)
        runCurrent(); advanceTimeBy(60_000); runCurrent()
        assertThat(controller.ui.value.completedLaps).isAtLeast(2)
        assertThat(controller.ui.value.engineState).isInstanceOf(EngineState.Running::class.java)
        assertThat(sink.snapshots.last().stepCadenceSpm).isEqualTo(120)
        controller.pause(); runCurrent()
        val laps = controller.ui.value.completedLaps
        val position = controller.ui.value.currentPosition
        advanceTimeBy(30_000); runCurrent()
        assertThat(controller.ui.value.completedLaps).isEqualTo(laps)
        assertThat(controller.ui.value.currentPosition).isEqualTo(position)
        controller.resume(); runCurrent(); advanceTimeBy(60_000); runCurrent()
        assertThat(controller.ui.value.completedLaps).isGreaterThan(laps)
    }

    @Test fun `default smooth route moves and pause freezes without catch up`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.startRoute(listOf(a, b), RouteMode.ONCE, 5.0)
        runCurrent(); advanceTimeBy(2000); runCurrent()
        assertThat(a.distanceTo(controller.ui.value.currentPosition!!)).isGreaterThan(0.1)
        controller.pause(); runCurrent()
        val frozen = controller.ui.value.currentPosition!!
        val progress = controller.ui.value.routeProgress
        advanceTimeBy(30_000); runCurrent()
        assertThat(controller.ui.value.currentPosition).isEqualTo(frozen)
        assertThat(controller.ui.value.currentSpeedMps).isEqualTo(0.0)
        assertThat(controller.ui.value.routeProgress).isEqualTo(progress)
        controller.resume(); runCurrent(); advanceTimeBy(1000); runCurrent()
        val moved = frozen.distanceTo(controller.ui.value.currentPosition!!)
        assertThat(moved).isGreaterThan(0.0)
        assertThat(moved).isLessThan(6.0)
    }

    @Test fun `stop never emits another update`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.startRoute(listOf(a, b), RouteMode.LOOP, 5.0)
        runCurrent(); advanceTimeBy(1500); runCurrent()
        controller.stop(); runCurrent()
        val count = sink.snapshots.size
        advanceTimeBy(10_000); runCurrent()
        assertThat(sink.snapshots.size).isEqualTo(count)
        assertThat(sink.events.last()).isEqualTo("stop")
        assertThat(controller.ui.value.engineState).isEqualTo(EngineState.Idle)
    }

    @Test fun `mode replacement stops old engine before publishing new coordinates`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.startFixed(a); runCurrent()
        controller.startJoystick(b, 3.0); runCurrent()
        assertThat(sink.events).containsExactly("start", "stop", "start").inOrder()
        assertThat(controller.ui.value.mode).isEqualTo(SimController.Mode.JOYSTICK)
        assertThat(sink.snapshots.last().position).isEqualTo(b)
    }

    @Test fun `failed cleanup preserves old mode and does not start new engine`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.startFixed(a); runCurrent()
        sink.stopFails = true
        controller.startJoystick(b, 3.0); runCurrent()
        assertThat(sink.events.count { it == "start" }).isEqualTo(1)
        assertThat(controller.ui.value.mode).isEqualTo(SimController.Mode.FIXED)
        assertThat(controller.ui.value.engineState).isInstanceOf(EngineState.Running::class.java)
    }

    @Test fun `route speed changes affect the active route`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(sineSpeedCurve = false, routeSpeedMps = 1.0))
        controller.startRoute(listOf(a, b), RouteMode.ONCE, 1.0)
        runCurrent(); advanceTimeBy(1000); runCurrent()
        val first = controller.ui.value.currentPosition!!
        controller.updateSettings(AppSettings(sineSpeedCurve = false, routeSpeedMps = 10.0))
        advanceTimeBy(1000); runCurrent()
        assertThat(first.distanceTo(controller.ui.value.currentPosition!!)).isWithin(0.1).of(10.0)
    }

    @Test fun `fixed jitter on the date line keeps running instead of failing`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(jitterEnabled = true, jitterMeters = 50.0))
        val edge = LatLng(10.0, 180.0)
        controller.startFixed(edge)
        runCurrent(); advanceTimeBy(30_000); runCurrent()
        assertThat(controller.ui.value.engineState).isInstanceOf(EngineState.Running::class.java)
        assertThat(sink.events.count { it == "update" }).isAtLeast(20)
        assertThat(sink.events).doesNotContain("stop")
        sink.snapshots.forEach { assertThat(edge.distanceTo(it.position)).isAtMost(50.5) }
    }

    @Test fun `GPX altitude and segment speed survive playback and pause`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(sineSpeedCurve = false))
        controller.startRoute(listOf(a, b), RouteMode.ONCE, 1.4, listOf(
            RoutePoint(seq = 0, lat = a.lat, lng = a.lng, altitude = 100.0),
            RoutePoint(seq = 1, lat = b.lat, lng = b.lng, altitude = 200.0, speedMps = 10.0),
        ))
        runCurrent(); advanceTimeBy(1000); runCurrent()
        assertThat(sink.snapshots.last().speedMps).isEqualTo(10f)
        assertThat(sink.snapshots.last().altitude).isWithin(0.1).of(101.0)
        controller.pause(); runCurrent()
        assertThat(sink.snapshots.last().altitude).isWithin(0.1).of(101.0)
        assertThat(sink.snapshots.last().speedMps).isEqualTo(0f)
    }

    @Test fun `teleport in fixed mode updates immediately without stopping engine`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(jitterEnabled = false, simIntervalMs = 1000L))
        controller.startFixed(a); runCurrent()
        assertThat(sink.events).containsExactly("start")

        val jumped = controller.teleport(b); runCurrent()
        assertThat(jumped).isTrue()
        assertThat(sink.events).doesNotContain("stop")
        assertThat(sink.events.count { it == "start" }).isEqualTo(1)
        assertThat(controller.ui.value.currentPosition).isEqualTo(b)
        assertThat(sink.snapshots.last().position).isEqualTo(b)

        advanceTimeBy(2000); runCurrent()
        assertThat(controller.ui.value.currentPosition).isEqualTo(b)
        assertThat(sink.snapshots.last().position).isEqualTo(b)
    }

    @Test fun `teleport in route mode or idle is rejected without side effects`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        assertThat(controller.teleport(b)).isFalse()

        controller.startRoute(listOf(a, b), RouteMode.ONCE, 5.0, name = "晨跑路线"); runCurrent()
        assertThat(controller.ui.value.routeName).isEqualTo("晨跑路线")
        assertThat(controller.teleport(b)).isFalse()
        assertThat(controller.ui.value.mode).isEqualTo(SimController.Mode.ROUTE)
    }

    @Test fun `joystick responds immediately and preserves bearing across live speed changes`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 4.0, jitterEnabled = false))
        controller.startJoystick(a, 4.0); runCurrent()
        val before = sink.snapshots.size

        // Engaging joystick wakes immediately rather than waiting 1000ms.
        controller.setJoystick(JoystickVector.fromRaw(1f, 0f)) // East = 90°
        runCurrent()
        assertThat(sink.snapshots.size).isGreaterThan(before)
        assertThat(sink.snapshots.last().bearingDeg).isWithin(0.5f).of(90f)
        assertThat(sink.snapshots.last().speedMps).isWithin(0.1f).of(4f)

        // Responsive active cadence advances within 250ms even when base interval is 1000ms.
        advanceTimeBy(250); runCurrent()
        val after250 = controller.ui.value.currentPosition!!
        assertThat(a.distanceTo(after250)).isWithin(0.2).of(1.0)

        // Live speed increase preserves bearing without resetting to North.
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 12.0, jitterEnabled = false))
        advanceTimeBy(250); runCurrent()
        assertThat(controller.ui.value.currentBearingDeg).isWithin(0.5f).of(90f)
        assertThat(after250.distanceTo(controller.ui.value.currentPosition!!)).isWithin(0.3).of(3.0)
    }

    @Test fun `joystick jitter stays bounded around base anchor without drifting away`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(simIntervalMs = 500L, jitterEnabled = true, jitterMeters = 10.0))
        controller.startJoystick(a, 4.0); runCurrent()
        advanceTimeBy(15_000); runCurrent()
        // Idle joystick with jitter enabled must stay within jitter radius of origin.
        sink.snapshots.forEach { assertThat(a.distanceTo(it.position)).isAtMost(10.5) }
    }

    @Test fun `reportIntervalMs propagates from settings and resume emits immediate speed`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(simIntervalMs = 200L, sineSpeedCurve = false))
        controller.startRoute(listOf(a, b), RouteMode.ONCE, 5.0); runCurrent()
        assertThat(sink.snapshots.last().reportIntervalMs).isEqualTo(200L)

        advanceTimeBy(400); runCurrent()
        controller.pause(); runCurrent()
        assertThat(sink.snapshots.last().speedMps).isEqualTo(0f)

        // Resuming immediately publishes non-zero speed before waiting for the next interval.
        controller.resume(); runCurrent()
        assertThat(sink.snapshots.last().speedMps).isWithin(0.1f).of(5f)
    }

    @Test fun `engaging joystick after idle period does not lunge and lowers reportIntervalMs while active`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 12.0, jitterEnabled = false))
        controller.startJoystick(a, 12.0); runCurrent()
        assertThat(sink.snapshots.last().reportIntervalMs).isEqualTo(1000L)

        // Sit idle for 900ms (almost the full base interval) before touching the joystick.
        advanceTimeBy(900); runCurrent()
        controller.setJoystick(JoystickVector.fromRaw(1f, 0f)) // East = 90°
        runCurrent()

        // Must NOT jump 12 * 0.9 = 10.8m on the instant of touch; must immediately publish heading, speed, and 250ms cadence.
        assertThat(a.distanceTo(controller.ui.value.currentPosition!!)).isLessThan(0.01)
        assertThat(sink.snapshots.last().bearingDeg).isWithin(0.5f).of(90f)
        assertThat(sink.snapshots.last().speedMps).isWithin(0.1f).of(12f)
        assertThat(sink.snapshots.last().reportIntervalMs).isEqualTo(250L)

        // Next 250ms tick moves accurately by 12 * 0.25 = 3.0m.
        advanceTimeBy(250); runCurrent()
        assertThat(a.distanceTo(controller.ui.value.currentPosition!!)).isWithin(0.2).of(3.0)

        // Releasing joystick decays smoothly to rest and restores base reportIntervalMs = 1000ms.
        controller.setJoystick(JoystickVector(0f, 0f))
        advanceTimeBy(5_000); runCurrent()
        assertThat(controller.ui.value.currentSpeedMps).isEqualTo(0.0)
        assertThat(sink.snapshots.last().reportIntervalMs).isEqualTo(1000L)
    }

    @Test fun `live route speed updates immediately and paused joystick ignores stale vectors`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 4.0, jitterEnabled = false))
        controller.startJoystick(a, 4.0); runCurrent()

        controller.setJoystick(JoystickVector.fromRaw(0f, -1f)) // North = 0°
        runCurrent()
        controller.setLiveRouteSpeed(16.0)
        runCurrent()
        assertThat(sink.snapshots.last().speedMps).isWithin(0.1f).of(16f)

        controller.pause(); runCurrent()
        val pausedPos = controller.ui.value.currentPosition!!
        // Touching joystick while paused must be ignored so resume stays stationary.
        controller.setJoystick(JoystickVector.fromRaw(1f, 0f))
        controller.resume(); runCurrent()
        advanceTimeBy(1_000); runCurrent()
        assertThat(controller.ui.value.currentPosition).isEqualTo(pausedPos)
        assertThat(controller.ui.value.currentSpeedMps).isEqualTo(0.0)
    }

    @Test fun `stale DataStore speed emissions do not overwrite newer live speed and reconcile cleanly`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 4.0, sineSpeedCurve = false, jitterEnabled = false))
        controller.startJoystick(a, 4.0); runCurrent()
        controller.setJoystick(JoystickVector.fromRaw(0f, -1f)); runCurrent()

        // Rapid live bumps: 4 -> 8 -> 12 -> 16 m/s.
        controller.setLiveRouteSpeed(8.0)
        controller.setLiveRouteSpeed(12.0)
        controller.setLiveRouteSpeed(16.0)
        runCurrent()
        assertThat(sink.snapshots.last().speedMps).isWithin(0.1f).of(16f)

        // Older DataStore emissions (8.0 and 12.0) arrive from MockGeoApp & HomeViewModel collectors
        // while carrying an unrelated setting change (satellites = 24): speed must stay at 16.0,
        // while the unrelated setting applies immediately.
        advanceTimeBy(100); runCurrent()
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 8.0, satellites = 24, sineSpeedCurve = false, jitterEnabled = false))
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 12.0, satellites = 24, sineSpeedCurve = false, jitterEnabled = false))
        runCurrent()
        assertThat(sink.snapshots.last().speedMps).isWithin(0.1f).of(16f)
        assertThat(sink.snapshots.last().satellites).isEqualTo(24)

        // Matching persisted emission clears the pending target so future external edits apply immediately.
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 16.0, satellites = 24, sineSpeedCurve = false, jitterEnabled = false))
        runCurrent()
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 6.0, satellites = 24, sineSpeedCurve = false, jitterEnabled = false))
        runCurrent()
        assertThat(sink.snapshots.last().speedMps).isWithin(0.1f).of(6f)

        // If a write never echoes, pending target expires cleanly after timeout (2000ms).
        controller.setLiveRouteSpeed(20.0); runCurrent()
        assertThat(sink.snapshots.last().speedMps).isWithin(0.1f).of(20f)
        advanceTimeBy(2_500); runCurrent()
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 5.0, satellites = 24, sineSpeedCurve = false, jitterEnabled = false))
        runCurrent()
        assertThat(sink.snapshots.last().speedMps).isWithin(0.1f).of(5f)
    }

    @Test fun `ping pong route exposes routeReturning on return leg`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, sineSpeedCurve = false, jitterEnabled = false))
        val shortEnd = a.destination(90.0, 20.0)
        controller.startRoute(listOf(a, shortEnd), RouteMode.PING_PONG, 10.0); runCurrent()
        assertThat(controller.ui.value.routeReturning).isFalse()

        advanceTimeBy(1_000); runCurrent() // 10m outbound
        assertThat(controller.ui.value.routeReturning).isFalse()

        advanceTimeBy(2_000); runCurrent() // 30m -> past 20m endpoint, now 10m returning
        assertThat(controller.ui.value.routeReturning).isTrue()

        advanceTimeBy(2_000); runCurrent() // 50m -> back past start, now outbound again
        assertThat(controller.ui.value.routeReturning).isFalse()
    }

    @Test fun `route tick emits progress and position atomically without stale-position frame`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, sineSpeedCurve = false, jitterEnabled = false))
        controller.startRoute(listOf(a, b), RouteMode.ONCE, 10.0); runCurrent()

        val observed = mutableListOf<SimController.SimUiState>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            controller.ui.collect { observed += it }
        }
        observed.clear()

        advanceTimeBy(1_000); runCurrent()
        // Exactly ONE emission per tick: progress and position must advance together, never split across two frames.
        assertThat(observed).hasSize(1)
        assertThat(observed.single().routeProgress).isGreaterThan(0.0)
        assertThat(a.distanceTo(observed.single().currentPosition!!)).isWithin(0.2).of(10.0)

        collectJob.cancel()
    }

    @Test fun `setLiveAltitude preserves pending live speed and onRouteSpeedPersisted releases deduplicated lock`() = runTest {
        val sink = Sink(); val controller = controller(sink)
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 5.0, altitudeM = 10.0, jitterEnabled = false))
        controller.startJoystick(a, 5.0); runCurrent()
        controller.setJoystick(JoystickVector.fromRaw(0f, -1f)); runCurrent()

        // Edit 5.0 -> 10.0 -> 5.0 before DataStore emits: effective speed is 5.0 and altitude change preserves it.
        controller.setLiveRouteSpeed(10.0)
        assertThat(controller.effectiveRouteSpeedMps()).isEqualTo(10.0)
        controller.setLiveAltitude(88.0); runCurrent()
        assertThat(sink.snapshots.last().altitude).isEqualTo(88.0)
        assertThat(sink.snapshots.last().speedMps).isWithin(0.1f).of(10f)

        controller.setLiveRouteSpeed(5.0); runCurrent()
        assertThat(controller.effectiveRouteSpeedMps()).isEqualTo(5.0)
        // DataStore deduplicates writing 5.0 over existing 5.0; settling clears pending lock immediately
        // so a subsequent external DataStore edit (e.g. 12.0) applies without waiting for the 2s timeout.
        controller.onRouteSpeedPersisted(writtenMps = 5.0, currentPersistedMps = 5.0)
        controller.updateSettings(AppSettings(simIntervalMs = 1000L, routeSpeedMps = 12.0, altitudeM = 88.0, jitterEnabled = false))
        runCurrent()
        assertThat(controller.effectiveRouteSpeedMps()).isEqualTo(12.0)
        assertThat(sink.snapshots.last().speedMps).isWithin(0.1f).of(12f)
    }
}
