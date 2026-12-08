package com.mockgeo.app.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.edit
import com.mockgeo.app.MainActivity
import com.mockgeo.app.R
import com.mockgeo.app.sim.SimController
import com.mockgeo.app.sim.SimulationService
import com.mockgeo.core.data.prefs.SettingsRepository
import com.mockgeo.core.model.EngineState
import com.mockgeo.core.model.JoystickVector
import com.mockgeo.core.model.RouteMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Floating joystick & session HUD.
 *
 * Features:
 * - Adaptive dark/light surface matching app theme
 * - One-tap collapse to a compact draggable speed pill
 * - Real-time speed adjustment (- / preset cycle / +) without resetting heading
 * - Cruise / direction lock for hands-free joystick movement
 */
class JoystickOverlayService : Service() {
    private val controller: SimController by inject()
    private val settingsRepo: SettingsRepository by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preferences by lazy { getSharedPreferences("floating_controls", MODE_PRIVATE) }
    private var windowManager: WindowManager? = null
    private var rootContainer: LinearLayout? = null
    private var expandedPanel: LinearLayout? = null
    private var collapsedPill: LinearLayout? = null
    private var collapsedDot: View? = null
    private var collapsedText: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var joystickView: JoystickView? = null
    private var statusView: TextView? = null
    private var speedRow: LinearLayout? = null
    private var speedPresetView: TextView? = null
    private var speedDownButton: TextView? = null
    private var speedUpButton: TextView? = null
    private var lockButton: Button? = null
    private var pauseButton: Button? = null
    private var stopButton: Button? = null
    private var handleView: TextView? = null
    private var minimizeView: TextView? = null
    private var closeView: TextView? = null

