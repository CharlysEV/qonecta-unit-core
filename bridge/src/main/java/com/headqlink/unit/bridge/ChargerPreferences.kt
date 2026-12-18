package com.headqlink.unit.bridge

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Motor compartido de preferencias de cargadores (Qonecta Unit + Qonecta Companion):
 * - Redes de carga conocidas con 3 estados explícitos: Preferida (⭐), Normal (0) o Evitar (🚫).
 * - Priorización suave: prefiere tus redes/estaciones ⭐ sin bloquear la ruta si en ese tramo no hay ninguna (cae a Normal y avisa).
 * - Tarifas personalizadas por red (`€/kWh`) para estimar el coste real de cada parada.
 * - Marcas por estación concreta (`@lat,lon` con coincidencia <= 250 m), que prevalecen sobre la regla de red.
 */
object ChargerPreferences {

    const val STATE_AVOID = -1
    const val STATE_NORMAL = 0
    const val STATE_PREFERRED = 1

    const val SAME_STATION_KM = 0.25
    const val MAX_STATION_MARKS = 100
    const val MAX_FAVORITE_ROUTES = 30

    data class NetworkDef(
        val id: String,
        val label: String,
        val colorHex: Int,
        val defaultPriceEurKwh: Double,
        val tokens: List<String>,
    )

    val KNOWN_NETWORKS: List<NetworkDef> = listOf(
        NetworkDef("tesla", "Tesla Supercharger", 0xFFE31937.toInt(), 0.39, listOf("tesla", "supercharger")),
        NetworkDef("zunder", "Zunder", 0xFF00D4AA.toInt(), 0.45, listOf("zunder", "easycharger")),
        NetworkDef("ionity", "IONITY", 0xFF2E5BFF.toInt(), 0.39, listOf("ionity")),
        NetworkDef("iberdrola", "Iberdrola", 0xFF56B847.toInt(), 0.45, listOf("iberdrola")),
        NetworkDef("repsol", "Repsol / Waylet", 0xFFFF6D00.toInt(), 0.45, listOf("repsol", "waylet")),
        NetworkDef("endesa", "Endesa X Way", 0xFF0072CE.toInt(), 0.45, listOf("endesa", "enel")),
        NetworkDef("wenea", "Wenea", 0xFF00B8A9.toInt(), 0.49, listOf("wenea")),
        NetworkDef("moeve", "Moeve / Cepsa", 0xFF00A8E8.toInt(), 0.49, listOf("moeve", "cepsa")),
        NetworkDef("galp", "Galp", 0xFFFF7A00.toInt(), 0.49, listOf("galp")),
        NetworkDef("fastned", "Fastned", 0xFFFFC107.toInt(), 0.59, listOf("fastned")),
        NetworkDef("electra", "Electra", 0xFF4D6BFF.toInt(), 0.44, listOf("electra")),
        NetworkDef("allego", "Allego", 0xFF00B140.toInt(), 0.59, listOf("allego")),
        NetworkDef("powerdot", "Powerdot", 0xFFFFB300.toInt(), 0.49, listOf("powerdot")),
        NetworkDef("atlante", "Atlante", 0xFF1EC8A5.toInt(), 0.55, listOf("atlante")),
        NetworkDef("plenitude", "Plenitude / Be Charge", 0xFF009CDE.toInt(), 0.55, listOf("plenitude", "be charge", "becharge")),
        NetworkDef("lidl", "Lidl", 0xFF0050AA.toInt(), 0.39, listOf("lidl")),
    )

    data class StationMark(
        val id: String,
        val name: String,
        val operator: String,
        val lat: Double,
        val lon: Double,
        val state: Int,
    )

    data class FavoriteRoute(
        val id: String,
        val name: String,
        val destination: String,
        val lat: Double = Double.NaN,
        val lon: Double = Double.NaN,
        val stopName: String = "",
        val stopLat: Double = Double.NaN,
        val stopLon: Double = Double.NaN,
    ) {
        val hasCoords: Boolean get() = !lat.isNaN() && !lon.isNaN()
        val hasStopCoords: Boolean get() = !stopLat.isNaN() && !stopLon.isNaN()
    }

