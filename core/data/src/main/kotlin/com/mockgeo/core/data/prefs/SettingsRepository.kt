package com.mockgeo.core.data.prefs

import android.content.Context
import com.mockgeo.core.model.RootSuPath
import com.mockgeo.core.model.RootSuMode
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * 设置项（docs/08 §8 的 DataStore 键）。默认值与规格一致：
 * interval 1000ms / accuracy 3.0 / route speed 1.4 / history 100。
 */
data class AppSettings(
    val engineId: String = "provider",
    val simIntervalMs: Long = 1000L,
    val gpsAccuracyM: Double = 3.0,
    val jitterEnabled: Boolean = false,
    val jitterMeters: Double = 0.0,
    val routeSpeedMps: Double = 1.4,
    val stepCadenceSpm: Int = 0,
    val historyLimit: Int = 100,
    val screenKeepOn: Boolean = false,
    val theme: String = "system",
    val language: String = "system",
    val networkProviderToo: Boolean = false,
    val altitudeM: Double = 0.0,
    val satellites: Int = 12,
    val sineSpeedCurve: Boolean = true,
    val mapProvider: String = "amap",
    val amapConsent: Boolean = false,
    val mapSatellite: Boolean = false,
    val compatibilityMode: Boolean = false,
    val rootSuPath: String = "",
    val rootSuMode: RootSuMode = RootSuMode.AUTO,
) {
    /**
     * 把持久化值收敛到各 setter / 备份导入允许的范围。
     *
     * setter 与导入都会校验，但 DataStore 文件可能来自损坏、手工编辑或未来版本；
     * 越界值（如 satellites=99、accuracy=0）会让 SimConfig 的 require 在每次 tick 抛异常，
     * 间隔为 0 则使模拟循环空转。读取时统一夹取，未知枚举值回落默认。
     */
    fun sanitized(): AppSettings {
        val defaults = AppSettings()
        return copy(
            engineId = engineId.takeIf { it in ENGINE_IDS } ?: defaults.engineId,
            simIntervalMs = simIntervalMs.coerceIn(INTERVAL_RANGE_MS),
            gpsAccuracyM = gpsAccuracyM.finiteIn(ACCURACY_RANGE_M, defaults.gpsAccuracyM),
            jitterMeters = jitterMeters.finiteIn(JITTER_RANGE_M, defaults.jitterMeters),
            routeSpeedMps = routeSpeedMps.finiteIn(ROUTE_SPEED_RANGE_MPS, defaults.routeSpeedMps),
            stepCadenceSpm = stepCadenceSpm.coerceIn(CADENCE_RANGE_SPM),
            historyLimit = historyLimit.coerceIn(HISTORY_LIMIT_RANGE),
            theme = theme.takeIf { it in THEMES } ?: defaults.theme,
            altitudeM = altitudeM.finiteIn(ALTITUDE_RANGE_M, defaults.altitudeM),
            satellites = satellites.coerceIn(SATELLITES_RANGE),
            mapProvider = mapProvider.takeIf { it in MAP_PROVIDERS } ?: defaults.mapProvider,
        )
    }

    companion object {
        val ENGINE_IDS = listOf("provider", "xposed", "root")
        val THEMES = listOf("system", "light", "dark")
        val MAP_PROVIDERS = listOf("osm", "amap")
        val INTERVAL_RANGE_MS = 200L..2000L
        val ACCURACY_RANGE_M = 1.0..50.0
        val JITTER_RANGE_M = 0.0..50.0
        val ROUTE_SPEED_RANGE_MPS = 0.1..30.0
        val CADENCE_RANGE_SPM = 0..300
        val HISTORY_LIMIT_RANGE = 10..1000
        val ALTITUDE_RANGE_M = -500.0..9000.0
        val SATELLITES_RANGE = 0..64

        private fun Double.finiteIn(range: ClosedFloatingPointRange<Double>, fallback: Double): Double =
            if (isFinite()) coerceIn(range) else fallback
    }
}

class SettingsRepository internal constructor(private val store: DataStore<Preferences>) {

    constructor(context: Context) : this(context.dataStore)

