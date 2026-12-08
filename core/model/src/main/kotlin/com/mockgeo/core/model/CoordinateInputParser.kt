package com.mockgeo.core.model

import kotlin.math.abs

/**
 * Parses user-supplied or clipboard coordinate strings into a (lat, lng) pair.
 *
 * Handles:
 * - Explicit labeled keys: `lat=39.9&lng=116.4`, `纬度: 39.9 经度: 116.4`, `北纬39.9 东经116.4`
 * - DMS / DDM formats: `39°54'15.1"N 116°24'26.6"E`, `39°54′15″N, 116°24′27″E`
 * - Map URLs: Google Maps (`@lat,lng` / `q=lat,lng`), `geo:lat,lng`, AMap (`position=lng,lat`), Baidu, Tencent
 * - Plain decimal pairs in either `lat, lng` or Chinese picker `lng, lat` order, ignoring stray street/version numbers.
 */
object CoordinateInputParser {
    data class Parsed(
        val lat: Double,
        val lng: Double,
        val swappedOrder: Boolean = false,
        /** Optional source datum hint: "wgs84", "gcj02", "bd09", or null if unspecified. */
        val detectedCoordSys: String? = null,
    )

    private val LABELED_LAT = Regex(
        """(?i)(?:(?:^|[^a-z])(?:d?lat(?:itude)?)["']?\s*[:：=]\s*|纬度\s*[:：=]?\s*|北纬\s*|南纬\s*)([-+]?\d+(?:\.\d+)?)(?:\s*°)?(?:\s*([NS]))?"""
    )
    private val LABELED_LNG = Regex(
        """(?i)(?:(?:^|[^a-z])(?:d?lng|d?lon(?:gitude)?)["']?\s*[:：=]\s*|经度\s*[:：=]?\s*|东经\s*|西经\s*)([-+]?\d+(?:\.\d+)?)(?:\s*°)?(?:\s*([EW]))?"""
    )
    private val HEMISPHERE_DECIMAL = Regex(
        """(?i)(?:(?<![a-z0-9])([NSEW])\s*(\d{1,3}(?:\.\d+\s*°?|\s*°))(?![a-z0-9.])|(?<![a-z0-9.\-])(\d{1,3}(?:\.\d+\s*°?|\s*°))\s*([NSEW])(?![a-z0-9]))"""
    )
    private val DMS_PART = Regex(
        """(?i)(?:([NSEW]|北纬|南纬|东经|西经)\s*)?(?<![0-9.])([-+]?)(\d{1,3})\s*[°度]\s*(\d{1,2}(?:\.\d+)?)\s*[′'’‘分](?:\s*(\d{1,2}(?:\.\d+)?)\s*(?:''|[″"”“秒]))?\s*([NSEW])?"""
    )
    private val DECIMAL_PAIR = Regex(
        """(?<![0-9.\-])([-+]?\d{1,3}\.\d+)\s*(?:[,，;]\s*|\s+)([-+]?\d{1,3}\.\d+)(?![0-9.])"""
    )
    private val EMBEDDED_ONE_DECIMAL_COMMA_PAIR = Regex(
        """(?<![0-9.\-])([-+]?\d{1,3}\.\d+)\s*[,，;]\s*([-+]?\d{1,3}(?:\.\d+)?)(?![0-9.])|(?<![0-9.\-])([-+]?\d{1,3}(?:\.\d+)?)\s*[,，;]\s*([-+]?\d{1,3}\.\d+)(?![0-9.])"""
    )
    private val PLAIN_COMMA_PAIR = Regex(
        """^\s*([-+]?\d{1,3}(?:\.\d+)?)\s*[,，;]\s*([-+]?\d{1,3}(?:\.\d+)?)\s*$"""
    )
    private val PLAIN_SPACE_PAIR = Regex(
        """^\s*([-+]?\d{1,3}(?:\.\d+)?)\s+([-+]?\d{1,3}(?:\.\d+)?)\s*$"""
    )