    data class Config(
        val networkStates: Map<String, Int> = emptyMap(),
        val networkPricesEur: Map<String, Double> = emptyMap(),
        val stationMarks: List<StationMark> = emptyList(),
        val favoriteRoutes: List<FavoriteRoute> = emptyList(),
        val updatedAtMs: Long = 0L,
    ) {
        val hasPreferredNetworks: Boolean
            get() = networkStates.values.any { it == STATE_PREFERRED } ||
                stationMarks.any { it.state == STATE_PREFERRED }

        val hasAnyCustomization: Boolean
            get() = networkStates.values.any { it != STATE_NORMAL } ||
                networkPricesEur.isNotEmpty() ||
                stationMarks.any { it.state != STATE_NORMAL } ||
                favoriteRoutes.isNotEmpty()

        fun toJson(): JSONObject = JSONObject().apply {
            val netObj = JSONObject()
            networkStates.forEach { (k, v) -> if (v != STATE_NORMAL) netObj.put(k, v) }
            put("networkStates", netObj)

            val priceObj = JSONObject()
            networkPricesEur.forEach { (k, v) -> if (v > 0.0 && !v.isNaN()) priceObj.put(k, v) }
            put("networkPricesEur", priceObj)

            val stArr = JSONArray()
            for (m in stationMarks.take(MAX_STATION_MARKS)) {
                stArr.put(
                    JSONObject()
                        .put("id", m.id)
                        .put("name", m.name)
                        .put("operator", m.operator)
                        .put("lat", m.lat)
                        .put("lon", m.lon)
                        .put("state", m.state),
                )
            }
            put("stationMarks", stArr)

            val routesArr = JSONArray()
            for (r in favoriteRoutes.take(MAX_FAVORITE_ROUTES)) {
                val ro = JSONObject()
                    .put("id", r.id)
                    .put("name", r.name)
                    .put("destination", r.destination)
                    .put("stopName", r.stopName)
                if (!r.lat.isNaN() && !r.lon.isNaN()) {
                    ro.put("lat", r.lat)
                    ro.put("lon", r.lon)
                }
                if (!r.stopLat.isNaN() && !r.stopLon.isNaN()) {
                    ro.put("stopLat", r.stopLat)
                    ro.put("stopLon", r.stopLon)
                }
                routesArr.put(ro)
            }
            put("favoriteRoutes", routesArr)
            put("updatedAtMs", updatedAtMs)
        }

        fun toJsonString(): String = toJson().toString()

        companion object {
            val EMPTY = Config()

            fun fromJson(o: JSONObject?): Config {
                if (o == null) return EMPTY
                val netStates = LinkedHashMap<String, Int>()
                o.optJSONObject("networkStates")?.let { ns ->
                    val keys = ns.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = ns.optInt(k, STATE_NORMAL)
                        if (v == STATE_PREFERRED || v == STATE_AVOID) {
                            netStates[k] = v
                        }
                    }
                }
                val prices = LinkedHashMap<String, Double>()
                o.optJSONObject("networkPricesEur")?.let { ps ->
                    val keys = ps.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = ps.optDouble(k, Double.NaN)
                        if (!v.isNaN() && v in 0.01..5.0) {
                            prices[k] = v
                        }
                    }
                }
                val marks = ArrayList<StationMark>()
                o.optJSONArray("stationMarks")?.let { arr ->
                    for (i in 0 until arr.length().coerceAtMost(MAX_STATION_MARKS)) {
                        val item = arr.optJSONObject(i) ?: continue
                        val lat = item.optDouble("lat", Double.NaN)
                        val lon = item.optDouble("lon", Double.NaN)
                        val st = item.optInt("state", STATE_NORMAL)
                        if (lat.isNaN() || lon.isNaN()) continue
                        if (st != STATE_PREFERRED && st != STATE_AVOID) continue
                        val id = item.optString("id", "").ifBlank { stationKey(lat, lon) }
                        marks.add(
                            StationMark(
                                id = id,
                                name = item.optString("name", ""),
                                operator = item.optString("operator", ""),
                                lat = lat,
                                lon = lon,
                                state = st,
                            ),
                        )
                    }
                }
                val routes = ArrayList<FavoriteRoute>()
                o.optJSONArray("favoriteRoutes")?.let { arr ->
                    for (i in 0 until arr.length().coerceAtMost(MAX_FAVORITE_ROUTES)) {
                        val item = arr.optJSONObject(i) ?: continue
                        val name = item.optString("name", "").trim()
                        val dest = item.optString("destination", "").trim()
                        if (name.isEmpty() && dest.isEmpty()) continue
                        val id = item.optString("id", "").ifBlank { "fav_${i}_${name.hashCode()}" }
                        routes.add(
                            FavoriteRoute(
                                id = id,
                                name = name.ifEmpty { dest },
                                destination = dest.ifEmpty { name },
                                lat = item.optDouble("lat", Double.NaN),
                                lon = item.optDouble("lon", Double.NaN),
                                stopName = item.optString("stopName", "").trim(),
                                stopLat = item.optDouble("stopLat", Double.NaN),
                                stopLon = item.optDouble("stopLon", Double.NaN),
                            ),
                        )
                    }
                }
                return Config(
                    networkStates = netStates,
                    networkPricesEur = prices,
                    stationMarks = marks,
                    favoriteRoutes = routes,
                    updatedAtMs = o.optLong("updatedAtMs", 0L),
                )
            }