    private var attached = false
    private var initialized = false
    private var hasActiveSession = false
    private var collapsed = false
    private var cruiseLocked = false
    private var currentSpeedMps = 1.4
    private val speedReconciler = SpeedReconciler()
    private val speedPersistChannel = Channel<Double>(Channel.CONFLATED)
    private var pendingLayoutListener: View.OnLayoutChangeListener? = null
    private var pendingLayoutFallback: Runnable? = null
    private var edgeSnapAnimator: ValueAnimator? = null
    private var lastCollapsedText: String? = null
    private var themePref = "system"
    private var palette = OverlayPalette.light()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            createChannel()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIF_ID, buildNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIF_ID, buildNotification())
            }
            check(Settings.canDrawOverlays(this)) { "请先在设置中允许显示悬浮窗" }
            palette = resolvePalette()
            createPanel()
            initialized = true
            startSpeedPersister()
            observeSettings()
            observeSession()
        } catch (error: Exception) {
            android.util.Log.e(TAG, "Cannot open floating controls", error)
            showMessage("悬浮控制条未能打开：${error.message ?: "请检查悬浮窗权限"}")
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_CLOSE || !initialized) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Re-invoking start() while collapsed brings the full control panel back immediately.
        if (collapsed) setCollapsed(false)
        return START_NOT_STICKY
    }

    private fun resolvePalette(): OverlayPalette {
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val dark = when (themePref) {
            "dark" -> true
            "light" -> false
            else -> systemDark
        }
        return if (dark) OverlayPalette.dark() else OverlayPalette.light()
    }

    @SuppressLint("RtlHardcoded", "ClickableViewAccessibility")
    private fun createPanel() {
        val manager = getSystemService(WindowManager::class.java)
        windowManager = manager
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        rootContainer = container

        val layout = WindowManager.LayoutParams(
            targetPanelWidthPx(screenBounds().first), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = preferences.getInt("x", dp(16))
            y = preferences.getInt("y", dp(100))
        }
        params = layout

        // ---- Expanded Panel ----
        val expanded = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(12))
            elevation = dp(8).toFloat()
        }
        expandedPanel = expanded

        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        handleView = TextView(this).apply {
            text = "↕  悬浮控制"
            textSize = 13.5f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(40)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            contentDescription = "拖动悬浮控制条"
            setOnTouchListener(DragTouchListener(onTap = null))
        }
        header.addView(handleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        minimizeView = TextView(this).apply {
            text = "—"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            gravity = Gravity.CENTER
            minHeight = dp(40)
            contentDescription = "收起为悬浮胶囊"
            setOnClickListener { setCollapsed(true) }
        }
        header.addView(minimizeView, LinearLayout.LayoutParams(dp(38), LinearLayout.LayoutParams.WRAP_CONTENT))

        closeView = TextView(this).apply {
            text = "×"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 24f)
            gravity = Gravity.CENTER
            minHeight = dp(40)
            contentDescription = "关闭悬浮控制条，保持模拟"
            setOnClickListener { stopSelf() }
        }
        header.addView(closeView, LinearLayout.LayoutParams(dp(38), LinearLayout.LayoutParams.WRAP_CONTENT))
        expanded.addView(header)

        statusView = TextView(this).apply {
            text = "等待模拟启动…"
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(1), 0, dp(6))
        }.also { expanded.addView(it) }

        joystickView = JoystickView(this) { vector ->
            controller.setJoystick(vector)
        }.also {
            expanded.addView(it, LinearLayout.LayoutParams(dp(146), dp(146)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            })
        }

        // ---- Live Speed Bar (- | Preset Speed | +) ----
        val speedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        speedDownButton = compactChip("−") { adjustSpeed(deltaSign = -1) }
        speedPresetView = TextView(this).apply {
            val maxDp = (12f * resources.configuration.fontScale).roundToInt().coerceIn(12, 16)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, maxDp.toFloat())
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = dp(34)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setAutoSizeTextTypeUniformWithConfiguration(9, maxDp, 1, TypedValue.COMPLEX_UNIT_DIP)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            contentDescription = "切换预设速度档位"
            setOnClickListener { cycleSpeedPreset() }
        }
        speedUpButton = compactChip("+") { adjustSpeed(deltaSign = +1) }
        speedContainer.addView(speedDownButton, LinearLayout.LayoutParams(dp(36), LinearLayout.LayoutParams.WRAP_CONTENT))
        speedContainer.addView(speedPresetView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(6)
            marginEnd = dp(6)
        })
        speedContainer.addView(speedUpButton, LinearLayout.LayoutParams(dp(36), LinearLayout.LayoutParams.WRAP_CONTENT))
        speedRow = speedContainer
        expanded.addView(speedContainer)

        // ---- Action Buttons (Lock | Pause | Stop) ----
        val actions = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        lockButton = actionButton("锁定", palette.chipBg) {
            toggleCruiseLock()
        }
        pauseButton = actionButton("暂停", palette.accent) {
            scope.launch {
                try {
                    if (controller.ui.value.paused) SimulationService.resume(this@JoystickOverlayService)
                    else {
                        clearCruiseLock()
                        SimulationService.pause(this@JoystickOverlayService)
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    showMessage("操作失败：${error.message ?: "请返回应用重试"}")
                }
            }
        }
        stopButton = actionButton("停止", palette.danger) {
            clearCruiseLock()
            controller.setJoystick(JoystickVector(0f, 0f))
            scope.launch {
                try {
                    SimulationService.stop(this@JoystickOverlayService)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    showMessage("停止失败：${error.message ?: "请返回应用重试"}")
                }
            }
        }
        actions.addView(lockButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        actions.addView(pauseButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        actions.addView(stopButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        expanded.addView(actions)

        // ---- Collapsed Compact Pill ----
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            elevation = dp(8).toFloat()
            visibility = View.GONE
            contentDescription = "点击展开悬浮控制，拖动可移动位置"
            setOnTouchListener(DragTouchListener(onTap = { setCollapsed(false) }))
        }
        collapsedDot = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        }
        collapsedText = TextView(this).apply {
            text = "悬浮控制"
            textSize = 12.5f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(7), 0, dp(4), 0)
        }
        pill.addView(collapsedDot, LinearLayout.LayoutParams(dp(8), dp(8)))
        pill.addView(collapsedText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        collapsedPill = pill

        container.addView(expanded)
        container.addView(pill)

        applyPalette()
        updateSpeedLabel()
        clampToScreen()
        manager.addView(container, layout)
        attached = true
        container.post { clampToScreen(update = true) }
    }

    private fun compactChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f)
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER
        minHeight = dp(34)
        setPadding(0, dp(4), 0, dp(4))
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onClick()
        }
    }

    private fun actionButtonBackground(color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(12).toFloat()
    }

    private fun actionButton(label: String, color: Int, click: () -> Unit): Button = Button(this).apply {
        val maxDp = (12.5f * resources.configuration.fontScale).roundToInt().coerceIn(13, 17)
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, maxDp.toFloat())
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        minHeight = dp(42)
        minimumHeight = dp(42)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setAutoSizeTextTypeUniformWithConfiguration(9, maxDp, 1, TypedValue.COMPLEX_UNIT_DIP)
        setPadding(dp(6), dp(6), dp(6), dp(6))
        setTextColor(Color.WHITE)
        background = actionButtonBackground(color)
        stateListAnimator = null
        setOnClickListener { click() }
    }

    private fun applyPalette() {
        val p = palette
        expandedPanel?.background = GradientDrawable().apply {
            setColor(p.surface)
            cornerRadius = dp(22).toFloat()
            setStroke(dp(1), p.border)
        }
        collapsedPill?.background = GradientDrawable().apply {
            setColor(p.surface)
            cornerRadius = dp(22).toFloat()
            setStroke(dp(1), p.border)
        }
        handleView?.setTextColor(p.title)
        minimizeView?.setTextColor(p.subtitle)
        closeView?.setTextColor(p.subtitle)
        statusView?.setTextColor(p.subtitle)
        collapsedText?.setTextColor(p.title)
        val chipBg = {
            GradientDrawable().apply {
                setColor(p.chipBg)
                cornerRadius = dp(10).toFloat()
            }
        }
        speedDownButton?.apply { background = chipBg(); setTextColor(p.title) }
        speedUpButton?.apply { background = chipBg(); setTextColor(p.title) }
        speedPresetView?.apply { background = chipBg(); setTextColor(p.accent) }
        joystickView?.applyPalette(p)
        updateLockButtonStyle()
        pauseButton?.background = actionButtonBackground(p.accent)
        stopButton?.background = actionButtonBackground(p.danger)
    }

    private fun cancelEdgeSnap() {
        edgeSnapAnimator?.cancel()
        edgeSnapAnimator = null
    }

    private fun clearPendingLayoutAdjustment() {
        val container = rootContainer
        pendingLayoutListener?.let { container?.removeOnLayoutChangeListener(it) }
        pendingLayoutListener = null
        pendingLayoutFallback?.let { container?.removeCallbacks(it) }
        pendingLayoutFallback = null
    }

    private fun setCollapsed(value: Boolean) {
        if (collapsed == value) return
        val layout = params ?: return
        val container = rootContainer ?: return
        cancelEdgeSnap()
        clearPendingLayoutAdjustment()

        val (screenW, _) = screenBounds()
        val targetPanelWidth = targetPanelWidthPx(screenW)
        val oldWidth = if (collapsed) {
            collapsedPill?.width?.takeIf { it > 0 } ?: dp(116)
        } else {
            expandedPanel?.width?.takeIf { it > 0 } ?: targetPanelWidth
        }
        val oldX = layout.x

        collapsed = value
        expandedPanel?.visibility = if (value) View.GONE else View.VISIBLE
        collapsedPill?.visibility = if (value) View.VISIBLE else View.GONE
        layout.width = if (value) WindowManager.LayoutParams.WRAP_CONTENT else targetPanelWidth

        val estimatedNewWidth = if (value) {
            collapsedPill?.width?.takeIf { it > 0 } ?: dp(116)
        } else {
            targetPanelWidth
        }
        layout.x = OverlayMath.computeAnchoredX(oldX, oldWidth, estimatedNewWidth, screenW)
        clampToScreen(update = true)

        // Wait for the real Choreographer layout traversal so measured bounds are genuine before final edge anchoring.
        val fallback = Runnable {
            clearPendingLayoutAdjustment()
            if (attached) {
                clampToScreen(update = true)
                savePosition()
            }
        }
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View?, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
            ) {
                val actualWidth = right - left
                val actualHeight = bottom - top
                if (actualWidth <= 0 || actualHeight <= 0) return
                clearPendingLayoutAdjustment()
                if (!attached) return
                val (sw, sh) = screenBounds()
                layout.x = OverlayMath.computeAnchoredX(oldX, oldWidth, actualWidth, sw)
                layout.y = layout.y.coerceIn(0, (sh - actualHeight).coerceAtLeast(0))
                pushLayoutUpdate(layout)
                savePosition()
            }
        }
        pendingLayoutListener = listener
        pendingLayoutFallback = fallback
        container.addOnLayoutChangeListener(listener)
        container.postDelayed(fallback, 200L)
        container.requestLayout()
    }

    private fun toggleCruiseLock() {
        if (controller.ui.value.mode != SimController.Mode.JOYSTICK) return
        cruiseLocked = !cruiseLocked
        joystickView?.setLocked(cruiseLocked)
        lockButton?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (!cruiseLocked) {
            joystickView?.release()
        }
        updateLockButtonStyle()
        refreshStatusText(controller.ui.value)
    }

    private fun clearCruiseLock() {
        if (!cruiseLocked) return
        cruiseLocked = false
        joystickView?.setLocked(false)
        updateLockButtonStyle()
    }

    private fun updateLockButtonStyle() {
        val btn = lockButton ?: return
        if (cruiseLocked) {
            btn.text = "巡航中"
            btn.setTextColor(Color.WHITE)
            btn.background = actionButtonBackground(palette.cruise)
        } else {
            btn.text = "锁定"
            btn.setTextColor(palette.title)
            btn.background = actionButtonBackground(palette.chipBg)
        }
    }

    private fun adjustSpeed(deltaSign: Int) {
        val nextKmh = OverlayMath.adjustSpeedKmh(currentSpeedMps * 3.6, deltaSign)
        persistSpeed(nextKmh / 3.6)
    }

    private fun cycleSpeedPreset() {
        val currentKmh = currentSpeedMps * 3.6
        val next = SPEED_PRESETS.firstOrNull { it.second > currentKmh + 0.6 } ?: SPEED_PRESETS.first()
        speedPresetView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        persistSpeed(next.second / 3.6)
    }

    private fun startSpeedPersister() {
        scope.launch {
            for (mps in speedPersistChannel) {
                runCatching {
                    settingsRepo.setRouteSpeed(mps)
                    val persisted = settingsRepo.settings.first().routeSpeedMps
                    speedReconciler.onWriteSettled(mps, persisted)
                    controller.onRouteSpeedPersisted(mps, persisted)
                }
            }
        }
    }

    private fun persistSpeed(mps: Double) {
        val clamped = mps.coerceIn(0.1, 30.0)
        val changed = speedReconciler.recordLocalEdit(clamped, currentSpeedMps, SystemClock.elapsedRealtime())
        currentSpeedMps = clamped
        updateSpeedLabel()
        if (!changed) return
        controller.setLiveRouteSpeed(clamped)
        speedPersistChannel.trySend(clamped)
    }

    private fun updateSpeedLabel() {
        val kmh = currentSpeedMps * 3.6
        val label = when {
            kmh <= 6.5 -> "步行"
            kmh <= 13.0 -> "跑步"
            kmh <= 25.0 -> "骑行"
            else -> "驾车"
        }
        speedPresetView?.text = String.format(Locale.ROOT, "%s · %s", label, OverlayMath.formatSpeedKmh(kmh))
    }

    private fun observeSettings() {
        scope.launch {
            settingsRepo.settings.collect { prefs ->
                speedReconciler.onPersistedSpeed(prefs.routeSpeedMps, SystemClock.elapsedRealtime())?.let { accepted ->
                    currentSpeedMps = accepted
                    updateSpeedLabel()
                }
                if (themePref != prefs.theme) {
                    themePref = prefs.theme
                    palette = resolvePalette()
                    applyPalette()
                }
            }
        }
    }

    private fun observeSession() {
        scope.launch {
            controller.ui.collect { ui ->
                val running = ui.engineState is EngineState.Running
                if (running || ui.engineState is EngineState.Starting || ui.engineState is EngineState.Stopping) {
                    hasActiveSession = true
                }
                when (val state = ui.engineState) {
                    EngineState.Idle -> if (hasActiveSession) { stopSelf(); return@collect }
                    is EngineState.Failed -> {
                        showMessage("模拟已结束：${state.detail ?: "请查看应用诊断"}")
                        stopSelf()
                        return@collect
                    }
                    else -> Unit
                }
                val isJoystick = ui.mode == SimController.Mode.JOYSTICK
                val isFixed = ui.mode == SimController.Mode.FIXED
                pauseButton?.visibility = if (isFixed) View.GONE else View.VISIBLE
                pauseButton?.text = if (ui.paused) "继续" else "暂停"
                pauseButton?.isEnabled = running
                stopButton?.isEnabled = running
                lockButton?.visibility = if (isJoystick) View.VISIBLE else View.GONE
                lockButton?.isEnabled = isJoystick && running && !ui.paused
                speedRow?.visibility = if (isFixed) View.GONE else View.VISIBLE

                val visibility = if (isJoystick) View.VISIBLE else View.GONE
                if (joystickView?.visibility != visibility) {
                    joystickView?.visibility = visibility
                    rootContainer?.post { clampToScreen(update = true) }
                }
                joystickView?.isEnabled = isJoystick && running && !ui.paused
                if (!running || ui.paused || !isJoystick) {
                    clearCruiseLock()
                    joystickView?.release()
                }
                refreshStatusText(ui)
            }
        }
        // start() can precede the simulation service's initial Idle emission.
        scope.launch {
            delay(8_000)
            if (!hasActiveSession && controller.ui.value.engineState == EngineState.Idle) {
                showMessage("请先开始位置模拟")
                stopSelf()
            }
        }
    }

    private fun refreshStatusText(ui: SimController.SimUiState) {
        val routeArrived = ui.engineState is EngineState.Running &&
            ui.mode == SimController.Mode.ROUTE &&
            ui.routeMode == RouteMode.ONCE &&
            !ui.paused &&
            ui.routeProgress >= 0.9999 &&
            ui.currentSpeedMps <= 0.01
        val statusText = when (ui.engineState) {
            is EngineState.Starting -> "正在启动…"
            is EngineState.Stopping -> "正在停止…"
            is EngineState.Running -> {
                val mode = when (ui.mode) {
                    SimController.Mode.FIXED -> "定点"
                    SimController.Mode.ROUTE -> ui.routeName?.take(8) ?: "路线"
                    SimController.Mode.JOYSTICK -> if (cruiseLocked) "巡航" else "摇杆"
                }
                when {
                    ui.paused -> "$mode · 已暂停"
                    ui.mode == SimController.Mode.FIXED -> ui.currentPosition?.let {
                        String.format(Locale.ROOT, "定点 · %.4f, %.4f", it.lat, it.lng)
                    } ?: "定点模拟中"
                    routeArrived -> "$mode · 已到达终点"
                    ui.mode == SimController.Mode.JOYSTICK && cruiseLocked && ui.currentSpeedMps < 0.05 ->
                        "巡航待命 · 推动摇杆保持方向"
                    ui.mode == SimController.Mode.JOYSTICK && ui.currentSpeedMps >= 0.05 -> {
                        val heading = (((ui.currentBearingDeg % 360f) + 360f) % 360f).roundToInt() % 360
                        String.format(Locale.ROOT, "%s · %s %d° · %.1f km/h",
                            mode, compassLabel(ui.currentBearingDeg), heading, ui.currentSpeedMps * 3.6)
                    }
                    ui.mode == SimController.Mode.ROUTE -> {
                        val legTag = if (ui.routeMode == RouteMode.PING_PONG) {
                            if (ui.routeReturning) "返程 " else "去程 "
                        } else ""
                        String.format(Locale.ROOT, "%s · %s%d%% · %.1f km/h",
                            mode, legTag, (ui.routeProgress * 100).toInt().coerceIn(0, 100), ui.currentSpeedMps * 3.6)
                    }
                    else -> String.format(Locale.ROOT, "%s · 待命", mode)
                }
            }
            else -> "等待模拟启动…"
        }
        statusView?.text = statusText

        val dotColor = when {
            ui.engineState !is EngineState.Running -> palette.subtitle
            ui.paused -> palette.cruise
            cruiseLocked -> palette.cruise
            else -> palette.accent
        }
        (collapsedDot?.background as? GradientDrawable)?.setColor(dotColor)
        val nextCollapsedText = when {
            ui.engineState !is EngineState.Running -> "模拟中…"
            ui.paused -> "已暂停"
            ui.mode == SimController.Mode.FIXED -> "定点中"
            routeArrived -> "已到达"
            ui.mode == SimController.Mode.ROUTE ->
                if (ui.currentSpeedMps > 0.05) String.format(Locale.ROOT, "%d%% · %.1f",
                    (ui.routeProgress * 100).toInt().coerceIn(0, 100), ui.currentSpeedMps * 3.6)
                else "路线"
            cruiseLocked -> String.format(Locale.ROOT, "巡航 %.1f", ui.currentSpeedMps * 3.6)
            ui.currentSpeedMps > 0.05 -> OverlayMath.formatSpeedKmh(ui.currentSpeedMps * 3.6)
            else -> "摇杆"
        }
        if (nextCollapsedText != lastCollapsedText) {
            lastCollapsedText = nextCollapsedText
            val oldWidth = collapsedPill?.width ?: 0
            val layout = params
            collapsedText?.text = nextCollapsedText
            if (collapsed && attached && layout != null && oldWidth > 0 && pendingLayoutListener == null && edgeSnapAnimator == null) {
                val oldX = layout.x
                val (sw, _) = screenBounds()
                if (oldX + oldWidth / 2 >= sw / 2) {
                    collapsedPill?.post {
                        val newWidth = collapsedPill?.width?.takeIf { it > 0 } ?: return@post
                        if (attached && collapsed && newWidth != oldWidth && edgeSnapAnimator == null) {
                            val (curSw, _) = screenBounds()
                            layout.x = OverlayMath.computeAnchoredX(oldX, oldWidth, newWidth, curSw)
                            pushLayoutUpdate(layout)
                        }
                    }
                }
            }
        }
    }

    private fun compassLabel(deg: Float): String {
        val norm = ((deg % 360f) + 360f) % 360f
        val labels = arrayOf("北", "东北", "东", "东南", "南", "西南", "西", "西北")
        return labels[((norm + 22.5f) / 45f).toInt() % 8]
    }

    private inner class DragTouchListener(private val onTap: (() -> Unit)?) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(this@JoystickOverlayService).scaledTouchSlop
        private var startX = 0f
        private var startY = 0f
        private var panelX = 0
        private var panelY = 0
        private var moved = false
        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val layout = params ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelEdgeSnap()
                    clearPendingLayoutAdjustment()
                    startX = event.rawX; startY = event.rawY
                    panelX = layout.x; panelY = layout.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (!moved && hypot(dx, dy) > slop) moved = true
                    if (moved) {
                        layout.x = panelX + dx.toInt()
                        layout.y = panelY + dy.toInt()
                        clampToScreen(update = true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        if (collapsed) snapCollapsedPillToEdge() else savePosition()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        onTap?.invoke()
                        view.performClick()
                    }
                }
            }
            return true
        }
    }

    private fun snapCollapsedPillToEdge() {
        val layout = params ?: return
        if (!attached || !collapsed) {
            savePosition()
            return
        }
        val (screenW, _) = screenBounds()
        val pillWidth = collapsedPill?.width?.takeIf { it > 0 } ?: dp(116)
        val targetX = OverlayMath.computeEdgeSnapTargetX(layout.x, pillWidth, screenW, dp(8))
        val startX = layout.x
        if (abs(targetX - startX) <= 2) {
            layout.x = targetX
            pushLayoutUpdate(layout)
            savePosition()
            return
        }
        cancelEdgeSnap()
        val anim = ValueAnimator.ofInt(startX, targetX).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                if (!attached || !collapsed) {
                    va.cancel()
                    return@addUpdateListener
                }
                layout.x = va.animatedValue as Int
                pushLayoutUpdate(layout)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (edgeSnapAnimator === animation) edgeSnapAnimator = null
                    if (attached) savePosition()
                }
            })
        }
        edgeSnapAnimator = anim
        anim.start()
    }

    private fun screenBounds(): Pair<Int, Int> {
        val manager = windowManager ?: return 1080 to 1920
        return if (Build.VERSION.SDK_INT >= 30) {
            val metrics = manager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
            (metrics.bounds.width() - insets.left - insets.right) to
                (metrics.bounds.height() - insets.top - insets.bottom)
        } else {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            manager.defaultDisplay.getMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun pushLayoutUpdate(layout: WindowManager.LayoutParams) {
        val manager = windowManager ?: return
        if (!attached) return
        try {
            manager.updateViewLayout(rootContainer, layout)
        } catch (error: Exception) {
            showMessage("悬浮窗已关闭：${error.message ?: "窗口不可用"}")
            stopSelf()
        }
    }

    private fun clampToScreen(update: Boolean = false) {
        val layout = params ?: return
        val (width, height) = screenBounds()
        val measuredWidth = if (collapsed) {
            collapsedPill?.width?.takeIf { it > 0 } ?: dp(116)
        } else {
            layout.width = targetPanelWidthPx(width)
            layout.width
        }
        val panelHeight = if (collapsed) {
            collapsedPill?.height?.takeIf { it > 0 } ?: dp(40)
        } else {
            expandedPanel?.height?.takeIf { it > 0 } ?: dp(310)
        }
        layout.x = layout.x.coerceIn(0, (width - measuredWidth).coerceAtLeast(0))
        layout.y = layout.y.coerceIn(0, (height - panelHeight).coerceAtLeast(0))
        if (update && attached) pushLayoutUpdate(layout)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        cancelEdgeSnap()
        clearPendingLayoutAdjustment()
        palette = resolvePalette()
        applyPalette()
        rootContainer?.post { clampToScreen(update = true); savePosition() }
    }

    private fun savePosition() {
        params?.let {
            preferences.edit {
                putInt("x", it.x)
                putInt("y", it.y)
            }
        }
    }

    override fun onDestroy() {
        cancelEdgeSnap()
        clearPendingLayoutAdjustment()
        savePosition()
        speedPersistChannel.close()
        cruiseLocked = false
        controller.setJoystick(JoystickVector(0f, 0f))
        scope.cancel()
        if (attached) rootContainer?.let { runCatching { windowManager?.removeView(it) } }
        attached = false
        rootContainer = null
        expandedPanel = null
        collapsedPill = null
        joystickView = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "悬浮控制", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun buildNotification(): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val stopIntent = PendingIntent.getService(
            this, 102,
            Intent(this, SimulationService::class.java).setAction(SimulationService.ACTION_STOP), flags,
        )
        val closeIntent = PendingIntent.getService(
            this, 103,
            Intent(this, JoystickOverlayService::class.java).setAction(ACTION_CLOSE), flags,
        )
        val openIntent = PendingIntent.getActivity(this, 104, Intent(this, MainActivity::class.java), flags)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mockgeo)
            .setContentTitle("悬浮控制已开启")
            .setContentText("支持收起胶囊、实时调速与方向锁定")
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "停止模拟", stopIntent).build())
            .addAction(Notification.Action.Builder(null, "关闭面板", closeIntent).build())
            .setOngoing(true)
            .build()
    }

    private fun targetPanelWidthPx(screenWidth: Int): Int {
        val extraScale = (resources.configuration.fontScale - 1.2f).coerceIn(0f, 0.6f)
        val widthDp = (PANEL_WIDTH_DP + (extraScale * 40f)).roundToInt()
        return minOf(dp(widthDp), (screenWidth - dp(16)).coerceAtLeast(dp(200)))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun showMessage(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private data class OverlayPalette(
        val surface: Int,
        val border: Int,
        val title: Int,
        val subtitle: Int,
        val chipBg: Int,
        val accent: Int,
        val cruise: Int,
        val danger: Int,
        val ringBg: Int,
        val ringGuide: Int,
        val vectorLine: Int,
    ) {
        companion object {
            fun light() = OverlayPalette(
                surface = Color.argb(245, 248, 251, 255),
                border = Color.rgb(214, 224, 238),
                title = Color.rgb(24, 34, 55),
                subtitle = Color.rgb(92, 108, 132),
                chipBg = Color.rgb(234, 241, 255),
                accent = Color.rgb(37, 99, 235),
                cruise = Color.rgb(11, 130, 119),
                danger = Color.rgb(185, 52, 60),
                ringBg = Color.rgb(232, 240, 252),
                ringGuide = Color.rgb(182, 200, 226),
                vectorLine = Color.argb(140, 37, 99, 235),
            )

            fun dark() = OverlayPalette(
                surface = Color.argb(242, 19, 28, 44),
                border = Color.rgb(44, 59, 84),
                title = Color.rgb(232, 240, 252),
                subtitle = Color.rgb(154, 171, 196),
                chipBg = Color.rgb(31, 45, 68),
                accent = Color.rgb(96, 152, 255),
                cruise = Color.rgb(45, 190, 174),
                danger = Color.rgb(210, 74, 82),
                ringBg = Color.rgb(28, 41, 63),
                ringGuide = Color.rgb(66, 86, 118),
                vectorLine = Color.argb(160, 112, 213, 200),
            )
        }
    }

    private class JoystickView(context: Context, private val onVector: (JoystickVector) -> Unit) : View(context) {
        private var palette = OverlayPalette.light()
        private var locked = false
        private val density = resources.displayMetrics.density
        private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
        }
        private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val vectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 3f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val knobHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val knobCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val compassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 10f * density
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        private var knobX = 0f
        private var knobY = 0f
        private var engaged = false
        private var returnAnimator: ValueAnimator? = null

        init {
            contentDescription = "方向摇杆，上方为北；松开后停止移动，锁定巡航后可松手持续前进"
            applyPalette(palette)
        }

        private fun outerRadius(): Float = minOf(width, height) / 2f * 0.9f
        private fun travelRadius(): Float = outerRadius() * 0.66f

        fun applyPalette(p: OverlayPalette) {
            palette = p
            basePaint.color = p.ringBg
            guidePaint.color = p.ringGuide
            compassPaint.color = p.subtitle
            vectorPaint.color = if (locked) p.cruise else p.vectorLine
            ringStrokePaint.color = if (locked) p.cruise else p.ringGuide
            knobPaint.color = if (locked) p.cruise else p.accent
            knobHaloPaint.color = if (locked) p.cruise else p.accent
            invalidate()
        }

        fun setLocked(value: Boolean) {
            locked = value
            applyPalette(palette)
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val radius = outerRadius()
            val travel = travelRadius()
            canvas.drawCircle(cx, cy, radius, basePaint)
            ringStrokePaint.strokeWidth = (if (locked) 2.2f else 1.2f) * density
            canvas.drawCircle(cx, cy, radius, ringStrokePaint)
            canvas.drawCircle(cx, cy, radius * 0.48f, guidePaint)
            canvas.drawLine(cx - radius * .68f, cy, cx + radius * .68f, cy, guidePaint)
            canvas.drawLine(cx, cy - radius * .68f, cx, cy + radius * .68f, guidePaint)

            val ascent = compassPaint.ascent()
            val descent = compassPaint.descent()
            val textOffset = -(ascent + descent) / 2f
            canvas.drawText("N", cx, cy - radius * .77f + textOffset, compassPaint)
            canvas.drawText("S", cx, cy + radius * .77f + textOffset, compassPaint)
            canvas.drawText("W", cx - radius * .77f, cy + textOffset, compassPaint)
            canvas.drawText("E", cx + radius * .77f, cy + textOffset, compassPaint)

            val kx = cx + knobX * travel
            val ky = cy + knobY * travel
            val active = hypot(knobX, knobY) > 0.08f && returnAnimator == null
            if (active && isEnabled) {
                canvas.drawLine(cx, cy, kx, ky, vectorPaint)
                knobHaloPaint.alpha = if (locked) 70 else 45
                canvas.drawCircle(kx, ky, radius * .36f, knobHaloPaint)
            }
            knobPaint.alpha = if (isEnabled) 255 else 100
            canvas.drawCircle(kx, ky, radius * .26f, knobPaint)
            knobCorePaint.alpha = if (isEnabled) 220 else 90
            canvas.drawCircle(kx, ky, radius * .08f, knobCorePaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!isEnabled) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    cancelReturnAnimation()
                    val travel = travelRadius()
                    if (travel <= 0f) return true
                    val rawX = (event.x - width / 2f) / travel
                    val rawY = (event.y - height / 2f) / travel
                    val magnitude = kotlin.math.sqrt(rawX * rawX + rawY * rawY).coerceAtLeast(1f)
                    val nx = rawX / magnitude
                    val ny = rawY / magnitude
                    if (!engaged && hypot(nx, ny) >= 0.12f) {
                        engaged = true
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    updateKnob(nx, ny)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasEngaged = engaged
                    engaged = false
                    if (!locked) {
                        if (wasEngaged) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        release(animate = true)
                    } else if (hypot(knobX, knobY) < 0.1f) {
                        // Tapping dead center in locked mode stops cruising cleanly.
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        release(animate = true)
                    } else {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                }
                else -> return super.onTouchEvent(event)
            }
            return true
        }

        override fun onDetachedFromWindow() {
            cancelReturnAnimation()
            super.onDetachedFromWindow()
        }

        override fun performClick(): Boolean = super.performClick()

        private fun cancelReturnAnimation() {
            returnAnimator?.cancel()
            returnAnimator = null
        }

        fun release(animate: Boolean = false) {
            engaged = false
            cancelReturnAnimation()
            val startX = knobX
            val startY = knobY
            if (startX == 0f && startY == 0f) return
            // Immediately emit zero vector so movement stops without animation lag.
            onVector(JoystickVector(0f, 0f))
            if (!animate || !isAttachedToWindow) {
                knobX = 0f
                knobY = 0f
                invalidate()
                return
            }
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 160L
                interpolator = OvershootInterpolator(1.2f)
                addUpdateListener { va ->
                    val t = va.animatedValue as Float
                    knobX = startX * (1f - t)
                    knobY = startY * (1f - t)
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (returnAnimator === animation) {
                            returnAnimator = null
                            knobX = 0f
                            knobY = 0f
                            invalidate()
                        }
                    }
                })
            }
            returnAnimator = anim
            anim.start()
        }

        private fun updateKnob(dx: Float, dy: Float) {
            knobX = dx
            knobY = dy
            onVector(JoystickVector.fromRaw(dx, dy))
            invalidate()
        }
    }

    companion object {
        private const val TAG = "JoystickOverlay"
        private const val CHANNEL_ID = "joystick_overlay"
        private const val NOTIF_ID = 101
        private const val PANEL_WIDTH_DP = 252
        private const val ACTION_CLOSE = "com.mockgeo.action.CLOSE_OVERLAY"
        private val SPEED_PRESETS = listOf(
            "步行" to 5.0,
            "跑步" to 10.0,
            "骑行" to 18.0,
            "驾车" to 45.0,
        )

        fun start(ctx: Context) {
            if (!Settings.canDrawOverlays(ctx)) {
                Toast.makeText(ctx, "请在设置中授予悬浮窗权限", Toast.LENGTH_LONG).show()
                return
            }
            try {
                ctx.startForegroundService(Intent(ctx, JoystickOverlayService::class.java))
            } catch (error: Exception) {
                android.util.Log.e(TAG, "Foreground service launch failed", error)
                Toast.makeText(ctx, "悬浮控制条启动失败：${error.message}", Toast.LENGTH_LONG).show()
            }
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, JoystickOverlayService::class.java)) }
    }
}
