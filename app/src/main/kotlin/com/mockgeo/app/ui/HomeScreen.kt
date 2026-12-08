package com.mockgeo.app.ui

import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.mockgeo.app.BuildConfig
import com.mockgeo.app.sim.SimController
import com.mockgeo.app.ui.map.MapControllerFactory
import com.mockgeo.app.ui.map.RouteMapEdit
import com.mockgeo.app.ui.theme.MockGeoTheme
import com.mockgeo.core.model.CheckResult
import com.mockgeo.core.model.EngineState
import com.mockgeo.core.model.Favorite
import com.mockgeo.core.model.HistorySource
import com.mockgeo.core.model.LatLng
import com.mockgeo.core.model.RouteMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import java.util.Locale

private val CRITICAL_CHECK_ACTIONS = setOf("PERMISSION", "DEV_OPTIONS", "NONE", "USE_XPOSED")

private enum class SimPhase { IDLE, STARTING, RUNNING, STOPPING, FAILED }

private data class SimStructure(
    val phase: SimPhase,
    val mode: SimController.Mode,
    val paused: Boolean,
    val failedState: EngineState.Failed?,
) {
    companion object {
        val INITIAL = SimStructure(SimPhase.IDLE, SimController.Mode.FIXED, paused = false, failedState = null)
    }
}

private data class SimFollowFrame(
    val running: Boolean,
    val position: LatLng?,
)

private data class SimMarkerFrame(
    val running: Boolean,
    val position: LatLng?,
    val bearingDeg: Float?,
    val moving: Boolean,
    val speedMps: Double,
)

private fun SimController.SimUiState.toStructure() = SimStructure(
    phase = when (engineState) {
        EngineState.Idle -> SimPhase.IDLE
        is EngineState.Starting -> SimPhase.STARTING
        is EngineState.Running -> SimPhase.RUNNING
        is EngineState.Stopping -> SimPhase.STOPPING
        is EngineState.Failed -> SimPhase.FAILED
    },
    mode = mode,
    paused = paused,
    failedState = engineState as? EngineState.Failed,
)

internal enum class HomePanel(val title: String) {
    SEARCH("搜索位置"), FAVORITES("我的收藏"), HISTORY("历史记录"),
    ROUTE("路线模拟"), PARAMS("模拟参数"), TOOLS("工具箱"),
}

