package com.mockgeo.core.model

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CoordinateInputParserTest {

    @Test
    fun `parses plain lat lng and chinese picker lng lat pairs`() {
        val wgs = CoordinateInputParser.parse("39.904200, 116.407400")!!
        assertThat(wgs.lat).isWithin(1e-6).of(39.9042)
        assertThat(wgs.lng).isWithin(1e-6).of(116.4074)
        assertThat(wgs.swappedOrder).isFalse()

        val swapped = CoordinateInputParser.parse("116.397428，39.90923")!!
        assertThat(swapped.lat).isWithin(1e-6).of(39.90923)
        assertThat(swapped.lng).isWithin(1e-6).of(116.397428)
        assertThat(swapped.swappedOrder).isTrue()

        val xinjiang = CoordinateInputParser.parse("75.9938, 39.4677")!!
        assertThat(xinjiang.lat).isWithin(1e-6).of(39.4677)
        assertThat(xinjiang.lng).isWithin(1e-6).of(75.9938)
        assertThat(xinjiang.swappedOrder).isTrue()

        val southern = CoordinateInputParser.parse("-33.8688, 151.2093")!!
        assertThat(southern.lat).isWithin(1e-6).of(-33.8688)
        assertThat(southern.lng).isWithin(1e-6).of(151.2093)
        assertThat(southern.swappedOrder).isFalse()
    }

    @Test
    fun `ignores leading street numbers and version numbers`() {
        val address = CoordinateInputParser.parse("北京市东城区1号 116.397428, 39.90923")!!
        assertThat(address.lat).isWithin(1e-6).of(39.90923)
        assertThat(address.lng).isWithin(1e-6).of(116.397428)
        assertThat(address.swappedOrder).isTrue()

        val shared = CoordinateInputParser.parse("MockGeo v0.4.10\n39.904200, 116.407400 (WGS 84)")!!
        assertThat(shared.lat).isWithin(1e-6).of(39.9042)
        assertThat(shared.lng).isWithin(1e-6).of(116.4074)
        assertThat(shared.detectedCoordSys).isEqualTo("wgs84")

        val dated = CoordinateInputParser.parse("2026.12.08 39.9042, 116.4074")!!
        assertThat(dated.lat).isWithin(1e-6).of(39.9042)
        assertThat(dated.lng).isWithin(1e-6).of(116.4074)
    }

    @Test
    fun `parses map URLs and detects coordinate system`() {
        val amap = CoordinateInputParser.parse("https://uri.amap.com/marker?position=116.473195,39.993253&name=test")!!
        assertThat(amap.lat).isWithin(1e-6).of(39.993253)
        assertThat(amap.lng).isWithin(1e-6).of(116.473195)
        assertThat(amap.swappedOrder).isTrue()
        assertThat(amap.detectedCoordSys).isEqualTo("gcj02")

        val google = CoordinateInputParser.parse("https://www.google.com/maps/@39.9042,116.4074,15z")!!
        assertThat(google.lat).isWithin(1e-6).of(39.9042)
        assertThat(google.lng).isWithin(1e-6).of(116.4074)
        assertThat(google.detectedCoordSys).isEqualTo("wgs84")

        val baidu = CoordinateInputParser.parse("https://map.baidu.com/?lat=39.915&lng=116.404")!!
        assertThat(baidu.lat).isWithin(1e-6).of(39.915)
        assertThat(baidu.lng).isWithin(1e-6).of(116.404)
        assertThat(baidu.detectedCoordSys).isEqualTo("bd09")

        val geo = CoordinateInputParser.parse("geo:39.9042,-116.4074")!!
        assertThat(geo.lat).isWithin(1e-6).of(39.9042)
        assertThat(geo.lng).isWithin(1e-6).of(-116.4074)
    }

    @Test
    fun `parses labeled and DMS coordinate strings`() {
        val labeled = CoordinateInputParser.parse("纬度：39.9042 经度：116.4074")!!
        assertThat(labeled.lat).isWithin(1e-6).of(39.9042)
        assertThat(labeled.lng).isWithin(1e-6).of(116.4074)

        val cnHemisphere = CoordinateInputParser.parse("南纬33.8688 西经70.6693")!!
        assertThat(cnHemisphere.lat).isWithin(1e-6).of(-33.8688)
        assertThat(cnHemisphere.lng).isWithin(1e-6).of(-70.6693)

        val dms = CoordinateInputParser.parse("""39°54'15.1"N 116°24'26.6"E""")!!
        assertThat(dms.lat).isWithin(1e-4).of(39.904194)
        assertThat(dms.lng).isWithin(1e-4).of(116.407389)

        val dmsSouth = CoordinateInputParser.parse("33°52′08″S, 151°12′33″E")!!
        assertThat(dmsSouth.lat).isWithin(1e-4).of(-33.868889)
        assertThat(dmsSouth.lng).isWithin(1e-4).of(151.209167)

        val degHemisphere = CoordinateInputParser.parse("39.9042°N, 116.4074°E")!!
        assertThat(degHemisphere.lat).isWithin(1e-6).of(39.9042)
        assertThat(degHemisphere.lng).isWithin(1e-6).of(116.4074)
    }

    @Test
    fun `parses URL encoded commas JSON objects compact hemisphere and double apostrophe DMS`() {
        val encodedAmap = CoordinateInputParser.parse("https://uri.amap.com/marker?position=116.473195%2C39.993253&name=test")!!
        assertThat(encodedAmap.lat).isWithin(1e-6).of(39.993253)
        assertThat(encodedAmap.lng).isWithin(1e-6).of(116.473195)
        assertThat(encodedAmap.detectedCoordSys).isEqualTo("gcj02")

        val json = CoordinateInputParser.parse("""{"lat": 39.9042, "lng": 116.4074}""")!!
        assertThat(json.lat).isWithin(1e-6).of(39.9042)
        assertThat(json.lng).isWithin(1e-6).of(116.4074)

        val compactHemi = CoordinateInputParser.parse("39.9042N 116.4074E")!!
        assertThat(compactHemi.lat).isWithin(1e-6).of(39.9042)
        assertThat(compactHemi.lng).isWithin(1e-6).of(116.4074)

        val prefixHemi = CoordinateInputParser.parse("N39.9042 E116.4074")!!
        assertThat(prefixHemi.lat).isWithin(1e-6).of(39.9042)
        assertThat(prefixHemi.lng).isWithin(1e-6).of(116.4074)

        val doubleApostropheDms = CoordinateInputParser.parse("39°54'15.1''N 116°24'26.6''E")!!
        assertThat(doubleApostropheDms.lat).isWithin(1e-4).of(39.904194)
        assertThat(doubleApostropheDms.lng).isWithin(1e-4).of(116.407389)

        val tencent = CoordinateInputParser.parse("https://lbs.qq.com/tool/getpoint?coord=39.9042,116.4074")!!
        assertThat(tencent.detectedCoordSys).isEqualTo("gcj02")

        val bareInt = CoordinateInputParser.parse("39, 116")!!
        assertThat(bareInt.lat).isEqualTo(39.0)
        assertThat(bareInt.lng).isEqualTo(116.0)
    }

    @Test
    fun `parses signed negative DMS and app map URI schemes`() {
        val negDms = CoordinateInputParser.parse("""-39°54'15" -116°24'26"""")!!
        assertThat(negDms.lat).isWithin(1e-4).of(-39.904167)
        assertThat(negDms.lng).isWithin(1e-4).of(-116.407222)
        assertThat(negDms.swappedOrder).isFalse()

        val negDmsComma = CoordinateInputParser.parse("-33°52′08″, 151°12′33″")!!
        assertThat(negDmsComma.lat).isWithin(1e-4).of(-33.868889)
        assertThat(negDmsComma.lng).isWithin(1e-4).of(151.209167)

        val negDdm = CoordinateInputParser.parse("-33°52.13' -70°40.16'")!!
        assertThat(negDdm.lat).isWithin(1e-4).of(-33.868833)
        assertThat(negDdm.lng).isWithin(1e-4).of(-70.669333)

        val hyphenSep = CoordinateInputParser.parse("""39°54'15"N-116°24'26"E""")!!
        assertThat(hyphenSep.lat).isWithin(1e-4).of(39.904167)
        assertThat(hyphenSep.lng).isWithin(1e-4).of(116.407222)

        val amapUri = CoordinateInputParser.parse("amapuri://route/plan/?dlat=39.9042&dlon=116.4074&dev=0")!!
        assertThat(amapUri.lat).isWithin(1e-6).of(39.9042)
        assertThat(amapUri.lng).isWithin(1e-6).of(116.4074)
        assertThat(amapUri.detectedCoordSys).isEqualTo("gcj02")

        val androidAmap = CoordinateInputParser.parse("androidamap://viewMap?lat=31.2304&lon=121.4737")!!
        assertThat(androidAmap.detectedCoordSys).isEqualTo("gcj02")

        val baiduUri = CoordinateInputParser.parse("baidumap://map/marker?location=39.915,116.404&title=test")!!
        assertThat(baiduUri.lat).isWithin(1e-6).of(39.915)
        assertThat(baiduUri.lng).isWithin(1e-6).of(116.404)
        assertThat(baiduUri.detectedCoordSys).isEqualTo("bd09")

        val baiduExplicitGcj = CoordinateInputParser.parse("baidumap://map/marker?location=39.915,116.404&coord_type=gcj02")!!
        assertThat(baiduExplicitGcj.detectedCoordSys).isEqualTo("gcj02")

        val qqUri = CoordinateInputParser.parse("qqmap://map/marker?marker=coord:39.9042,116.4074;title:test")!!
        assertThat(qqUri.lat).isWithin(1e-6).of(39.9042)
        assertThat(qqUri.lng).isWithin(1e-6).of(116.4074)
        assertThat(qqUri.detectedCoordSys).isEqualTo("gcj02")

        val appleMaps = CoordinateInputParser.parse("https://maps.apple.com/?ll=37.3349,-122.0090&q=Apple%20Park")!!
        assertThat(appleMaps.lat).isWithin(1e-6).of(37.3349)
        assertThat(appleMaps.lng).isWithin(1e-6).of(-122.0090)
        assertThat(appleMaps.detectedCoordSys).isEqualTo("wgs84")

        // Negative zero degrees, Unicode minus (−), smart curly quotes, and URL-encoded '=' / ':'.
        val negZeroDms = CoordinateInputParser.parse("""-0°30'00" -0°15'00"""")!!
        assertThat(negZeroDms.lat).isWithin(1e-6).of(-0.5)
        assertThat(negZeroDms.lng).isWithin(1e-6).of(-0.25)

        val unicodeMinusDms = CoordinateInputParser.parse("\u221239°54'15\" \u2212116°24'26\"")!!
        assertThat(unicodeMinusDms.lat).isWithin(1e-4).of(-39.904167)
        assertThat(unicodeMinusDms.lng).isWithin(1e-4).of(-116.407222)

        val unicodeMinusDec = CoordinateInputParser.parse("\u221233.8688, \u221270.6693")!!
        assertThat(unicodeMinusDec.lat).isWithin(1e-6).of(-33.8688)
        assertThat(unicodeMinusDec.lng).isWithin(1e-6).of(-70.6693)

        val curlyQuotesDms = CoordinateInputParser.parse("39°54\u201915\u201dN 116°24\u201926\u201dE")!!
        assertThat(curlyQuotesDms.lat).isWithin(1e-4).of(39.904167)
        assertThat(curlyQuotesDms.lng).isWithin(1e-4).of(116.407222)

        val encodedLabeledAmap = CoordinateInputParser.parse("amapuri://viewMap?lat%3D39.9042%26lon%3D116.4074")!!
        assertThat(encodedLabeledAmap.lat).isWithin(1e-6).of(39.9042)
        assertThat(encodedLabeledAmap.lng).isWithin(1e-6).of(116.4074)
        assertThat(encodedLabeledAmap.detectedCoordSys).isEqualTo("gcj02")

        val encodedQq = CoordinateInputParser.parse("qqmap://map/marker?marker=coord%3A39.9042%2C116.4074")!!
        assertThat(encodedQq.lat).isWithin(1e-6).of(39.9042)
        assertThat(encodedQq.lng).isWithin(1e-6).of(116.4074)
        assertThat(encodedQq.detectedCoordSys).isEqualTo("gcj02")
    }

    @Test
    fun `rejects non coordinates dates address door numbers and highway codes`() {
        listOf(
            "",
            "   ",
            "上海外滩",
            "2026-12-08",
            "12-08",
            "13800138000",
            "91.0, 116.4",
            "39.9, 181.0",
            "建国路88, 12号",
            "万达广场1,2号门",
            "第1, 2期",
            "S20 E10",
            "N10 W20",
            "a".repeat(2500),
        ).forEach { sample ->
            assertThat(CoordinateInputParser.parse(sample)).isNull()
        }
    }

    @Test
    fun `SimConfig validates reportIntervalMs bounds`() {
        val p = LatLng(39.9, 116.4)
        assertThat(SimConfig(position = p, reportIntervalMs = 200L).reportIntervalMs).isEqualTo(200L)
        assertThat(SimConfig(position = p, reportIntervalMs = 5000L).reportIntervalMs).isEqualTo(5000L)
        assertThrows<IllegalArgumentException> { SimConfig(position = p, reportIntervalMs = 199L) }
        assertThrows<IllegalArgumentException> { SimConfig(position = p, reportIntervalMs = 5001L) }
    }
}
