package com.mockgeo.core.engine

import com.google.common.truth.Truth.assertThat
import com.mockgeo.core.model.ControlPlane
import com.mockgeo.core.model.EngineState
import com.mockgeo.core.model.LatLng
import com.mockgeo.core.model.SimConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class XposedEngineTest {

    private class FakeClock(
        var nowMs: Long = 1_000L,
        private val wallBaseMs: Long = 1_700_000_000_000L,
    ) : Clock {
        override fun currentTimeMillis(): Long = wallBaseMs + nowMs
        override fun elapsedRealtime(): Long = nowMs
        override fun elapsedRealtimeNanos(): Long = nowMs * 1_000_000L
    }

    private fun statusFor(
        clock: FakeClock,
        enabled: Boolean,
        rev: Long,
        lat: Double = 39.9042,
        lng: Double = 116.4074,
    ) = XposedEngine.ModuleStatus(
        enabled = enabled,
        revision = rev,
        lat = lat,
        lng = lng,
        hooksInstalled = true,
        uptimeMs = clock.elapsedRealtime(),
        updatedAt = clock.currentTimeMillis(),
        moduleVersion = "0.3.17",
        backend = "xposed",
        processId = 1000,
    )

    private fun TestScope.createEngine(
        clock: FakeClock,
        log: RingSimLogger,
        capturedPayloads: MutableList<Pair<String, Map<String, Any>>>,
        failAttemptsRemaining: () -> Int = { 0 },
        onAttemptFailed: () -> Unit = {},
    ): XposedEngine {
        var latestStatus: XposedEngine.ModuleStatus? = null
        return XposedEngine(
            context = null,
            clock = clock,
            scope = backgroundScope,
            log = log,
            commandTransport = { cmd, payload ->
                capturedPayloads += cmd to payload
                if (failAttemptsRemaining() > 0) {
                    onAttemptFailed()
                    throw IllegalStateException("transient ipc error")
                }
                val enabled = payload[ControlPlane.KEY_ENABLED] as? Boolean ?: false
                val rev = payload[ControlPlane.KEY_REVISION] as? Long ?: 0L
                val lat = payload[ControlPlane.KEY_LAT] as? Double ?: 0.0
                val lng = payload[ControlPlane.KEY_LNG] as? Double ?: 0.0
                statusFor(clock, enabled, rev, lat, lng).also { latestStatus = it }
            },
            statusReader = { latestStatus?.copy(updatedAt = clock.currentTimeMillis()) },
        )
    }

    @Test
    fun `start and update pack reportIntervalMs and all SimConfig fields`() = runTest {
        val clock = FakeClock(10_000L)
        val log = RingSimLogger()
        val captured = mutableListOf<Pair<String, Map<String, Any>>>()
        val engine = createEngine(clock, log, captured)

        val initialCfg = SimConfig(
            position = LatLng(39.9042, 116.4074),
            altitude = 48.5,
            speedMps = 4.2f,
            bearingDeg = 135f,
            accuracyM = 3.5f,
            satellites = 18,
            jitterEnabled = true,
            jitterMeters = 2.5,
            reportIntervalMs = 250L,
            reportMock = false,
            stepCadenceSpm = 140,
        )
        assertThat(engine.start(initialCfg).isSuccess).isTrue()
        assertThat(engine.state().value).isInstanceOf(EngineState.Running::class.java)

        val (startCmd, startPayload) = captured.last()
        assertThat(startCmd).isEqualTo(ControlPlane.CMD_SET)
        assertThat(startPayload[ControlPlane.KEY_ENABLED]).isEqualTo(true)
        assertThat(startPayload[ControlPlane.KEY_LAT]).isEqualTo(39.9042)
        assertThat(startPayload[ControlPlane.KEY_LNG]).isEqualTo(116.4074)
        assertThat(startPayload[ControlPlane.KEY_ALT]).isEqualTo(48.5)
        assertThat(startPayload[ControlPlane.KEY_SPEED]).isEqualTo(4.2f)
        assertThat(startPayload[ControlPlane.KEY_BEARING]).isEqualTo(135f)
        assertThat(startPayload[ControlPlane.KEY_ACCURACY]).isEqualTo(3.5f)
        assertThat(startPayload[ControlPlane.KEY_SATellites]).isEqualTo(18)
        assertThat(startPayload[ControlPlane.KEY_JITTER_ENABLED]).isEqualTo(true)
        assertThat(startPayload[ControlPlane.KEY_JITTER_METERS]).isEqualTo(2.5)
        assertThat(startPayload[ControlPlane.KEY_REPORT_INTERVAL_MS]).isEqualTo(250L)
        assertThat(startPayload[ControlPlane.KEY_REPORT_MOCK]).isEqualTo(false)
        assertThat(startPayload[ControlPlane.KEY_STEP_CADENCE]).isEqualTo(140)

        // Updating to a slower interval propagates updated reportIntervalMs and monotonic revision.
        val updatedCfg = initialCfg.copy(reportIntervalMs = 1000L, speedMps = 0f)
        assertThat(engine.update(updatedCfg).isSuccess).isTrue()
        val (_, updatePayload) = captured.last()
        assertThat(updatePayload[ControlPlane.KEY_REPORT_INTERVAL_MS]).isEqualTo(1000L)
        assertThat(updatePayload[ControlPlane.KEY_REVISION] as Long)
            .isGreaterThan(startPayload[ControlPlane.KEY_REVISION] as Long)

        assertThat(engine.stop().isSuccess).isTrue()
        assertThat(captured.last().second[ControlPlane.KEY_ENABLED]).isEqualTo(false)
    }

    @Test
    fun `publish info logs throttle for 30s but log immediately on state flip and retries`() = runTest {
        val clock = FakeClock(0L)
        val log = RingSimLogger()
        val captured = mutableListOf<Pair<String, Map<String, Any>>>()
        var failuresLeft = 0
        val engine = createEngine(
            clock = clock,
            log = log,
            capturedPayloads = captured,
            failAttemptsRemaining = { failuresLeft },
            onAttemptFailed = { failuresLeft-- },
        )

        val cfg = SimConfig(position = LatLng(39.9, 116.4), reportIntervalMs = 250L)

        // 1. Initial start at t=0 logs immediately because lastLoggedEnabled starts null != true.
        assertThat(engine.start(cfg).isSuccess).isTrue()
        fun publishInfoLogs() = log.recent().filter { it.level == SimLogger.INFO && it.message.startsWith("published ") }
        assertThat(publishInfoLogs()).hasSize(1)

        // 2. Rapid streaming updates within 30s produce zero extra INFO publish logs.
        for (t in listOf(250L, 1_000L, 15_000L, 29_999L)) {
            clock.nowMs = t
            assertThat(engine.update(cfg.copy(position = LatLng(39.9 + t * 1e-7, 116.4))).isSuccess).isTrue()
        }
        assertThat(publishInfoLogs()).hasSize(1)

        // 3. Crossing 30,000ms emits one throttled INFO log.
        clock.nowMs = 30_000L
        assertThat(engine.update(cfg).isSuccess).isTrue()
        assertThat(publishInfoLogs()).hasSize(2)

        // 4. Subsequent update within the next 30s stays suppressed.
        clock.nowMs = 40_000L
        assertThat(engine.update(cfg).isSuccess).isTrue()
        assertThat(publishInfoLogs()).hasSize(2)

        // 5. A retried publish (attempt > 0) logs immediately even within 30s.
        clock.nowMs = 41_000L
        failuresLeft = 1
        assertThat(engine.update(cfg).isSuccess).isTrue()
        assertThat(publishInfoLogs()).hasSize(3)
        assertThat(publishInfoLogs().last().message).contains("attempt=1")

        // 6. Stop flips enabled true -> false and logs immediately even within 30s.
        clock.nowMs = 42_000L
        assertThat(engine.stop().isSuccess).isTrue()
        assertThat(publishInfoLogs()).hasSize(4)
        assertThat(publishInfoLogs().last().message).contains("enabled=false")
    }
}