    private object Keys {
        val ENGINE = stringPreferencesKey("engine")
        val INTERVAL = longPreferencesKey("sim_interval_ms")
        val ACCURACY = doublePreferencesKey("gps_accuracy_m")
        val JITTER_ON = booleanPreferencesKey("jitter_enabled")
        val JITTER_M = doublePreferencesKey("jitter_m")
        val ROUTE_SPEED = doublePreferencesKey("route_speed_mps")
        val CADENCE = intPreferencesKey("step_cadence_spm")
        val HISTORY_LIMIT = intPreferencesKey("history_limit")
        val KEEP_ON = booleanPreferencesKey("screen_keep_on")
        val THEME = stringPreferencesKey("theme")
        val LANGUAGE = stringPreferencesKey("language")
        val NETWORK_TOO = booleanPreferencesKey("network_provider_too")
        val ALTITUDE = doublePreferencesKey("altitude_m")
        val SATELLITES = intPreferencesKey("satellites")
        val SINE_CURVE = booleanPreferencesKey("sine_speed_curve")
        val MAP_PROVIDER = stringPreferencesKey("map_provider")
        val AMAP_CONSENT = booleanPreferencesKey("amap_consent")
        val MAP_SATELLITE = booleanPreferencesKey("map_satellite")
        val COMPATIBILITY = booleanPreferencesKey("compatibility_format")
        val ROOT_SU_PATH = stringPreferencesKey("root_su_path")
        val ROOT_SU_MODE = stringPreferencesKey("root_su_mode")
    }

    val settings: Flow<AppSettings> = store.data.map { p ->
        AppSettings(
            engineId = p[Keys.ENGINE] ?: "provider",
            simIntervalMs = p[Keys.INTERVAL] ?: 1000L,
            gpsAccuracyM = p[Keys.ACCURACY] ?: 3.0,
            jitterEnabled = p[Keys.JITTER_ON] ?: false,
            jitterMeters = p[Keys.JITTER_M] ?: 0.0,
            routeSpeedMps = p[Keys.ROUTE_SPEED] ?: 1.4,
            stepCadenceSpm = p[Keys.CADENCE] ?: 0,
            historyLimit = p[Keys.HISTORY_LIMIT] ?: 100,
            screenKeepOn = p[Keys.KEEP_ON] ?: false,
            theme = p[Keys.THEME] ?: "system",
            language = p[Keys.LANGUAGE] ?: "system",
            networkProviderToo = p[Keys.NETWORK_TOO] ?: false,
            altitudeM = p[Keys.ALTITUDE] ?: 0.0,
            satellites = p[Keys.SATELLITES] ?: 12,
            sineSpeedCurve = p[Keys.SINE_CURVE] ?: true,
            mapProvider = p[Keys.MAP_PROVIDER] ?: "amap",
            amapConsent = p[Keys.AMAP_CONSENT] ?: false,
            mapSatellite = p[Keys.MAP_SATELLITE] ?: false,
            compatibilityMode = p[Keys.COMPATIBILITY] ?: false,
            rootSuPath = p[Keys.ROOT_SU_PATH] ?: "",
            rootSuMode = RootSuMode.parse(p[Keys.ROOT_SU_MODE]),
        ).sanitized()
    }

    suspend fun setEngine(id: String) {
        require(id in AppSettings.ENGINE_IDS) { "unknown engine: $id" }
        store.edit { it[Keys.ENGINE] = id }
    }

    suspend fun setInterval(ms: Long) {
        require(ms in AppSettings.INTERVAL_RANGE_MS) { "interval out of range: $ms" }
        store.edit { it[Keys.INTERVAL] = ms }
    }

    suspend fun setAccuracy(m: Double) {
        require(m in AppSettings.ACCURACY_RANGE_M) { "accuracy out of range: $m" }
        store.edit { it[Keys.ACCURACY] = m }
    }

    suspend fun setJitter(enabled: Boolean, meters: Double) {
        require(meters in AppSettings.JITTER_RANGE_M) { "jitter out of range: $meters" }
        store.edit {
            it[Keys.JITTER_ON] = enabled
            it[Keys.JITTER_M] = meters
        }
    }

    suspend fun setRouteSpeed(mps: Double) {
        require(mps in AppSettings.ROUTE_SPEED_RANGE_MPS) { "speed out of range: $mps" }
        store.edit { it[Keys.ROUTE_SPEED] = mps }
    }

    suspend fun setHistoryLimit(limit: Int) {
        require(limit in AppSettings.HISTORY_LIMIT_RANGE) { "history limit out of range: $limit" }
        store.edit { it[Keys.HISTORY_LIMIT] = limit }
    }

