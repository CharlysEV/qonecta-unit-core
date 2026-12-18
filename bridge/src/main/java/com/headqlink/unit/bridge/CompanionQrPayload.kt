package com.headqlink.unit.bridge

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Codificador/decodificador puro de códigos QR de emparejamiento Qonecta Unit ↔ Companion.
 *
 * Formato compacto: `qonecta-pair://v1?code=123456&bt=Leapmotor%20C10&mac=AA:BB:...&ch=extended&ver=0.7.0-full`
 * También acepta un código PIN plano de 6 dígitos si el usuario pega o teclea solo el número.
 */
object CompanionQrPayload {

    private const val SCHEME_PREFIX = "qonecta-pair://v1?"
    private const val HTTPS_PREFIX = "https://qonecta.app/pair?"

    data class Payload(
        val pairCode: String,
        val btName: String = "",
        val btMac: String = "",
        val channel: String = "extended",
        val carVersion: String = "",
        val ips: List<String> = emptyList(),
    )

    fun encode(payload: Payload): String {
        val parts = mutableListOf<String>()
        parts += "code=${enc(payload.pairCode.trim())}"
        if (payload.btName.isNotBlank()) parts += "bt=${enc(payload.btName.trim())}"
        if (payload.btMac.isNotBlank()) parts += "mac=${enc(payload.btMac.trim())}"
        if (payload.channel.isNotBlank()) parts += "ch=${enc(payload.channel.trim())}"
        if (payload.carVersion.isNotBlank()) parts += "ver=${enc(payload.carVersion.trim())}"
        val cleanIps = payload.ips.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(4)
        if (cleanIps.isNotEmpty()) parts += "ip=${enc(cleanIps.joinToString(","))}"
        return SCHEME_PREFIX + parts.joinToString("&")
    }

    fun decode(raw: String): Payload? {
        val trimmed = raw.trim()
        if (trimmed.length == BridgeConstants.PAIR_CODE_LENGTH && trimmed.all { it.isDigit() }) {
            return Payload(pairCode = trimmed)
        }
        val query = when {
            trimmed.startsWith(SCHEME_PREFIX, ignoreCase = true) -> trimmed.substring(SCHEME_PREFIX.length)
            trimmed.startsWith(HTTPS_PREFIX, ignoreCase = true) -> trimmed.substring(HTTPS_PREFIX.length)
            else -> return null
        }
        val map = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq).trim().lowercase()
            val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault("")
            map[k] = v
        }
        val code = map["code"]?.trim().orEmpty()
        if (code.length != BridgeConstants.PAIR_CODE_LENGTH || !code.all { it.isDigit() }) return null
        val ips = map["ip"].orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.matches(Regex("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$")) }
            .distinct()
        return Payload(
            pairCode = code,
            btName = map["bt"].orEmpty(),
            btMac = map["mac"].orEmpty(),
            channel = map["ch"].orEmpty().ifBlank { "extended" },
            carVersion = map["ver"].orEmpty(),
            ips = ips,
        )
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