            fun fromJsonString(raw: String?): Config {
                if (raw.isNullOrBlank()) return EMPTY
                return runCatching { fromJson(JSONObject(raw)) }.getOrDefault(EMPTY)
            }
        }
    }

    data class SelectionResult<T>(
        val selected: T?,
        val usedFallback: Boolean,
        val alternatives: List<T>,
    )

    fun stationKey(lat: Double, lon: Double): String =
        String.format(Locale.US, "@%.4f,%.4f", lat, lon)

    private fun normalizeText(s: String): String {
        if (s.isBlank()) return ""
        val decomposed = Normalizer.normalize(s, Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT)
    }

    fun detectNetworkId(operator: String, name: String): String? {
        val hay = "${normalizeText(operator)} ${normalizeText(name)}".trim()
        if (hay.isEmpty()) return null
        for (net in KNOWN_NETWORKS) {
            if (net.tokens.any { hay.contains(it) }) {
                return net.id
            }
        }
        return null
    }

    fun networkDef(id: String?): NetworkDef? =
        if (id.isNullOrBlank()) null else KNOWN_NETWORKS.firstOrNull { it.id == id }

    fun findStationMark(config: Config, lat: Double, lon: Double): StationMark? {
        if (config.stationMarks.isEmpty() || lat.isNaN() || lon.isNaN()) return null
        val key = stationKey(lat, lon)
        config.stationMarks.firstOrNull { it.id == key }?.let { return it }
        return config.stationMarks.firstOrNull { haversineKm(lat, lon, it.lat, it.lon) <= SAME_STATION_KM }
    }

    fun effectiveState(
        config: Config,
        lat: Double,
        lon: Double,
        operator: String,
        name: String,
    ): Int {
        findStationMark(config, lat, lon)?.let { return it.state }
        val netId = detectNetworkId(operator, name) ?: return STATE_NORMAL
        return config.networkStates[netId] ?: STATE_NORMAL
    }

    fun estimatedPriceEurKwh(
        config: Config,
        operator: String,
        name: String,
        fallbackDcEurKwh: Double,
    ): Double {
        val netId = detectNetworkId(operator, name)
        val custom = if (netId != null) config.networkPricesEur[netId] else null
        if (custom != null && !custom.isNaN() && custom > 0.0) return custom
        return fallbackDcEurKwh
    }

    fun scoreCharger(
        config: Config,
        powerKw: Double,
        operator: String,
        name: String,
        lat: Double,
        lon: Double,
    ): Double {
        val stMark = findStationMark(config, lat, lon)
        if (stMark != null) {
            return when (stMark.state) {
                STATE_AVOID -> Double.NEGATIVE_INFINITY
                STATE_PREFERRED -> 500.0 + powerKw
                else -> powerKw
            }
        }
        val netId = detectNetworkId(operator, name)
        val netState = if (netId != null) config.networkStates[netId] ?: STATE_NORMAL else STATE_NORMAL
        return when (netState) {
            STATE_AVOID -> Double.NEGATIVE_INFINITY
            STATE_PREFERRED -> 250.0 + powerKw
            else -> powerKw
        }
    }

    fun <T> rankAndSelect(
        items: List<T>,
        config: Config,
        latOf: (T) -> Double,
        lonOf: (T) -> Double,
        kwOf: (T) -> Double,
        opOf: (T) -> String,
        nameOf: (T) -> String,
    ): SelectionResult<T> {
        val scored = items.mapNotNull { item ->
            val lat = latOf(item)
            val lon = lonOf(item)
            val kw = kwOf(item)
            val op = opOf(item)
            val nm = nameOf(item)
            val score = scoreCharger(config, kw, op, nm, lat, lon)
            if (score.isInfinite() && score < 0) null else (item to score)
        }.sortedByDescending { it.second }

        val ranked = scored.map { it.first }
        val selected = ranked.firstOrNull()
        val usedFallback = selected != null &&
            config.hasPreferredNetworks &&
            effectiveState(config, latOf(selected), lonOf(selected), opOf(selected), nameOf(selected)) == STATE_NORMAL
        return SelectionResult(
            selected = selected,
            usedFallback = usedFallback,
            alternatives = ranked.drop(1),
        )
    }

    fun withNetworkState(cfg: Config, networkId: String, state: Int, nowMs: Long = System.currentTimeMillis()): Config {
        val next = LinkedHashMap(cfg.networkStates)
        if (state == STATE_PREFERRED || state == STATE_AVOID) {
            next[networkId] = state
        } else {
            next.remove(networkId)
        }
        return cfg.copy(networkStates = next, updatedAtMs = nowMs)
    }

    fun withNetworkPrice(cfg: Config, networkId: String, priceEurOrNull: Double?, nowMs: Long = System.currentTimeMillis()): Config {
        val next = LinkedHashMap(cfg.networkPricesEur)
        if (priceEurOrNull != null && !priceEurOrNull.isNaN() && priceEurOrNull in 0.01..5.0) {
            next[networkId] = priceEurOrNull
        } else {
            next.remove(networkId)
        }
        return cfg.copy(networkPricesEur = next, updatedAtMs = nowMs)
    }

    fun withStationMark(
        cfg: Config,
        name: String,
        operator: String,
        lat: Double,
        lon: Double,
        state: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Config {
        val key = stationKey(lat, lon)
        val filtered = cfg.stationMarks.filterNot {
            it.id == key || haversineKm(lat, lon, it.lat, it.lon) <= SAME_STATION_KM
        }.toMutableList()
        if (state == STATE_PREFERRED || state == STATE_AVOID) {
            filtered.add(0, StationMark(key, name, operator, lat, lon, state))
        }
        return cfg.copy(
            stationMarks = filtered.take(MAX_STATION_MARKS),
            updatedAtMs = nowMs,
        )
    }

    fun withSavedFavoriteRoute(
        cfg: Config,
        route: FavoriteRoute,
        nowMs: Long = System.currentTimeMillis(),
    ): Config {
        val cleanId = route.id.trim().ifBlank { "route_${nowMs}" }
        val normalized = route.copy(
            id = cleanId,
            name = route.name.trim().ifBlank { route.destination.trim() },
            destination = route.destination.trim().ifBlank { route.name.trim() },
            stopName = route.stopName.trim(),
        )
        val next = listOf(normalized) + cfg.favoriteRoutes.filterNot { it.id == cleanId }
        return cfg.copy(
            favoriteRoutes = next.take(MAX_FAVORITE_ROUTES),
            updatedAtMs = nowMs,
        )
    }

    fun withRemovedFavoriteRoute(
        cfg: Config,
        routeId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Config {
        return cfg.copy(
            favoriteRoutes = cfg.favoriteRoutes.filterNot { it.id == routeId },
            updatedAtMs = nowMs,
        )
    }

    private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val sinLat = sin(dLat / 2.0)
        val sinLon = sin(dLon / 2.0)
        val a = sinLat * sinLat + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sinLon * sinLon
        return 2.0 * r * atan2(sqrt(a), sqrt(max(0.0, 1.0 - a)))
    }
}
