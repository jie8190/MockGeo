package com.mockgeo.module

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ListenerPusherTest {

    @BeforeEach
    fun setUp() {
        ListenerPusher.stopAndResetForTest()
    }

    @AfterEach
    fun tearDown() {
        ListenerPusher.stopAndResetForTest()
    }

    private fun config(
        rev: Long = 1L,
        enabled: Boolean = true,
        lat: Double = 39.9042,
        lng: Double = 116.4074,
        speedMps: Float = 0f,
        bearingDeg: Float = 0f,
        intervalMs: Long = 1000L,
    ): ModuleConfig = ModuleConfig.snapshot(0L).with(
        revision = rev,
        enabled = enabled,
        lat = lat,
        lng = lng,
        speedMps = speedMps,
        bearingDeg = bearingDeg,
        reportIntervalMs = intervalMs,
    )

    @Test
    fun `shouldWakeImmediately distinguishes significant changes from watchdog heartbeats`() {
        val base = config(rev = 1, lat = 39.9042, lng = 116.4074, speedMps = 0f, intervalMs = 1000L)

        // Initial start wakes immediately.
        assertThat(ListenerPusher.shouldWakeImmediately(null, base)).isTrue()
        assertThat(ListenerPusher.shouldWakeImmediately(base.with(enabled = false), base)).isTrue()

        // Identical watchdog heartbeat (only revision bumped) does NOT wake.
        assertThat(ListenerPusher.shouldWakeImmediately(base, base.with(revision = 2))).isFalse()

        // Disabled config does NOT request an active push wake.
        assertThat(ListenerPusher.shouldWakeImmediately(base, base.with(revision = 2, enabled = false))).isFalse()

        // Teleport / position change wakes immediately.
        assertThat(ListenerPusher.shouldWakeImmediately(base, base.with(revision = 2, lat = 39.9142))).isTrue()

        // Lowering reportIntervalMs (e.g. joystick engage 1000 -> 250ms) wakes immediately.
        assertThat(ListenerPusher.shouldWakeImmediately(base, base.with(revision = 2, reportIntervalMs = 250L))).isTrue()

        // Starting movement from rest wakes immediately; stopping movement wakes immediately.
        val moving = base.with(revision = 2, speedMps = 4f, bearingDeg = 90f)
        assertThat(ListenerPusher.shouldWakeImmediately(base, moving)).isTrue()
        assertThat(ListenerPusher.shouldWakeImmediately(moving, moving.with(revision = 3, speedMps = 0f))).isTrue()

        // Sharp heading turn while moving wakes immediately; small drift does not.
        assertThat(ListenerPusher.shouldWakeImmediately(moving, moving.with(revision = 3, bearingDeg = 95f))).isFalse()
        assertThat(ListenerPusher.shouldWakeImmediately(moving, moving.with(revision = 3, bearingDeg = 120f))).isTrue()

        // Wrap-around bearing turn across 360° (355° -> 5° = 10° delta) does not falsely wake.
        val northish = moving.with(revision = 4, bearingDeg = 355f)
        assertThat(ListenerPusher.shouldWakeImmediately(northish, northish.with(revision = 5, bearingDeg = 5f))).isFalse()
        assertThat(ListenerPusher.shouldWakeImmediately(northish, northish.with(revision = 5, bearingDeg = 15f))).isTrue()

        // Significant live speed boost in straight motion wakes immediately; tiny drift does not.
        assertThat(ListenerPusher.shouldWakeImmediately(moving, moving.with(revision = 6, speedMps = 4.2f))).isFalse()
        assertThat(ListenerPusher.shouldWakeImmediately(moving, moving.with(revision = 6, speedMps = 12.0f))).isTrue()
    }

    @Test
    fun `delivery budget remaining delay clamps next pusher sleep without busy spinning`() {
        val budget = DeliveryBudget(RequestPolicy(intervalMs = 500L, minDistanceM = 10f), createdAt = 1_000L)
        assertThat(budget.ready(1_000L, null)).isTrue()
        assertThat(budget.nextIntervalDelayMs(1_000L, null)).isNull()

        budget.delivered(1_000L)
        // Teleport at t=1400ms (distance 5000m >= 10m): 100ms left on 500ms interval budget.
        assertThat(budget.ready(1_400L, 5_000f)).isFalse()
        assertThat(budget.nextIntervalDelayMs(1_400L, 5_000f)).isEqualTo(100L)
        assertThat(ListenerPusher.computeNextSleepMs(1_000L, 100L)).isEqualTo(100L)

        // Tiny remaining delay floors to 50ms to prevent busy-spinning.
        assertThat(ListenerPusher.computeNextSleepMs(1_000L, 5L)).isEqualTo(50L)

        // When blocked by minDistanceM (3m < 10m), do not shorten sleep.
        assertThat(budget.nextIntervalDelayMs(1_400L, 3f)).isNull()
        assertThat(ListenerPusher.computeNextSleepMs(1_000L, null)).isEqualTo(1_000L)

        // At t=1500ms budget is ready immediately.
        assertThat(budget.ready(1_500L, 5_000f)).isTrue()
        assertThat(budget.nextIntervalDelayMs(1_500L, 5_000f)).isNull()
    }

    @Test
    fun `sleeping pusher wakes immediately on teleport and joystick engage without waiting 1000ms`() {
        val firstPush = CountDownLatch(1)
        val teleportPush = CountDownLatch(1)
        val joystickPush = CountDownLatch(1)
        val observed = CopyOnWriteArrayList<ModuleConfig>()

        ListenerPusher.pushObserverForTest = { cfg ->
            observed += cfg
            if (cfg.revision == 1L) firstPush.countDown()
            if (cfg.revision == 2L) teleportPush.countDown()
            if (cfg.revision == 3L) joystickPush.countDown()
        }

        val initial = config(rev = 1L, lat = 39.9042, lng = 116.4074, intervalMs = 1000L)
        ModuleConfig.replace(initial)
        ListenerPusher.onConfigChanged(initial)
        assertThat(firstPush.await(1_000L, TimeUnit.MILLISECONDS)).isTrue()

        // Give the pusher thread a moment to enter sleepLock.wait(1000L).
        Thread.sleep(50L)

        // 1. Teleport while sleeping on 1000ms interval -> must wake well below 500ms.
        val t0 = System.nanoTime()
        val teleported = initial.with(revision = 2L, lat = 31.2304, lng = 121.4737)
        ModuleConfig.replace(teleported)
        ListenerPusher.onConfigChanged(teleported)
        assertThat(teleportPush.await(500L, TimeUnit.MILLISECONDS)).isTrue()
        val teleportLatencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertThat(teleportLatencyMs).isLessThan(400L)

        Thread.sleep(50L)

        // 2. Joystick engage (interval 1000 -> 250ms, speed 0 -> 4m/s) -> must wake immediately.
        val t1 = System.nanoTime()
        val joystick = teleported.with(revision = 3L, speedMps = 4f, bearingDeg = 90f, reportIntervalMs = 250L)
        ModuleConfig.replace(joystick)
        ListenerPusher.onConfigChanged(joystick)
        assertThat(joystickPush.await(500L, TimeUnit.MILLISECONDS)).isTrue()
        val joystickLatencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1)
        assertThat(joystickLatencyMs).isLessThan(400L)

        assertThat(observed.map { it.revision }).containsAtLeast(1L, 2L, 3L)
    }
}