@Composable
fun HomeScreen(vm: HomeViewModel = koinInject()) {
    val settings by vm.settings.collectAsState()
    val settingsReady by vm.settingsReady.collectAsState()
    MockGeoTheme(theme = settings.theme) {
        if (settingsReady) MapHome(vm)
        else Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MapHome(vm: HomeViewModel) {
    val context = LocalContext.current
    val hostView = LocalView.current
    val simStructure by remember(vm) {
        vm.sim.map { it.toStructure() }.distinctUntilChanged()
    }.collectAsState(initial = SimStructure.INITIAL)
    val activeRoutePoints by remember(vm) {
        vm.sim.map {
            if (it.engineState is EngineState.Running && it.mode == SimController.Mode.ROUTE) it.routePoints
            else emptyList()
        }.distinctUntilChanged()
    }.collectAsState(initial = emptyList())
    val selected by vm.selected.collectAsState()
    val selectedName by vm.selectedName.collectAsState()
    val settings by vm.settings.collectAsState()
    val checks by vm.checks.collectAsState()
    val favorites by vm.favorites.collectAsState()
    val message by vm.message.collectAsState()
    val draft by vm.routeDraft.collectAsState()
    val routeControls by vm.routeControls.collectAsState()
    var panel by rememberSaveable { mutableStateOf<HomePanel?>(null) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var diagnosticsOpen by rememberSaveable { mutableStateOf(false) }
    var coordinatesOpen by rememberSaveable { mutableStateOf(false) }
    var favoriteOpen by rememberSaveable { mutableStateOf(false) }
    var coordinateDialogInitial by remember { mutableStateOf<LatLng?>(null) }
    var favoriteDialogInitial by remember { mutableStateOf<Pair<LatLng?, String?>>(null to null) }
    var editingFavorite by remember { mutableStateOf<Favorite?>(null) }
    var mapOptionsOpen by rememberSaveable { mutableStateOf(false) }
    var amapConsentOpen by rememberSaveable { mutableStateOf(false) }
    var editingRoutePoint by remember { mutableStateOf<Int?>(null) }
    var routeEditing by rememberSaveable { mutableStateOf(false) }
    var follow by rememberSaveable { mutableStateOf(true) }
    var pendingMapSelection by remember { mutableStateOf<LatLng?>(null) }
    var pendingDirectTeleport by remember { mutableStateOf<LatLng?>(null) }
    var teleportCandidate by remember { mutableStateOf<LatLng?>(null) }
    var previousSelected by remember { mutableStateOf(selected) }
    val snackbar = remember { SnackbarHostState() }
    val customAmapKey by com.mockgeo.app.geo.AmapKeyStore.customKeyFlow(context).collectAsState()
    val hasAmapKey = !customAmapKey.isNullOrBlank() || BuildConfig.AMAP_API_KEY.isNotBlank()
    val effectiveProvider = if (settings.mapProvider == "amap" && settings.amapConsent && hasAmapKey) "amap" else "osm"
    val mapKeyToken = if (effectiveProvider == "amap") customAmapKey else null
    val map = remember(effectiveProvider, mapKeyToken) { MapControllerFactory.create(context, effectiveProvider) }
    val mapStatus by map.status.collectAsState()
    var slowMap by remember(map) { mutableStateOf(false) }
    var retryCount by remember(map) { mutableIntStateOf(0) }
    val darkMap = MaterialTheme.colorScheme.background.luminance() < .5f
    val running = simStructure.phase == SimPhase.RUNNING
    val failed = simStructure.phase == SimPhase.FAILED
    val openCheck = rememberPermissionAction(vm)
    val failedChecks = remember(checks) {
        checks.filter { !it.ok && it.actionKey in CRITICAL_CHECK_ACTIONS }
    }
    val hasTeleportTarget = running &&
        !routeEditing &&
        (simStructure.mode == SimController.Mode.FIXED || simStructure.mode == SimController.Mode.JOYSTICK) &&
        teleportCandidate != null
    val draftDistance = remember(draft) { draft.zipWithNext().sumOf { (a, b) -> a.distanceTo(b) } }
    val currentTeleportCandidate by rememberUpdatedState(teleportCandidate)
    val openCoordinates: () -> Unit = {
        val s = vm.sim.value
        coordinateDialogInitial = if (s.engineState is EngineState.Running) s.currentPosition ?: selected else selected
        coordinatesOpen = true
    }
    val openAddFavorite: () -> Unit = {
        val s = vm.sim.value
        val isRun = s.engineState is EngineState.Running
        val pos = if (isRun) s.currentPosition else selected
        val favMatch = pos?.let { p -> favorites.firstOrNull { LatLng(it.lat, it.lng).distanceTo(p) <= 15.0 } }
        val name = when {
            pos == null -> null
            favMatch != null -> favMatch.name
            isRun && s.mode == SimController.Mode.ROUTE && s.routeName != null -> s.routeName
            selected != null && pos.distanceTo(selected!!) <= 50.0 -> selectedName
            else -> null
        }
        favoriteDialogInitial = pos to name
        favoriteOpen = true
    }

    DisposableEffect(hostView, settings.screenKeepOn, running) {
        val lifecycle = (context as? LifecycleOwner)?.lifecycle
        fun updateKeepScreenOn() {
            hostView.keepScreenOn = settings.screenKeepOn && running &&
                (lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) ?: true)
        }
        val observer = LifecycleEventObserver { _, _ -> updateKeepScreenOn() }
        lifecycle?.addObserver(observer)
        updateKeepScreenOn()
        onDispose {
            lifecycle?.removeObserver(observer)
            hostView.keepScreenOn = false
        }
    }

    DisposableEffect(map) {
        val lifecycle = (context as? LifecycleOwner)?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> { map.onResume(); vm.refreshChecks() }
                Lifecycle.Event.ON_PAUSE -> map.onPause()
                else -> Unit
            }
        }
        lifecycle?.addObserver(observer)
        map.onResume()
        onDispose { lifecycle?.removeObserver(observer); map.onPause(); map.dispose() }
    }
    LaunchedEffect(map) {
        map.setMarker(if (routeEditing) null else selected)
        launch { map.gestureEvents.collect { follow = false } }
        launch {
            map.routeEdits.collect { edit ->
                if (routeEditing) {
                    follow = false
                    when (edit) {
                        is RouteMapEdit.Move -> vm.moveRoutePoint(edit.index, edit.position)
                        is RouteMapEdit.Select -> editingRoutePoint = edit.index
                    }
                }
            }
        }
        launch {
            map.tapEvents.collect { position ->
                follow = false
                if (routeEditing) {
                    vm.addRoutePoint(position)
                } else {
                    pendingMapSelection = position
                    vm.select(position)
                }
            }
        }
        launch {
            map.longPressEvents.collect { position ->
                follow = false
                if (routeEditing) {
                    vm.addRoutePoint(position)
                } else {
                    pendingMapSelection = position
                    vm.select(position)
                    vm.addHistory(position, HistorySource.MAP_TAP)
                }
            }
        }
        launch {
            // Decouple follow-camera updates from non-positional UI fields so map follow never stalls on duplicate frames.
            val followFrames = vm.sim.map { s ->
                SimFollowFrame(
                    running = s.engineState is EngineState.Running,
                    position = s.currentPosition,
                )
            }.distinctUntilChanged()
            combine(followFrames, snapshotFlow { follow }) { frame, followEnabled ->
                frame to followEnabled
            }.distinctUntilChanged().collect { (frame, followEnabled) ->
                map.setFollowMode(frame.running && followEnabled)
                if (frame.running && followEnabled && frame.position != null) {
                    map.moveTo(frame.position)
                }
                val candidate = currentTeleportCandidate
                if (!frame.running) {
                    if (candidate != null) teleportCandidate = null
                } else if (candidate != null && frame.position != null && candidate.distanceTo(frame.position) <= 1.5) {
                    teleportCandidate = null
                }
            }
        }
        launch {
            // Drive smooth simulation marker interpolation independently of `follow` so panning never hiccups the puck.
            vm.sim.map { s ->
                val isRunning = s.engineState is EngineState.Running
                val moving = isRunning && !s.paused && s.currentSpeedMps > 0.05
                SimMarkerFrame(
                    running = isRunning,
                    position = if (isRunning) s.currentPosition else null,
                    bearingDeg = if (isRunning) s.currentBearingDeg else null,
                    moving = moving,
                    speedMps = if (isRunning && !s.paused) s.currentSpeedMps else 0.0,
                )
            }.distinctUntilChanged().collect { frame ->
                map.setMarker(
                    pos = frame.position,
                    tag = "simulation",
                    bearingDeg = frame.bearingDeg,
                    moving = frame.moving,
                    speedMps = frame.speedMps,
                )
            }
        }
    }
    LaunchedEffect(map, selected) {
        val changed = selected != previousSelected
        previousSelected = selected
        val selectedOnMap = selected != null && selected == pendingMapSelection
        pendingMapSelection = null
        val isDirectTeleport = selected != null && selected == pendingDirectTeleport
        if (isDirectTeleport) pendingDirectTeleport = null
        val currentSim = vm.sim.value
        val simRunning = currentSim.engineState is EngineState.Running
        if (changed && !isDirectTeleport && simRunning && !routeEditing &&
            (currentSim.mode == SimController.Mode.FIXED || currentSim.mode == SimController.Mode.JOYSTICK)
        ) {
            val currentPos = currentSim.currentPosition
            if (selected != null && (currentPos == null || selected!!.distanceTo(currentPos) > 1.5)) {
                teleportCandidate = selected
                follow = false
                map.setFollowMode(false)
            } else {
                teleportCandidate = null
            }
        }
        if (isDirectTeleport) {
            selected?.let { map.moveTo(it, minZoom = 15.0, force = true) }
        } else if (!selectedOnMap && !routeEditing) {
            selected?.let {
                if (!follow) map.setFollowMode(false)
                map.moveTo(it, minZoom = 15.0, force = true)
            }
        }
    }
    LaunchedEffect(map, selected, routeEditing, running, hasTeleportTarget, teleportCandidate) {
        val showSelectionPin = !routeEditing && (!running || hasTeleportTarget)
        map.setMarker(if (showSelectionPin) (if (hasTeleportTarget) teleportCandidate else selected) else null)
    }
    LaunchedEffect(map, draft, routeControls, activeRoutePoints, running, routeEditing) {
        map.clearRouteOverlays()
        map.addRouteOverlay(if (running && simStructure.mode == SimController.Mode.ROUTE && !routeEditing) activeRoutePoints else draft)
        map.setRouteHandles(routeControls, routeEditing)
    }
    LaunchedEffect(map, settings.mapSatellite, darkMap) { map.setStyle(settings.mapSatellite && effectiveProvider == "amap", darkMap) }
    LaunchedEffect(map, mapStatus.loading, retryCount) {
        slowMap = false
        if (mapStatus.loading) { delay(8000); slowMap = true }
    }
    LaunchedEffect(settings.mapProvider, settings.amapConsent, hasAmapKey) {
        if (settings.mapProvider == "amap" && !settings.amapConsent && hasAmapKey) {
            delay(200)
            amapConsentOpen = true
        } else amapConsentOpen = false
    }
    LaunchedEffect(settings.engineId) { vm.refreshChecks() }
    val noModalOpen = panel == null && !settingsOpen && !diagnosticsOpen && !coordinatesOpen &&
        !favoriteOpen && editingFavorite == null && !mapOptionsOpen && !amapConsentOpen && editingRoutePoint == null
    LaunchedEffect(message, noModalOpen) {
        if (noModalOpen) message?.let { snackbar.showSnackbar(it, duration = SnackbarDuration.Short); vm.consumeMessage() }
    }
    BackHandler(enabled = routeEditing && panel == null) { routeEditing = false }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        key(map) { AndroidView(factory = { map.view }, modifier = Modifier.fillMaxSize()) }
        Column(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(16.dp)) {
            Surface(shape = RoundedCornerShape(22.dp), shadowElevation = 6.dp, color = MaterialTheme.colorScheme.surface) {
                Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { panel = HomePanel.TOOLS }) { Icon(Icons.Default.Menu, "功能菜单") }
                    Row(Modifier.weight(1f).fillMaxHeight().clickable { panel = HomePanel.SEARCH }, verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Search, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("搜索地点、地标或粘贴坐标", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = openCoordinates) { Icon(Icons.Default.PinDrop, "输入坐标", tint = MaterialTheme.colorScheme.primary) }
                    IconButton(onClick = { settingsOpen = true }) { Icon(Icons.Default.Settings, "偏好设置", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val pillContainer = when {
                    failed -> MaterialTheme.colorScheme.errorContainer
                    running -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.surface.copy(alpha = .96f)
                }
                val busy = simStructure.phase == SimPhase.STARTING || simStructure.phase == SimPhase.STOPPING
                val dotColor = when {
                    failed -> MaterialTheme.colorScheme.error
                    running && simStructure.paused -> MaterialTheme.colorScheme.secondary
                    running -> MaterialTheme.colorScheme.tertiary
                    busy -> MaterialTheme.colorScheme.secondary
                    else -> MaterialTheme.colorScheme.primary
                }
                val statusLabel = when {
                    failed -> "模拟异常"
                    simStructure.phase == SimPhase.STARTING -> "启动中…"
                    simStructure.phase == SimPhase.STOPPING -> "停止中…"
                    running && simStructure.paused -> "已暂停"
                    running -> "模拟中"
                    else -> "已就绪"
                }
                val engineLabel = when (settings.engineId) {
                    "provider" -> "标准模式"
                    "root" -> "Root 直连"
                    else -> "LSPosed"
                }
                val primaryTextColor = if (failed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface
                val secondaryTextColor = if (failed) MaterialTheme.colorScheme.onErrorContainer.copy(alpha = .8f) else MaterialTheme.colorScheme.onSurfaceVariant
                val stealthColor = MaterialTheme.colorScheme.primary
                val statusText = buildAnnotatedString {
                    withStyle(SpanStyle(color = primaryTextColor, fontWeight = FontWeight.SemiBold)) { append(statusLabel) }
                    withStyle(SpanStyle(color = secondaryTextColor)) { append(" · $engineLabel") }
                    if (settings.compatibilityMode && settings.engineId != "provider" && !failed) {
                        withStyle(SpanStyle(color = stealthColor, fontWeight = FontWeight.SemiBold)) { append(" · 无痕") }
                    }
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    Surface(shape = CircleShape, color = pillContainer, shadowElevation = 2.dp) {
                        Row(Modifier.clickable { diagnosticsOpen = true }.padding(horizontal = 11.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                            LiveStatusDot(color = dotColor, pulsing = running && !simStructure.paused)
                            Spacer(Modifier.width(7.dp))
                            Text(
                                statusText,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface.copy(alpha = .96f), shadowElevation = 2.dp) {
                    Row(Modifier.clickable { mapOptionsOpen = true }.padding(horizontal = 11.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Layers, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(5.dp))
                        Text(
                            if (map.providerId == "amap") (if (settings.mapSatellite) "高德卫星" else "高德地图") else "开放地图",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = slowMap || (!mapStatus.loading && mapStatus.firstFrameMs == null && mapStatus.detail != null),
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = .97f),
                    shadowElevation = 1.dp,
                    modifier = Modifier.padding(top = 10.dp),
                ) {
                    Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.WifiOff, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("地图加载较慢，可重试或切换", Modifier.weight(1f).padding(start = 7.dp), style = MaterialTheme.typography.labelSmall)
                        TextButton(onClick = { map.retry(); retryCount++ }) { Text("重试") }
                        IconButton(onClick = { mapOptionsOpen = true }, Modifier.size(32.dp)) { Icon(Icons.Default.Layers, "切换地图", Modifier.size(18.dp)) }
                    }
                }
            }
            AnimatedVisibility(
                visible = routeEditing,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.padding(top = 10.dp),
                ) {
                    Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Route, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        val info = if (routeControls.size >= 2) {
                            "${routeControls.size} 点 · ${distanceLabel(draftDistance)}（点选添加，长按拖动）"
                        } else {
                            "点选地图添加途经点 · ${routeControls.size} 点"
                        }
                        Text(info, Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (routeControls.isNotEmpty()) {
                            IconButton(onClick = { vm.removeLastRoutePoint() }, Modifier.size(34.dp)) {
                                Icon(Icons.AutoMirrored.Filled.Undo, "撤销末点", Modifier.size(18.dp))
                            }
                        }
                        TextButton(onClick = { routeEditing = false; panel = HomePanel.ROUTE }) { Text("完成") }
                    }
                }
            }
        }
        Column(
            Modifier
                .align(Alignment.CenterEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End))
                .padding(end = 16.dp)
                .offset(y = (-25).dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MapButton(Icons.Default.Add, "放大地图") { map.zoomIn() }
            MapButton(Icons.Default.Remove, "缩小地图") { map.zoomOut() }
            if (running) {
                MapButton(
                    icon = if (follow) Icons.Default.GpsFixed else Icons.Default.GpsNotFixed,
                    label = if (follow) "正在跟随模拟位置" else "重新跟随模拟位置",
                    active = follow,
                ) { follow = !follow }
            } else {
                MapButton(Icons.Default.MyLocation, "回到真实位置") { vm.locateRealPosition(); follow = false }
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(horizontal = 14.dp)) {
            SnackbarHost(snackbar, Modifier.padding(bottom = 8.dp))
            if (map.providerId == "osm") Text("© OpenStreetMap contributors", Modifier.padding(start = 3.dp, bottom = 5.dp)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = .85f), RoundedCornerShape(4.dp)).padding(3.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AnimatedVisibility(
                visible = !running && failedChecks.isNotEmpty(),
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.padding(bottom = 8.dp)) {
                    Row(Modifier.fillMaxWidth().clickable { diagnosticsOpen = true }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Info, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        Text("还有 ${failedChecks.size} 项运行设置待完成", Modifier.weight(1f).padding(horizontal = 8.dp), style = MaterialTheme.typography.labelMedium)
                        Icon(Icons.Default.ChevronRight, "查看设置", Modifier.size(18.dp))
                    }
                }
            }
            BottomSimCard(
                vm = vm,
                selected = selected,
                selectedName = selectedName,
                settings = settings,
                favorites = favorites,
                routeEditing = routeEditing,
                teleportCandidate = teleportCandidate,
                onClearTeleportCandidate = { teleportCandidate = null; follow = true },
                onTeleportSelected = {
                    teleportCandidate = null
                    follow = true
                    vm.teleportSelected(context)
                },
                onStartFixed = {
                    teleportCandidate = null
                    follow = true
                    vm.startFixed(context)
                },
                onStartJoystick = {
                    teleportCandidate = null
                    follow = true
                    vm.startJoystick(context)
                },
                onOpenParams = { panel = HomePanel.PARAMS },
                onOpenDiagnostics = { diagnosticsOpen = true },
                onOpenCoordinates = openCoordinates,
                onEditFavorite = { editingFavorite = it },
                onAddFavorite = openAddFavorite,
                onCheckAction = openCheck,
            )
            Row(Modifier.fillMaxWidth().padding(top = 9.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HomeShortcut("路线", Icons.Default.Route, Modifier.weight(1f)) { panel = HomePanel.ROUTE }
                HomeShortcut("收藏", Icons.Default.BookmarkBorder, Modifier.weight(1f)) { panel = HomePanel.FAVORITES }
                HomeShortcut("历史", Icons.Default.History, Modifier.weight(1f)) { panel = HomePanel.HISTORY }
                HomeShortcut("参数", Icons.Default.Tune, Modifier.weight(1f)) { panel = HomePanel.PARAMS }
            }
        }
    }
    if (panel != null) {
        val current = panel!!
        ModalBottomSheet(onDismissRequest = { panel = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface, dragHandle = { BottomSheetDefaults.DragHandle() }) {
            Column(Modifier.fillMaxWidth().heightIn(max = 640.dp).imePadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 12.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(current.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    IconButton(onClick = { panel = null }) { Icon(Icons.Default.Close, "关闭面板") }
                }
                message?.let { InlineMessage(it) { vm.consumeMessage() } }
                val onQuickTeleport: (LatLng) -> Unit = { target ->
                    if (selected == target) {
                        pendingDirectTeleport = null
                        map.moveTo(target, minZoom = 15.0, force = true)
                    } else {
                        pendingDirectTeleport = target
                    }
                    teleportCandidate = null
                    follow = true
                    panel = null
                }
                when (current) {
                    HomePanel.SEARCH -> SearchPanel(
                        vm,
                        onChosen = { panel = null },
                        onQuickTeleport = onQuickTeleport,
                        onCoordinates = { panel = null; openCoordinates() },
                    )
                    HomePanel.FAVORITES -> FavoritesPanel(
                        vm,
                        onChosen = { panel = null },
                        onQuickTeleport = onQuickTeleport,
                        onAdd = openAddFavorite,
                    )
                    HomePanel.HISTORY -> HistoryPanel(
                        vm,
                        onChosen = { panel = null },
                        onQuickTeleport = onQuickTeleport,
                    )
                    HomePanel.ROUTE -> RoutePanel(vm, onEditMap = { panel = null; routeEditing = true; follow = false; map.setFollowMode(false) },
                        onPreview = { points ->
                            panel = null; follow = false; map.setFollowMode(false)
                            if (points.size >= 2) map.fitRoute(points) else points.firstOrNull()?.let { map.moveTo(it, zoom = 14.0, force = true) }
                        },
                        onStart = { panel = null; routeEditing = false; teleportCandidate = null; follow = true })
                    HomePanel.PARAMS -> ParametersPanel(vm)
                    HomePanel.TOOLS -> ToolsPanel(onPanel = { panel = it },
                        onCoordinates = { panel = null; openCoordinates() }, onSettings = { panel = null; settingsOpen = true },
                        onDiagnostics = { panel = null; diagnosticsOpen = true }, onJoystick = {
                            panel = null
                            if (!Settings.canDrawOverlays(context)) openCheck(CheckResult("悬浮窗", false, actionKey = "OVERLAY"))
                            else if (running && simStructure.mode != SimController.Mode.FIXED) vm.openFloatingOverlay(context)
                            else {
                                teleportCandidate = null
                                follow = true
                                vm.startJoystick(context)
                            }
                        })
                }
            }
        }
    }
    if (coordinatesOpen) {
        CoordinateDialog(coordinateDialogInitial ?: selected, onDismiss = { coordinatesOpen = false }) {
            follow = false
            map.setFollowMode(false)
            vm.select(it)
            vm.addHistory(it, HistorySource.MANUAL)
            coordinatesOpen = false
        }
    }
    if (favoriteOpen) {
        val (snapPos, snapName) = favoriteDialogInitial
        val targetPos = snapPos ?: selected
        NameDialog("收藏位置", snapName.orEmpty(), "位置名称", onDismiss = { favoriteOpen = false }) { name ->
            targetPos?.let { vm.addFavorite(name, it) }
            favoriteOpen = false
        }
    }
    editingFavorite?.let { fav ->
        FavoriteEditDialog(fav, onDismiss = { editingFavorite = null }) { name, position, altitude ->
            vm.updateFavorite(fav.id, name, position, altitude)
            editingFavorite = null
        }
    }
    if (settingsOpen) SettingsDialog(vm) { settingsOpen = false }
    if (diagnosticsOpen) DiagnosticsDialog(vm) { diagnosticsOpen = false }
    if (mapOptionsOpen) MapOptionsDialog(vm) { mapOptionsOpen = false }
    if (amapConsentOpen) AmapConsentDialog(onDecline = { amapConsentOpen = false; vm.setMapProvider("osm") }, onAccept = {
        amapConsentOpen = false; vm.setAmapConsent(true)
    })
    editingRoutePoint?.let { index ->
        routeControls.getOrNull(index)?.let { point ->
            CoordinateDialog(point, onDismiss = { editingRoutePoint = null }, title = "编辑途经点 ${index + 1}", onDelete = {
                vm.removeRoutePoint(index); editingRoutePoint = null
            }) { vm.moveRoutePoint(index, it); editingRoutePoint = null }
        }
    }
}

@Composable
private fun BottomSimCard(
    vm: HomeViewModel,
    selected: LatLng?,
    selectedName: String?,
    settings: com.mockgeo.core.data.prefs.AppSettings,
    favorites: List<Favorite>,
    routeEditing: Boolean,
    teleportCandidate: LatLng?,
    onClearTeleportCandidate: () -> Unit,
    onTeleportSelected: () -> Unit,
    onStartFixed: () -> Unit,
    onStartJoystick: () -> Unit,
    onOpenParams: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenCoordinates: () -> Unit,
    onEditFavorite: (Favorite) -> Unit,
    onAddFavorite: () -> Unit,
    onCheckAction: (CheckResult) -> Unit,
) {
    val context = LocalContext.current
    val sim by vm.sim.collectAsState()
    var positionMenuOpen by remember { mutableStateOf(false) }
    val running = sim.engineState is EngineState.Running
    val busy = sim.engineState is EngineState.Starting || sim.engineState is EngineState.Stopping
    val failed = sim.engineState is EngineState.Failed

    val activePosition = if (running) sim.currentPosition else selected
    val matchedFavorite = remember(activePosition, favorites) {
        activePosition?.let { pos ->
            favorites.firstOrNull { LatLng(it.lat, it.lng).distanceTo(pos) <= 15.0 }
        }
    }
    val activePositionName = when {
        activePosition == null -> null
        matchedFavorite != null -> matchedFavorite.name
        running && sim.mode == SimController.Mode.ROUTE && sim.routeName != null -> sim.routeName
        selected != null && activePosition.distanceTo(selected) <= 50.0 -> selectedName
        else -> null
    }
    val routeArrived = running &&
        sim.mode == SimController.Mode.ROUTE &&
        sim.routeMode == RouteMode.ONCE &&
        !sim.paused &&
        sim.routeProgress >= 0.9999 &&
        sim.currentSpeedMps <= 0.01
    val teleportTarget = if (
        running &&
        !routeEditing &&
        (sim.mode == SimController.Mode.FIXED || sim.mode == SimController.Mode.JOYSTICK) &&
        teleportCandidate != null &&
        sim.currentPosition != null &&
        teleportCandidate.distanceTo(sim.currentPosition!!) > 1.5
    ) teleportCandidate else null

    Surface(
        shape = RoundedCornerShape(24.dp),
        shadowElevation = 8.dp,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.animateContentSize(),
    ) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Surface(shape = RoundedCornerShape(13.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                    Icon(
                        when {
                            running && sim.mode == SimController.Mode.ROUTE -> Icons.Default.Route
                            running && sim.mode == SimController.Mode.JOYSTICK -> Icons.Default.Gamepad
                            else -> Icons.Default.LocationOn
                        },
                        null,
                        Modifier.padding(11.dp).size(22.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(when {
                        running && sim.paused -> activePositionName?.let { "已暂停 · $it" } ?: "已暂停移动"
                        routeArrived -> sim.routeName?.let { "已到达终点 · $it" } ?: "路线已到达终点"
                        running && sim.mode == SimController.Mode.ROUTE -> sim.routeName?.let { "路线 · $it" } ?: "路线模拟中"
                        running && sim.mode == SimController.Mode.JOYSTICK -> if (sim.currentSpeedMps > 0.05) {
                            "摇杆 · %.1f km/h".format(Locale.US, sim.currentSpeedMps * 3.6)
                        } else {
                            activePositionName?.let { "摇杆 · $it" } ?: "摇杆控制中"
                        }
                        running -> activePositionName?.let { "定点 · $it" } ?: "定点模拟中"
                        sim.engineState is EngineState.Starting -> "正在启动…"
                        sim.engineState is EngineState.Stopping -> "正在恢复真实定位…"
                        else -> selectedName ?: if (selected == null) "选择你的目的地" else "已选位置"
                    }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val subtitle = when {
                        activePosition == null -> "轻触地图选点，或搜索目的地"
                        running && sim.mode == SimController.Mode.JOYSTICK && sim.currentSpeedMps > 0.05 && !activePositionName.isNullOrBlank() ->
                            "${coordinates(activePosition)} · $activePositionName"
                        else -> coordinates(activePosition)
                    }
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (selected != null || running) {
                        Row(
                            Modifier.padding(top = 6.dp).clickable(onClick = onOpenParams),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "卫星 ${settings.satellites}颗 · 精度 %.0fm · 海拔 %.0fm".format(Locale.US, settings.gpsAccuracyM, settings.altitudeM) +
                                    if (settings.jitterEnabled) " · 浮动 %.1fm".format(Locale.US, settings.jitterMeters) else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
                IconButton(
                    onClick = {
                        if (matchedFavorite != null) onEditFavorite(matchedFavorite)
                        else onAddFavorite()
                    },
                    enabled = activePosition != null,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        if (matchedFavorite != null) Icons.Default.Star else Icons.Default.StarBorder,
                        if (matchedFavorite != null) "编辑已收藏位置" else "收藏当前位置",
                        tint = if (matchedFavorite != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Box {
                    IconButton(onClick = { positionMenuOpen = true }, enabled = activePosition != null, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Default.MoreVert, "位置操作", Modifier.size(20.dp))
                    }
                    DropdownMenu(expanded = positionMenuOpen, onDismissRequest = { positionMenuOpen = false }) {
                        DropdownMenuItem(text = { Text("复制位置") }, leadingIcon = { Icon(Icons.Default.ContentCopy, null) }, onClick = {
                            positionMenuOpen = false; activePosition?.let { copyPosition(context, activePositionName, it); vm.postMessage("位置已复制") }
                        })
                        DropdownMenuItem(text = { Text("分享位置") }, leadingIcon = { Icon(Icons.Default.Share, null) }, onClick = {
                            positionMenuOpen = false; activePosition?.let { sharePosition(context, activePositionName, it) }
                        })
                        DropdownMenuItem(text = { Text("编辑坐标") }, leadingIcon = { Icon(Icons.Default.EditLocationAlt, null) }, onClick = { positionMenuOpen = false; onOpenCoordinates() })
                    }
                }
            }
            if (teleportTarget != null && sim.currentPosition != null) {
                val gap = sim.currentPosition!!.distanceTo(teleportTarget)
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                ) {
                    Row(
                        Modifier.padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.Bolt, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(
                            "新目标：${selectedName ?: coordinates(teleportTarget)} · 距当前 ${distanceLabel(gap)}",
                            Modifier.weight(1f).padding(horizontal = 6.dp),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        IconButton(
                            onClick = onClearTeleportCandidate,
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(Icons.Default.Close, "取消新目标", Modifier.size(15.dp))
                        }
                    }
                }
            }
            if (failed) {
                Text(errorLabel(sim.engineState as EngineState.Failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 10.dp).clickable(onClick = onOpenDiagnostics), maxLines = 3)
            }
            if (running && sim.mode == SimController.Mode.ROUTE) {
                RouteProgressSection(sim)
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                if (running) {
                    if (teleportTarget != null) {
                        Button(
                            onClick = onTeleportSelected,
                            modifier = Modifier.weight(1f).height(48.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp),
                        ) {
                            Icon(Icons.Default.Bolt, null, Modifier.size(19.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("瞬移到此", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(onClick = { vm.stopSim(context) }, modifier = Modifier.height(48.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                            Icon(Icons.Default.Stop, "停止模拟", Modifier.size(19.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("停止", maxLines = 1, softWrap = false)
                        }
                    } else {
                        val hasPause = sim.mode != SimController.Mode.FIXED
                        if (hasPause) {
                            OutlinedButton(
                                onClick = { if (sim.paused) vm.resumeSim() else vm.pauseSim() },
                                modifier = Modifier.weight(1f).height(48.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp),
                            ) {
                                Icon(if (sim.paused) Icons.Default.PlayArrow else Icons.Default.Pause, null, Modifier.size(19.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (sim.paused) "继续" else "暂停", maxLines = 1, softWrap = false)
                            }
                        }
                        Button(
                            onClick = { vm.stopSim(context) },
                            modifier = Modifier.weight(1f).height(48.dp),
                            contentPadding = PaddingValues(horizontal = if (hasPause) 10.dp else 16.dp),
                        ) {
                            Icon(Icons.Default.Stop, null, Modifier.size(19.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (hasPause) "停止" else "停止模拟", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            if (!Settings.canDrawOverlays(context)) {
                                onCheckAction(CheckResult("悬浮窗", false, actionKey = "OVERLAY"))
                            } else if (sim.mode == SimController.Mode.FIXED) {
                                onStartJoystick()
                            } else {
                                vm.openFloatingOverlay(context)
                            }
                        },
                        modifier = Modifier.height(48.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                    ) {
                        Icon(Icons.Default.Gamepad, "打开悬浮控制", Modifier.size(21.dp))
                    }
                } else if (failed) {
                    Button(
                        onClick = { vm.stopSim(context) },
                        modifier = Modifier.weight(1f).height(48.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp),
                    ) {
                        Icon(Icons.Default.Stop, null, Modifier.size(19.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("停止并恢复定位", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(onClick = onOpenDiagnostics, modifier = Modifier.height(48.dp), contentPadding = PaddingValues(horizontal = 13.dp)) {
                        Icon(Icons.Default.HealthAndSafety, "查看诊断", Modifier.size(22.dp))
                    }
                } else {
                    Button(
                        onClick = onStartFixed,
                        enabled = selected != null && !busy,
                        modifier = Modifier.weight(1f).height(48.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                    ) {
                        if (busy) CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp) else Icon(Icons.Default.PlayArrow, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (busy) "处理中…" else "开始模拟", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(onClick = {
                        if (!Settings.canDrawOverlays(context)) onCheckAction(CheckResult("悬浮窗", false, actionKey = "OVERLAY"))
                        else onStartJoystick()
                    }, enabled = selected != null && !busy, modifier = Modifier.height(48.dp), contentPadding = PaddingValues(horizontal = 13.dp)) {
                        Icon(Icons.Default.Gamepad, "开启悬浮摇杆", Modifier.size(22.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveStatusDot(color: Color, pulsing: Boolean) {
    if (pulsing) {
        val transition = rememberInfiniteTransition(label = "liveDot")
        val dotAlpha by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.3f,
            animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
            label = "dotAlpha",
        )
        Box(
            Modifier
                .size(8.dp)
                .graphicsLayer { alpha = dotAlpha }
                .background(color, CircleShape),
        )
    } else {
        Box(Modifier.size(8.dp).background(color, CircleShape))
    }
}

@Composable
private fun RouteProgressSection(sim: SimController.SimUiState) {
    val targetProgress = sim.routeProgress.toFloat().coerceIn(0f, 1f)
    val animatedProgress = remember { Animatable(targetProgress) }
    var lastLaps by remember { mutableLongStateOf(sim.completedLaps) }
    LaunchedEffect(targetProgress, sim.completedLaps, sim.routeMode) {
        val wrappedLap = sim.routeMode == RouteMode.LOOP &&
            (sim.completedLaps != lastLaps || targetProgress < animatedProgress.value - 0.25f)
        lastLaps = sim.completedLaps
        if (wrappedLap) {
            animatedProgress.snapTo(targetProgress)
        } else {
            animatedProgress.animateTo(targetProgress, animationSpec = tween(durationMillis = 220))
        }
    }
    Spacer(Modifier.height(14.dp))
    LinearProgressIndicator(
        progress = { animatedProgress.value },
        modifier = Modifier.fillMaxWidth().height(4.dp),
    )
    Row(Modifier.fillMaxWidth().padding(top = 7.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        val remainingMeters = (sim.routeDistanceM * (1.0 - sim.routeProgress)).coerceAtLeast(0.0)
        val etaTag = if (sim.routeMode == RouteMode.ONCE && !sim.paused && sim.currentSpeedMps > 0.05 && remainingMeters > 1.0) {
            val sec = remainingMeters / sim.currentSpeedMps
            val eta = when {
                sec >= 3600 -> "%.1f小时".format(Locale.US, sec / 3600)
                sec >= 60 -> "%.0f分".format(Locale.US, sec / 60)
                else -> "%.0f秒".format(Locale.US, sec)
            }
            " · 剩$eta"
        } else ""
        val modeTag = when (sim.routeMode) {
            RouteMode.LOOP -> " · 已循环 ${sim.completedLaps} 圈"
            RouteMode.PING_PONG -> if (sim.routeReturning) " · 返程" else " · 去程"
            RouteMode.ONCE -> ""
        }
        Text(
            "${distanceLabel(sim.routeDistanceM * sim.routeProgress)} / ${distanceLabel(sim.routeDistanceM)}$modeTag$etaTag",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            "%.1f km/h".format(Locale.US, sim.currentSpeedMps * 3.6),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun MapButton(icon: ImageVector, label: String, active: Boolean = false, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        shadowElevation = 3.dp,
        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
    ) {
        IconButton(onClick, Modifier.size(44.dp)) {
            Icon(
                icon,
                label,
                Modifier.size(21.dp),
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun HomeShortcut(label: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    Surface(modifier = modifier, shape = RoundedCornerShape(13.dp), color = MaterialTheme.colorScheme.surface.copy(alpha = .98f), shadowElevation = 1.dp) {
        Row(Modifier.clickable(onClick = onClick).padding(vertical = 12.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(5.dp)); Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}

internal fun coordinates(pos: LatLng): String = "%.6f, %.6f".format(Locale.US, pos.lat, pos.lng)
internal fun distanceLabel(meters: Double): String = if (meters >= 1000) "%.2f km".format(Locale.US, meters / 1000) else "%.0f m".format(Locale.US, meters)
internal fun errorLabel(failed: EngineState.Failed): String = when (failed.reason) {
    com.mockgeo.core.model.SimError.MOCK_APPOP_DENIED -> "请在开发者选项中将 MockGeo 设为模拟位置应用"
    com.mockgeo.core.model.SimError.PERMISSION_DENIED -> "定位权限未开启，点击查看设置"
    com.mockgeo.core.model.SimError.MODULE_UNREACHABLE -> failed.detail?.takeIf { it.isNotBlank() }
        ?: "无法连接系统定位服务，点击查看诊断"
    com.mockgeo.core.model.SimError.ACK_TIMEOUT -> "引擎响应超时，请查看诊断后重试"
    else -> failed.detail ?: "模拟启动失败，请查看诊断后重试"
}
