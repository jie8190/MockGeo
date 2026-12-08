package com.mockgeo.app.sim

import com.mockgeo.core.data.prefs.AppSettings
import com.mockgeo.core.engine.Clock
import com.mockgeo.core.engine.SimLogger
import com.mockgeo.core.engine.SimulationSession
import com.mockgeo.core.model.*
import com.mockgeo.core.route.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/** Owns movement and serializes mode changes. Pausing keeps a stationary mock fix alive. */
class SimController(
    private val session: SimulationSession,
    private val clock: Clock,
    private val log: SimLogger,
    private val scope: CoroutineScope,
) {
    enum class Mode { FIXED, ROUTE, JOYSTICK }
    data class SimUiState(
        val engineState: EngineState = EngineState.Idle,
        val mode: Mode = Mode.FIXED,
        val currentPosition: LatLng? = null,
        val routeProgress: Double = 0.0,
        val currentSpeedMps: Double = 0.0,
        val currentBearingDeg: Float = 0f,
        val joystickActive: Boolean = false,
        val paused: Boolean = false,
        val routeDistanceM: Double = 0.0,
        val routePoints: List<LatLng> = emptyList(),
        val routeMode: RouteMode = RouteMode.ONCE,
        val routeName: String? = null,
        val completedLaps: Long = 0,
        val routeReturning: Boolean = false,
    )
    private val _ui = MutableStateFlow(SimUiState())
    val ui: StateFlow<SimUiState> = _ui
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices: SharedFlow<String> = _notices
    private val commands = Mutex()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private val joystickEngagePending = AtomicBoolean(false)
    private val settingsLock = Any()
    private var pendingLiveSpeedMps: Double? = null
    private var pendingLiveSpeedAtMs: Long = 0L
    @Volatile private var settings = AppSettings()
    @Volatile var joystick = JoystickVector(0f, 0f)
        private set
    private var routeSim: RouteSimulator? = null
    private var routeDetails: List<RoutePoint> = emptyList()
    private var routeDistances = doubleArrayOf()
    private var fixedPosition: LatLng? = null
    private var joystickBasePosition: LatLng? = null
    private var joystickMover: JoystickMover? = null
    private var joystickSpeed = 0.0
    private var jitterWalker: JitterWalker? = null
    private var jitterRadius = -1.0
    private var tickJob: Job? = null

    init {
        scope.launch {
            session.state.collect { state ->
                _ui.update { it.copy(engineState = state,
                    currentSpeedMps = if (state == EngineState.Idle) 0.0 else it.currentSpeedMps,
                    paused = if (state == EngineState.Idle) false else it.paused,
                    joystickActive = if (state == EngineState.Idle) false else it.joystickActive,
                    routeReturning = if (state == EngineState.Idle) false else it.routeReturning) }
            }
        }
    }

    fun updateSettings(value: AppSettings) {
        val changed: Boolean
        synchronized(settingsLock) {
            val previous = settings
            val pending = pendingLiveSpeedMps
            val effective = if (pending != null) {
                val elapsed = clock.elapsedRealtime() - pendingLiveSpeedAtMs
                when {
                    kotlin.math.abs(value.routeSpeedMps - pending) < LIVE_SPEED_EPSILON_MPS -> {
                        pendingLiveSpeedMps = null
                        value
                    }
                    elapsed in 0L until LIVE_SPEED_RECONCILE_TIMEOUT_MS -> {
                        value.copy(routeSpeedMps = pending)
                    }
                    else -> {
                        pendingLiveSpeedMps = null
                        value
                    }
                }
            } else {
                value
            }
            settings = effective
            changed = hasRuntimeParamChange(previous, effective)
        }
        if (session.state.value is EngineState.Running && changed) {
            wakeTick()
        }
    }

    /** 返回当前生效（含待确认实时调速）的移动速度，避免刚调速即启动路线/摇杆读到尚未落盘的旧速度。 */
    fun effectiveRouteSpeedMps(): Double = synchronized(settingsLock) {
        settings.routeSpeedMps
    }

    /** 悬浮窗或参数面板完成速度落盘后，若 DataStore 因值未变化去重未重新 emit，立即释放待确认锁定。 */
    fun onRouteSpeedPersisted(writtenMps: Double, currentPersistedMps: Double) {
        synchronized(settingsLock) {
            val pending = pendingLiveSpeedMps ?: return
            if (kotlin.math.abs(writtenMps - pending) < LIVE_SPEED_EPSILON_MPS &&
                kotlin.math.abs(currentPersistedMps - pending) < LIVE_SPEED_EPSILON_MPS
            ) {
                pendingLiveSpeedMps = null
            }
        }
    }

    /** 仅更新当前运行中的海拔高度（例如瞬移到带自定义海拔的收藏），避免携带旧设置快照覆盖实时速度。 */
    fun setLiveAltitude(altitudeM: Double) {
        val clamped = altitudeM.takeIf { it.isFinite() }?.coerceIn(AppSettings.ALTITUDE_RANGE_M) ?: return
        val changed: Boolean
        synchronized(settingsLock) {
            val previous = settings
            changed = previous.altitudeM != clamped
            if (changed) {
                settings = previous.copy(altitudeM = clamped)
            }
        }
        if (changed && session.state.value is EngineState.Running) {
            wakeTick()
        }
    }

    /** 悬浮窗及参数面板实时交互立即更新移动速度（带待确认目标，避免旧 DataStore 回流倒退覆盖）。 */
    fun setLiveRouteSpeed(speedMps: Double) {
        val clamped = speedMps.takeIf { it.isFinite() }?.coerceIn(AppSettings.ROUTE_SPEED_RANGE_MPS) ?: return
        val changed: Boolean
        synchronized(settingsLock) {
            val previous = settings
            changed = previous.routeSpeedMps != clamped
            if (changed || pendingLiveSpeedMps != null) {
                pendingLiveSpeedMps = clamped
                pendingLiveSpeedAtMs = clock.elapsedRealtime()
            }
            if (changed) {
                settings = previous.copy(routeSpeedMps = clamped)
            }
        }
        if (changed && session.state.value is EngineState.Running) {
            wakeTick()
        }
    }

    private fun hasRuntimeParamChange(a: AppSettings, b: AppSettings): Boolean =
        a.simIntervalMs != b.simIntervalMs ||
            a.gpsAccuracyM != b.gpsAccuracyM ||
            a.altitudeM != b.altitudeM ||
            a.satellites != b.satellites ||
            a.jitterEnabled != b.jitterEnabled ||
            a.jitterMeters != b.jitterMeters ||
            a.networkProviderToo != b.networkProviderToo ||
            a.routeSpeedMps != b.routeSpeedMps ||
            a.stepCadenceSpm != b.stepCadenceSpm ||
            a.sineSpeedCurve != b.sineSpeedCurve ||
            a.compatibilityMode != b.compatibilityMode

    fun reportError(message: String) {
        log.log(0, SimLogger.ERROR, "SimController", message)
        _notices.tryEmit(message)
    }

    fun setJoystick(vector: JoystickVector) {
        if (_ui.value.paused) {
            joystick = JoystickVector(0f, 0f)
            joystickEngagePending.set(false)
            _ui.update { it.copy(joystickActive = false) }
            return
        }
        val wasIdle = joystick.isIdle
        joystick = vector
        if (wasIdle && !vector.isIdle) {
            joystickEngagePending.set(true)
        } else if (vector.isIdle) {
            joystickEngagePending.set(false)
        }
        _ui.update { it.copy(joystickActive = !vector.isIdle && !it.paused) }
        if (wasIdle != vector.isIdle && session.state.value is EngineState.Running && _ui.value.mode == Mode.JOYSTICK) {
            wakeTick()
        }
    }

    private fun wakeTick() {
        wakeSignal.trySend(Unit)
    }

    private suspend fun prepareMode(): Boolean {
        stopTick()
        val state = session.state.value
        if (state is EngineState.Starting || state is EngineState.Stopping) return false
        if (state != EngineState.Idle) session.requestStop()
        if (session.state.value != EngineState.Idle) {
            reportError("上一次模拟尚未停止，请重试停止后再切换模式")
            return false
        }
        joystick = JoystickVector(0f, 0f)
        joystickEngagePending.set(false)
        jitterWalker = null
        jitterRadius = -1.0
        return true
    }

    suspend fun startFixed(pos: LatLng) = commands.withLock {
        if (!prepareMode()) return@withLock SimulationSession.RequestOutcome.REJECTED
        fixedPosition = pos
        joystickBasePosition = null
        routeSim = null
        joystickMover = null
        _ui.update { it.copy(mode = Mode.FIXED, currentPosition = pos, routeProgress = 0.0,
            routeDistanceM = 0.0, routePoints = emptyList(), routeMode = RouteMode.ONCE, routeName = null,
            completedLaps = 0, routeReturning = false, paused = false, currentSpeedMps = 0.0, currentBearingDeg = 0f) }
        start(buildConfig(pos, 0.0, 0f))
    }

    /**
     * 无缝瞬移到新坐标（不停止引擎、不暴露真实定位）。
     * 仅在定点或摇杆模式运行中生效。
     */
    suspend fun teleport(pos: LatLng): Boolean = commands.withLock {
        if (session.state.value !is EngineState.Running) return@withLock false
        val currentMode = _ui.value.mode
        if (currentMode != Mode.FIXED && currentMode != Mode.JOYSTICK) return@withLock false
        stopTick()
        jitterWalker = null
        jitterRadius = -1.0
        when (currentMode) {
            Mode.FIXED -> fixedPosition = pos
            Mode.JOYSTICK -> {
                joystickBasePosition = pos
                joystickEngagePending.set(false)
                joystickMover?.resetVelocity()
            }
            Mode.ROUTE -> return@withLock false
        }
        _ui.update { it.copy(currentPosition = pos, currentSpeedMps = 0.0) }
        tickOnce(0.0)
        onRunning()
        session.state.value is EngineState.Running
    }

    suspend fun startRoute(points: List<LatLng>, mode: RouteMode, speedMps: Double,
                           details: List<RoutePoint> = emptyList(), name: String? = null) = commands.withLock {
        require(points.size >= 2) { "路线至少需要两个点" }
        val total = points.zipWithNext().sumOf { (a, b) -> a.distanceTo(b) }
        require(total > 0.01) { "路线至少需要两个不同的位置" }
        if (!prepareMode()) return@withLock SimulationSession.RequestOutcome.REJECTED
        synchronized(settingsLock) {
            pendingLiveSpeedMps = null
            settings = settings.copy(routeSpeedMps = speedMps)
        }
        routeDetails = details.takeIf { it.size == points.size } ?: emptyList()
        routeDistances = DoubleArray(points.size)
        for (i in 1 until points.size) routeDistances[i] = routeDistances[i - 1] + points[i - 1].distanceTo(points[i])
        val rampMeters = (total * 0.15).coerceIn(5.0, 100.0)
        routeSim = RouteSimulator(points, { progress ->
            val index = segmentIndex(progress)
            val recorded = routeDetails.getOrNull(index + 1)?.speedMps
            val speed = recorded?.takeIf { it.isFinite() && it > 0 }?.coerceAtMost(100.0) ?: settings.routeSpeedMps
            if (settings.sineSpeedCurve) SpeedCurves.sineAt(speed, rampMeters, total, progress)
            else speed
        }, mode)
        fixedPosition = null
        joystickBasePosition = null
        joystickMover = null
        val initialBearing = routeSim?.bearing() ?: 0f
        _ui.update { it.copy(mode = Mode.ROUTE, currentPosition = points.first(), routeProgress = 0.0,
            routeDistanceM = total, routePoints = points, routeMode = mode, routeName = name?.takeIf { n -> n.isNotBlank() },
            completedLaps = 0, routeReturning = false, paused = false, currentSpeedMps = 0.0, currentBearingDeg = initialBearing) }
        start(buildConfig(points.first(), 0.0, initialBearing).copy(altitude = routeDetails.firstOrNull()?.altitude ?: settings.altitudeM))
    }

    suspend fun startJoystick(origin: LatLng, speedMps: Double) = commands.withLock {
        if (!prepareMode()) return@withLock SimulationSession.RequestOutcome.REJECTED
        synchronized(settingsLock) {
            pendingLiveSpeedMps = null
            settings = settings.copy(routeSpeedMps = speedMps)
        }
        joystickSpeed = speedMps
        joystickBasePosition = origin
        joystickMover = JoystickMover(speedMps)
        routeSim = null
        fixedPosition = null
        _ui.update { it.copy(mode = Mode.JOYSTICK, currentPosition = origin, paused = false,
            routeProgress = 0.0, routePoints = emptyList(), routeMode = RouteMode.ONCE, routeName = null,
            completedLaps = 0, routeReturning = false, routeDistanceM = 0.0, currentSpeedMps = 0.0, currentBearingDeg = 0f) }
        start(buildConfig(origin, 0.0, 0f))
    }

    private suspend fun start(cfg: SimConfig): SimulationSession.RequestOutcome {
        val result = session.requestStart(cfg)
        _ui.update { it.copy(engineState = session.state.value) }
        if (session.state.value is EngineState.Running) onRunning()
        return result
    }

    suspend fun pause() = commands.withLock {
        if (session.state.value !is EngineState.Running) return@withLock
        stopTick()
        _ui.update { it.copy(paused = true, currentSpeedMps = 0.0, joystickActive = false) }
        joystick = JoystickVector(0f, 0f)
        joystickEngagePending.set(false)
        joystickMover?.resetVelocity()
        tickOnce(0.0)
        onRunning()
    }

    suspend fun resume() = commands.withLock {
        if (session.state.value !is EngineState.Running) return@withLock
        stopTick()
        _ui.update { it.copy(paused = false) }
        // 恢复时立即推一帧（移动 0 米，更新恢复后的速度与步频参数），避免等待整个间隔周期。
        tickOnce(0.0)
        onRunning()
    }

    suspend fun stop() = commands.withLock {
        stopTick()
        joystick = JoystickVector(0f, 0f)
        joystickEngagePending.set(false)
        joystickBasePosition = null
        _ui.update { it.copy(currentSpeedMps = 0.0, joystickActive = false) }
        var result = session.requestStop()
        repeat(35) {
            if (result == SimulationSession.RequestOutcome.IN_PROGRESS) {
                delay(100)
                result = session.requestStop()
            }
        }
        _ui.update { it.copy(engineState = session.state.value) }
        if (session.state.value is EngineState.Running) reportError("停止尚未确认，正在重试；请留意模拟状态")
        result
    }

    private fun nextTickIntervalMs(): Long {
        val base = settings.simIntervalMs
        val ui = _ui.value
        val activeJoystick = ui.mode == Mode.JOYSTICK && !ui.paused &&
            (!joystick.isIdle || (joystickMover?.currentSpeed() ?: 0.0) > 0.0)
        return if (activeJoystick) base.coerceAtMost(JOYSTICK_ACTIVE_INTERVAL_MS) else base
    }

    @Synchronized fun onRunning() {
        if (tickJob?.isActive == true || session.state.value !is EngineState.Running) return
        // 清理上一段周期残留的唤醒信号
        while (wakeSignal.tryReceive().isSuccess) Unit
        tickJob = scope.launch {
            var last = clock.elapsedRealtime()
            while (isActive && session.state.value is EngineState.Running) {
                val woken = withTimeoutOrNull(nextTickIntervalMs()) {
                    wakeSignal.receive()
                    true
                } ?: false
                val now = clock.elapsedRealtime()
                val dt = ((now - last) / 1000.0).coerceAtLeast(0.0)
                last = now
                if ((dt > 0.0 || woken) && session.state.value is EngineState.Running) {
                    try { tickOnce(dt) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        reportError("位置更新失败：${error.message}")
                        session.requestStop()
                        break
                    }
                }
            }
        }
    }

    private suspend fun stopTick() {
        val job = tickJob
        tickJob = null
        job?.cancelAndJoin()
    }

    private suspend fun tickOnce(dt: Double) {
        val state = session.state.value as? EngineState.Running ?: return
        val ui = _ui.value
        var nextRouteProgress = ui.routeProgress
        var nextCompletedLaps = ui.completedLaps
        var nextRouteReturning = ui.routeReturning
        val cfg = if (ui.paused) {
            buildConfig(ui.currentPosition ?: state.cfg.position, 0.0, state.cfg.bearingDeg).copy(
                altitude = if (ui.mode == Mode.ROUTE) routeAltitude(routeSim?.progress ?: 0.0) else settings.altitudeM)
        } else when (ui.mode) {
            Mode.FIXED -> buildConfig(jitter(fixedPosition ?: return, dt), 0.0, state.cfg.bearingDeg)
            Mode.ROUTE -> {
                val route = routeSim ?: return
                val pos = route.advance(dt)
                nextRouteProgress = (route.progress / route.totalDistance).coerceIn(0.0, 1.0)
                nextCompletedLaps = route.completedLaps
                nextRouteReturning = route.isReturning
                buildConfig(jitter(pos, dt), route.currentSpeed(), route.bearing()).copy(altitude = routeAltitude(route.progress))
            }
            Mode.JOYSTICK -> {
                val mover = joystickMover ?: return
                if (joystickSpeed != settings.routeSpeedMps) {
                    joystickSpeed = settings.routeSpeedMps
                    mover.updateSpeed(joystickSpeed)
                }
                val base = joystickBasePosition ?: ui.currentPosition ?: return
                val freshEngage = joystickEngagePending.getAndSet(false)
                // 从静止空闲刚推摇杆唤醒时，不把过去空闲期 dt 误算成按新速度的瞬移位移。
                val moveDt = if (freshEngage && mover.currentSpeed() == 0.0) 0.0 else dt
                val moved = mover.advance(base, joystick, moveDt)
                joystickBasePosition = moved
                buildConfig(jitter(moved, dt), mover.currentSpeed(), mover.currentBearing())
            }
        }
        session.tick(cfg)
        val updatedState = session.state.value
        if (updatedState is EngineState.Running) {
            _ui.update { it.copy(
                engineState = updatedState,
                currentPosition = cfg.position,
                currentSpeedMps = cfg.speedMps.toDouble(),
                currentBearingDeg = cfg.bearingDeg,
                routeProgress = if (ui.mode == Mode.ROUTE && !ui.paused) nextRouteProgress else it.routeProgress,
                completedLaps = if (ui.mode == Mode.ROUTE && !ui.paused) nextCompletedLaps else it.completedLaps,
                routeReturning = if (ui.mode == Mode.ROUTE && !ui.paused) nextRouteReturning else it.routeReturning,
            ) }
        }
    }

    private fun segmentIndex(progress: Double): Int {
        val found = routeDistances.binarySearch(progress)
        return (if (found >= 0) found else -found - 2).coerceIn(0, (routeDistances.size - 2).coerceAtLeast(0))
    }

    private fun routeAltitude(progress: Double): Double {
        val i = segmentIndex(progress)
        val a = routeDetails.getOrNull(i)?.altitude ?: return settings.altitudeM
        val b = routeDetails.getOrNull(i + 1)?.altitude ?: a
        val length = routeDistances[i + 1] - routeDistances[i]
        val t = if (length > 0) ((progress - routeDistances[i]) / length).coerceIn(0.0, 1.0) else 0.0
        return a + (b - a) * t
    }

    private fun jitter(base: LatLng, dt: Double): LatLng {
        val radius = if (settings.jitterEnabled) settings.jitterMeters else 0.0
        if (radius != jitterRadius) { jitterRadius = radius; jitterWalker = JitterWalker(radius) }
        return jitterWalker?.let { it.apply(base, it.step(dt)) } ?: base
    }

    private fun buildConfig(pos: LatLng, speed: Double, bearing: Float) = SimConfig(
        position = pos, altitude = settings.altitudeM, speedMps = speed.toFloat(), bearingDeg = bearing,
        accuracyM = settings.gpsAccuracyM.toFloat(), satellites = settings.satellites,
        jitterEnabled = settings.jitterEnabled, jitterMeters = settings.jitterMeters,
        networkProviderToo = settings.networkProviderToo,
        reportMock = !settings.compatibilityMode,
        stepCadenceSpm = settings.stepCadenceSpm,
        reportIntervalMs = nextTickIntervalMs().coerceIn(200L, 5000L),
    )
    fun recentLogs(): List<SimLogger.LogLine> = log.recent()

    companion object {
        /** 摇杆主动推动时保持高频响应，避免 1000ms 默认间隔造成明显拖影/滞后。 */
        private const val JOYSTICK_ACTIVE_INTERVAL_MS = 250L
        private const val LIVE_SPEED_RECONCILE_TIMEOUT_MS = 2_000L
        private const val LIVE_SPEED_EPSILON_MPS = 1e-4
    }
}
