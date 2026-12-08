package com.mockgeo.app.geo

import com.google.common.truth.Truth.assertThat
import com.mockgeo.core.model.CoordinateTransform
import com.mockgeo.core.model.LatLng
import org.junit.jupiter.api.Test

class AmapKeyStoreTest {

    @Test
    fun `gcj02ToWgs84 achieves sub 5cm round trip across Chinese cities`() {
        val cities = listOf(
            LatLng(39.9087, 116.3975), // Beijing
            LatLng(31.2304, 121.4737), // Shanghai
            LatLng(22.5431, 114.0579), // Shenzhen
            LatLng(30.5728, 104.0668), // Chengdu
            LatLng(20.0442, 110.1999), // Haikou
        )
        for (wgs in cities) {
            val gcj = CoordinateTransform.wgsToGcj(wgs)
            val recovered = AmapKeyStore.gcj02ToWgs84(gcj.lat, gcj.lng)
            assertThat(wgs.distanceTo(recovered)).isLessThan(0.05)
        }
    }

    @Test
    fun `gcj02ToWgs84 leaves coordinates outside China bounding box unchanged`() {
        val nyc = LatLng(40.7128, -74.0060)
        assertThat(AmapKeyStore.gcj02ToWgs84(nyc.lat, nyc.lng)).isEqualTo(nyc)
    }

    @Test
    fun `bd09ToWgs84 converts Beijing Tiananmen reference accurately`() {
        // Known BD-09 coordinate for Tiananmen (~39.915119, 116.403963 -> WGS-84 ~39.9073, 116.3913)
        val wgs = AmapKeyStore.bd09ToWgs84(39.915119, 116.403963)
        assertThat(wgs.lat).isWithin(0.002).of(39.9075)
        assertThat(wgs.lng).isWithin(0.002).of(116.3913)
    }

    @Test
    fun `bd09ToWgs84 handles extreme pole and antimeridian bounds without throwing`() {
        val northPole = AmapKeyStore.bd09ToWgs84(90.0, 180.0)
        assertThat(northPole.lat).isIn(com.google.common.collect.Range.closed(-90.0, 90.0))
        assertThat(northPole.lng).isIn(com.google.common.collect.Range.closed(-180.0, 180.0))

        val southPole = AmapKeyStore.bd09ToWgs84(-90.0, -180.0)
        assertThat(southPole.lat).isIn(com.google.common.collect.Range.closed(-90.0, 90.0))
        assertThat(southPole.lng).isIn(com.google.common.collect.Range.closed(-180.0, 180.0))
    }

    @Test
    fun `parseCoordinateText delegates to smart parser`() {
        val parsed = AmapKeyStore.parseCoordinateText("北京市1号 116.397428, 39.90923")!!
        assertThat(parsed.first).isWithin(1e-6).of(39.90923)
        assertThat(parsed.second).isWithin(1e-6).of(116.397428)
        assertThat(parsed.third).isTrue()
    }
}
