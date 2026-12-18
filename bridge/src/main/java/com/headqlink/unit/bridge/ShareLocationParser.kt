package com.headqlink.unit.bridge

import java.net.URLDecoder

/**
 * Extrae destino compartido desde cualquier app Android (Google Maps, WhatsApp, Electromaps,
 * PlugShare, ABRP, enlaces `geo:` o texto con coordenadas) para enviarlo al coche.
 */
object ShareLocationParser {

    data class SharedDestination(
        val lat: Double = Double.NaN,
        val lon: Double = Double.NaN,
        val query: String = "",
        val label: String = "",
    ) {
        val hasCoordinates: Boolean
            get() = !lat.isNaN() && !lon.isNaN() && lat in -90.0..90.0 && lon in -180.0..180.0 && (lat != 0.0 || lon != 0.0)
    }

    private val GEO_URI_RE = Regex("""geo:\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val MAPS_AT_RE = Regex("""@(-?\d+\.\d+),(-?\d+\.\d+)""")
    private val MAPS_Q_COORD_RE = Regex("""[?&](?:q|ll|daddr|destination)=(-?\d+\.\d+)(?:%2C|,)(-?\d+\.\d+)""", RegexOption.IGNORE_CASE)
    private val MAPS_3D4D_RE = Regex("""!3d(-?\d+\.\d+)!4d(-?\d+\.\d+)""")
    private val PLAIN_COORDS_RE = Regex("""^\s*(-?\d{1,2}[.,]\d{3,})\s*[,;\s]\s*(-?\d{1,3}[.,]\d{3,})\s*$""")

    fun parse(rawTextOrUri: String, subject: String = ""): SharedDestination? {
        val raw = rawTextOrUri.trim()
        if (raw.isEmpty()) return null

        // 1. geo:lat,lon?q=lat,lon(Label)
        GEO_URI_RE.find(raw)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            val parenLabel = Regex("""\(([^)]+)\)""").find(raw)?.groupValues?.get(1)
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                .orEmpty()
            if (lat != null && lon != null && validCoord(lat, lon)) {
                return SharedDestination(lat = lat, lon = lon, label = parenLabel.ifBlank { subject.trim() })
            }
        }

        // 2. Google Maps !3dLAT!4dLON (exact pin, more accurate than viewport @lat,lon)
        MAPS_3D4D_RE.find(raw)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && validCoord(lat, lon)) {
                return SharedDestination(lat = lat, lon = lon, label = extractLabel(raw, subject))
            }
        }

        // 3. Query param ?q=lat,lon / ?ll=lat,lon / ?destination=lat,lon
        MAPS_Q_COORD_RE.find(raw)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && validCoord(lat, lon)) {
                return SharedDestination(lat = lat, lon = lon, label = extractLabel(raw, subject))
            }
        }

        // 4. Google Maps @lat,lon
        MAPS_AT_RE.find(raw)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && validCoord(lat, lon)) {
                return SharedDestination(lat = lat, lon = lon, label = extractLabel(raw, subject))
            }
        }

        // 5. Coordenadas directas ("40.4168, -3.7038" o "40,4168 -3,7038")
        PLAIN_COORDS_RE.find(raw)?.let { m ->
            val lat = m.groupValues[1].replace(',', '.').toDoubleOrNull()
            val lon = m.groupValues[2].replace(',', '.').toDoubleOrNull()
            if (lat != null && lon != null && validCoord(lat, lon)) {
                return SharedDestination(lat = lat, lon = lon, label = subject.trim())
            }
        }

        // 6. Texto libre o dirección compartida (quitando URLs cortas para quedarnos con el nombre si existe)
        val cleaned = raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("http://") && !it.startsWith("https://") }
            .joinToString(", ")
            .ifBlank { subject.trim() }
            .ifBlank { raw }
        return SharedDestination(query = cleaned.take(160), label = subject.trim().ifBlank { cleaned.take(80) })
    }

    private fun extractLabel(raw: String, subject: String): String {
        if (subject.isNotBlank()) return subject.trim().take(80)
        val firstNonUrl = raw.lines().firstOrNull { line ->
            val t = line.trim()
            t.isNotEmpty() && !t.startsWith("http://") && !t.startsWith("https://") && !t.startsWith("geo:")
        }
        return firstNonUrl?.trim()?.take(80).orEmpty()
    }

    private fun validCoord(lat: Double, lon: Double): Boolean =
        lat in -90.0..90.0 && lon in -180.0..180.0 && (lat != 0.0 || lon != 0.0)
}