    fun parse(raw: String): Parsed? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 2_000) return null
        val hint = detectCoordSystem(text)
        // Normalize Unicode minus and decode common URL-encoded punctuation from share URLs.
        val normalized = text
            .replace('\u2212', '-')
            .replace("%2C", ",", ignoreCase = true)
            .replace("%20", " ", ignoreCase = true)
            .replace("%3A", ":", ignoreCase = true)
            .replace("%3D", "=", ignoreCase = true)
            .replace("%2B", "+", ignoreCase = true)
            .replace("%26", "&", ignoreCase = true)

        parseDms(normalized, hint)?.let { return it }
        parseLabeled(normalized, hint)?.let { return it }
        parseHemisphereDecimal(normalized, hint)?.let { return it }

        // Prefer explicit decimal pairs so leading street/version numbers like "东城区1号" or "v0.4.10" are skipped.
        for (match in DECIMAL_PAIR.findAll(normalized)) {
            val a = match.groupValues[1].toDoubleOrNull() ?: continue
            val b = match.groupValues[2].toDoubleOrNull() ?: continue
            resolvePair(a, b, hint)?.let { return it }
        }

        // Accept embedded comma-separated pairs only when at least one side has a decimal point,
        // preventing false positives on Chinese addresses like "建国路88, 12号" or "万达1,2号门".
        for (match in EMBEDDED_ONE_DECIMAL_COMMA_PAIR.findAll(normalized)) {
            val aStr = match.groupValues[1].ifEmpty { match.groupValues[3] }
            val bStr = match.groupValues[2].ifEmpty { match.groupValues[4] }
            val a = aStr.toDoubleOrNull() ?: continue
            val b = bStr.toDoubleOrNull() ?: continue
            resolvePair(a, b, hint)?.let { return it }
        }

        // Accept pure integer/decimal comma-separated pairs only when the whole string is the pair (e.g. "39, 116").
        PLAIN_COMMA_PAIR.matchEntire(normalized)?.let { match ->
            val a = match.groupValues[1].toDoubleOrNull()
            val b = match.groupValues[2].toDoubleOrNull()
            if (a != null && b != null) return resolvePair(a, b, hint)
        }

        // Finally accept a pure "lat lng" string of two numbers with nothing else around it.
        PLAIN_SPACE_PAIR.matchEntire(normalized)?.let { match ->
            val a = match.groupValues[1].toDoubleOrNull()
            val b = match.groupValues[2].toDoubleOrNull()
            if (a != null && b != null) return resolvePair(a, b, hint)
        }
        return null
    }

    private fun parseDms(text: String, hint: String?): Parsed? {
        val matches = DMS_PART.findAll(text).toList()
        if (matches.size < 2) return null
        var lat: Double? = null
        var lng: Double? = null
        val unlabeled = mutableListOf<Double>()
        for (m in matches) {
            val sign = m.groupValues[2]
            val deg = m.groupValues[3].toDoubleOrNull() ?: continue
            val min = m.groupValues[4].toDoubleOrNull() ?: continue
            val sec = m.groupValues[5].takeIf { it.isNotEmpty() }?.toDoubleOrNull() ?: 0.0
            if (min >= 60.0 || sec >= 60.0) continue
            val value = deg + min / 60.0 + sec / 3600.0
            val signedValue = if (sign == "-") -value else value
            val dir = (m.groupValues[1].ifEmpty { m.groupValues[6] }).uppercase()
            when (dir) {
                "N", "北纬" -> if (lat == null) lat = value
                "S", "南纬" -> if (lat == null) lat = -value
                "E", "东经" -> if (lng == null) lng = value
                "W", "西经" -> if (lng == null) lng = -value
                else -> unlabeled += signedValue
            }
        }
        if (lat != null && lng != null && validLatLng(lat, lng)) {
            return Parsed(lat, lng, swappedOrder = false, detectedCoordSys = hint)
        }
        if (unlabeled.size >= 2) return resolvePair(unlabeled[0], unlabeled[1], hint)
        return null
    }

    private fun parseLabeled(text: String, hint: String?): Parsed? {
        val latMatch = LABELED_LAT.find(text) ?: return null
        val lngMatch = LABELED_LNG.find(text) ?: return null
        var lat = latMatch.groupValues[1].toDoubleOrNull() ?: return null
        var lng = lngMatch.groupValues[1].toDoubleOrNull() ?: return null
        val latPrefix = latMatch.value
        val lngPrefix = lngMatch.value
        if (latPrefix.contains("南纬") || latMatch.groupValues[2].equals("S", ignoreCase = true)) lat = -abs(lat)
        if (lngPrefix.contains("西经") || lngMatch.groupValues[2].equals("W", ignoreCase = true)) lng = -abs(lng)
        if (!validLatLng(lat, lng)) return null
        return Parsed(lat, lng, swappedOrder = false, detectedCoordSys = hint)
    }

    private fun parseHemisphereDecimal(text: String, hint: String?): Parsed? {
        val matches = HEMISPHERE_DECIMAL.findAll(text).toList()
        if (matches.size < 2) return null
        var lat: Double? = null
        var lng: Double? = null
        for (m in matches) {
            val dir = (m.groupValues[1].ifEmpty { m.groupValues[4] }).uppercase()
            if (dir.isEmpty()) continue
            val rawNum = m.groupValues[2].ifEmpty { m.groupValues[3] }.replace("°", "").trim()
            val value = rawNum.toDoubleOrNull() ?: continue
            when (dir) {
                "N" -> if (lat == null) lat = value
                "S" -> if (lat == null) lat = -value
                "E" -> if (lng == null) lng = value
                "W" -> if (lng == null) lng = -value
            }
        }
        if (lat != null && lng != null && validLatLng(lat, lng)) {
            return Parsed(lat, lng, swappedOrder = false, detectedCoordSys = hint)
        }
        return null
    }

    private fun resolvePair(first: Double, second: Double, hint: String?): Parsed? {
        if (!first.isFinite() || !second.isFinite()) return null
        return when {
            abs(first) > 90.0 && abs(first) <= 180.0 && abs(second) <= 90.0 ->
                Parsed(second, first, swappedOrder = true, detectedCoordSys = hint)
            first in 72.0..136.0 && second in 3.0..54.0 ->
                Parsed(second, first, swappedOrder = true, detectedCoordSys = hint)
            abs(first) <= 90.0 && abs(second) <= 180.0 ->
                Parsed(first, second, swappedOrder = false, detectedCoordSys = hint)
            else -> null
        }
    }

    private fun detectCoordSystem(text: String): String? {
        val lower = text.lowercase()
        return when {
            "bd-09" in lower || "bd09" in lower -> "bd09"
            "gcj-02" in lower || "gcj02" in lower || "火星坐标" in text -> "gcj02"
            "wgs 84" in lower || "wgs84" in lower || "wgs-84" in lower -> "wgs84"
            "map.baidu.com" in lower || "api.map.baidu.com" in lower || "baidumap://" in lower ||
                "bdapp://" in lower || "百度" in text -> "bd09"
            "amap.com" in lower || "gaode.com" in lower || "amapuri://" in lower ||
                "androidamap://" in lower || "iosamap://" in lower ||
                "map.qq.com" in lower || "lbs.qq.com" in lower || "qqmap://" in lower ||
                "高德" in text || "腾讯" in text -> "gcj02"
            "google.com/maps" in lower || "maps.google." in lower || "openstreetmap.org" in lower ||
                "maps.apple.com" in lower -> "wgs84"
            else -> null
        }
    }

    private fun validLatLng(lat: Double, lng: Double): Boolean =
        lat.isFinite() && lng.isFinite() && lat in -90.0..90.0 && lng in -180.0..180.0
}