    suspend fun setScreenKeepOn(on: Boolean) = store.edit { it[Keys.KEEP_ON] = on }

    suspend fun setTheme(theme: String) {
        require(theme in AppSettings.THEMES) { "未知主题" }
        store.edit { it[Keys.THEME] = theme }
    }

    suspend fun setNetworkProviderToo(too: Boolean) =
        store.edit { it[Keys.NETWORK_TOO] = too }

    suspend fun setAltitude(m: Double) {
        require(m in AppSettings.ALTITUDE_RANGE_M) { "altitude out of range: $m" }
        store.edit { it[Keys.ALTITUDE] = m }
    }

    suspend fun setSatellites(n: Int) {
        require(n in AppSettings.SATELLITES_RANGE) { "satellites out of range: $n" }
        store.edit { it[Keys.SATELLITES] = n }
    }

    suspend fun setStepCadence(spm: Int) {
        require(spm in AppSettings.CADENCE_RANGE_SPM) { "step cadence out of range: $spm" }
        store.edit { it[Keys.CADENCE] = spm }
    }

    suspend fun setSineCurve(on: Boolean) = store.edit { it[Keys.SINE_CURVE] = on }

    suspend fun setMapProvider(id: String) {
        require(id in AppSettings.MAP_PROVIDERS) { "未知地图服务" }
        store.edit { it[Keys.MAP_PROVIDER] = id }
    }
    suspend fun setAmapConsent(agreed: Boolean) = store.edit {
        it[Keys.AMAP_CONSENT] = agreed
        it[Keys.MAP_PROVIDER] = if (agreed) "amap" else "osm"
    }
    suspend fun setMapSatellite(on: Boolean) = store.edit { it[Keys.MAP_SATELLITE] = on }
    suspend fun setCompatibilityMode(on: Boolean) = store.edit { it[Keys.COMPATIBILITY] = on }

    suspend fun setRootSuPath(path: String, mode: RootSuMode? = null) {
        val normalized = RootSuPath.normalize(path)
        store.edit {
            it[Keys.ROOT_SU_PATH] = normalized
            if (mode != null) it[Keys.ROOT_SU_MODE] = mode.name
        }
    }

    suspend fun resetParametersToDefault() {
        val defaults = AppSettings()
        store.edit {
            it[Keys.ROUTE_SPEED] = defaults.routeSpeedMps
            it[Keys.SINE_CURVE] = defaults.sineSpeedCurve
            it[Keys.ACCURACY] = defaults.gpsAccuracyM
            it[Keys.ALTITUDE] = defaults.altitudeM
            it[Keys.SATELLITES] = defaults.satellites
            it[Keys.INTERVAL] = defaults.simIntervalMs
            it[Keys.NETWORK_TOO] = defaults.networkProviderToo
            it[Keys.JITTER_ON] = defaults.jitterEnabled
            it[Keys.JITTER_M] = defaults.jitterMeters
            it[Keys.CADENCE] = defaults.stepCadenceSpm
        }
    }

    fun exportJson(settings: AppSettings): String = SettingsJson.encode(settings)

    /** Validate the entire document before one atomic edit. Engine selection is never imported. */
    suspend fun importJson(json: String) {
        val value = SettingsJson.decode(json)
        store.edit {
            it[Keys.INTERVAL] = value.simIntervalMs
            it[Keys.ACCURACY] = value.gpsAccuracyM
            it[Keys.JITTER_ON] = value.jitterEnabled
            it[Keys.JITTER_M] = value.jitterMeters
            it[Keys.ROUTE_SPEED] = value.routeSpeedMps
            it[Keys.CADENCE] = value.stepCadenceSpm
            it[Keys.HISTORY_LIMIT] = value.historyLimit
            it[Keys.KEEP_ON] = value.screenKeepOn
            it[Keys.THEME] = value.theme
            it[Keys.LANGUAGE] = value.language
            it[Keys.NETWORK_TOO] = value.networkProviderToo
            it[Keys.ALTITUDE] = value.altitudeM
            it[Keys.SATELLITES] = value.satellites
            it[Keys.SINE_CURVE] = value.sineSpeedCurve
        }
    }

    companion object {
        const val SimConfigMaxJitter = 50.0
    }
}
