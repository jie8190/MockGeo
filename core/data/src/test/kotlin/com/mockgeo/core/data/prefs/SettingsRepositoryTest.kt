package com.mockgeo.core.data.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.google.common.truth.Truth.assertThat
import com.mockgeo.core.model.RootSuMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class SettingsRepositoryTest {
    private class MemoryStore : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }

    @Test fun `fresh preferences do not opt into AMap SDK data processing`() = runTest {
        val repository = SettingsRepository(MemoryStore())
        assertThat(repository.settings.first().amapConsent).isFalse()
    }

    @Test fun `su path survives repository recreation and can restore default`() = runTest {
        val store = MemoryStore()
        val repository = SettingsRepository(store)
        assertThat(repository.settings.first().rootSuPath).isEmpty()
        repository.setRootSuPath(" /data/local/tmp/superuser ", RootSuMode.STDIN)
        assertThat(SettingsRepository(store).settings.first().rootSuPath).isEqualTo("/data/local/tmp/superuser")
        assertThat(SettingsRepository(store).settings.first().rootSuMode).isEqualTo(RootSuMode.STDIN)
        repository.setRootSuPath("")
        assertThat(SettingsRepository(store).settings.first().rootSuPath).isEmpty()
    }

    @Test fun `backup excludes executable and imported settings cannot replace local path`() = runTest {
        val repository = SettingsRepository(MemoryStore())
        repository.setRootSuPath("/data/local/tmp/device-su", RootSuMode.STDIN)
        val exported = repository.exportJson(repository.settings.first())
        assertThat(exported).doesNotContain("device-su")
        val imported = org.json.JSONObject(exported)
        imported.getJSONObject("settings").put("rootSuPath", "/another/su")
        imported.getJSONObject("settings").put("rootSuMode", "COMMAND")
        repository.importJson(imported.toString())
        assertThat(repository.settings.first().rootSuPath).isEqualTo("/data/local/tmp/device-su")
        assertThat(repository.settings.first().rootSuMode).isEqualTo(RootSuMode.STDIN)
    }

    @Test fun `corrupted persisted values are clamped on read`() = runTest {
        val store = MemoryStore()
        store.data.value = androidx.datastore.preferences.core.mutablePreferencesOf(
            androidx.datastore.preferences.core.stringPreferencesKey("engine") to "removed-engine",
            androidx.datastore.preferences.core.longPreferencesKey("sim_interval_ms") to 0L,
            androidx.datastore.preferences.core.doublePreferencesKey("gps_accuracy_m") to 0.0,
            androidx.datastore.preferences.core.doublePreferencesKey("jitter_m") to 500.0,
            androidx.datastore.preferences.core.doublePreferencesKey("route_speed_mps") to Double.NaN,
            androidx.datastore.preferences.core.intPreferencesKey("step_cadence_spm") to 999,
            androidx.datastore.preferences.core.intPreferencesKey("history_limit") to 1,
            androidx.datastore.preferences.core.doublePreferencesKey("altitude_m") to Double.POSITIVE_INFINITY,
            androidx.datastore.preferences.core.intPreferencesKey("satellites") to 99,
            androidx.datastore.preferences.core.stringPreferencesKey("theme") to "neon",
            androidx.datastore.preferences.core.stringPreferencesKey("map_provider") to "unknown",
        )
        val settings = SettingsRepository(store).settings.first()
        assertThat(settings.engineId).isEqualTo("provider")
        assertThat(settings.simIntervalMs).isEqualTo(200L)
        assertThat(settings.gpsAccuracyM).isEqualTo(1.0)
        assertThat(settings.jitterMeters).isEqualTo(50.0)
        assertThat(settings.routeSpeedMps).isEqualTo(1.4)
        assertThat(settings.stepCadenceSpm).isEqualTo(300)
        assertThat(settings.historyLimit).isEqualTo(10)
        assertThat(settings.altitudeM).isEqualTo(0.0)
        assertThat(settings.satellites).isEqualTo(64)
        assertThat(settings.theme).isEqualTo("system")
        assertThat(settings.mapProvider).isEqualTo("amap")
    }

    @Test fun `valid persisted values are not altered by sanitizing`() = runTest {
        val custom = AppSettings(engineId = "root", simIntervalMs = 500, gpsAccuracyM = 7.5,
            jitterMeters = 3.0, routeSpeedMps = 12.0, stepCadenceSpm = 150, historyLimit = 200,
            theme = "dark", altitudeM = -20.0, satellites = 0, mapProvider = "osm")
        assertThat(custom.sanitized()).isEqualTo(custom)
        assertThat(AppSettings().sanitized()).isEqualTo(AppSettings())
    }

    @Test fun `setters reject out of range values`() = runTest {
        val repository = SettingsRepository(MemoryStore())
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { repository.setInterval(100) }
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { repository.setSatellites(65) }
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { repository.setStepCadence(301) }
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { repository.setJitter(true, 50.1) }
        assertThat(repository.settings.first()).isEqualTo(AppSettings())
    }

    @Test fun `choosing map or editing settings does not grant consent and withdrawal persists`() = runTest {
        val store = MemoryStore()
        val repository = SettingsRepository(store)
        repository.setMapProvider("amap")
        repository.setAccuracy(5.0)
        assertThat(repository.settings.first().amapConsent).isFalse()
        repository.setAmapConsent(true)
        assertThat(SettingsRepository(store).settings.first().amapConsent).isTrue()
        repository.setAmapConsent(false)
        val reopened = SettingsRepository(store).settings.first()
        assertThat(reopened.amapConsent).isFalse()
        assertThat(reopened.mapProvider).isEqualTo("osm")
    }

    @Test fun `resetParametersToDefault restores simulation parameters atomically while keeping non parameter preferences`() = runTest {
        val store = MemoryStore()
        var writes = 0
        val countingStore = object : DataStore<Preferences> {
            override val data = store.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                writes++
                return store.updateData(transform)
            }
        }
        val repository = SettingsRepository(countingStore)
        repository.setEngine("xposed")
        repository.setTheme("dark")
        repository.setRouteSpeed(15.0)
        repository.setSineCurve(false)
        repository.setAccuracy(25.0)
        repository.setAltitude(1200.0)
        repository.setSatellites(36)
        repository.setInterval(200L)
        repository.setNetworkProviderToo(true)
        repository.setJitter(true, 12.0)
        repository.setStepCadence(180)

        writes = 0
        repository.resetParametersToDefault()

        assertThat(writes).isEqualTo(1)
        val reset = repository.settings.first()
        val defaults = AppSettings()
        assertThat(reset.engineId).isEqualTo("xposed")
        assertThat(reset.theme).isEqualTo("dark")
        assertThat(reset.routeSpeedMps).isEqualTo(defaults.routeSpeedMps)
        assertThat(reset.sineSpeedCurve).isEqualTo(defaults.sineSpeedCurve)
        assertThat(reset.gpsAccuracyM).isEqualTo(defaults.gpsAccuracyM)
        assertThat(reset.altitudeM).isEqualTo(defaults.altitudeM)
        assertThat(reset.satellites).isEqualTo(defaults.satellites)
        assertThat(reset.simIntervalMs).isEqualTo(defaults.simIntervalMs)
        assertThat(reset.networkProviderToo).isEqualTo(defaults.networkProviderToo)
        assertThat(reset.jitterEnabled).isEqualTo(defaults.jitterEnabled)
        assertThat(reset.jitterMeters).isEqualTo(defaults.jitterMeters)
        assertThat(reset.stepCadenceSpm).isEqualTo(defaults.stepCadenceSpm)
    }
}
