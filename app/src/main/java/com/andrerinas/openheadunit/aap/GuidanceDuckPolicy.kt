package com.andrerinas.openheadunit.aap

/**
 * #143: con Android Auto inalámbrico la música llega con ~2 s de colchón (para no cortarse) y la voz del navegador
 * casi sin colchón. El móvil baja la música él mismo cuando habla el navegador, pero esa música ya bajada suena
 * segundos después que la voz: durante ese rato el navegador habla con la música a tope.
 *
 * Mientras llega la música ya bajada, la app la baja por su cuenta desde el primer paquete de voz.
 */
internal object GuidanceDuckPolicy {
    /** Sin voz durante este tiempo, el siguiente paquete es una frase nueva. */
    const val NEW_UTTERANCE_GAP_MS = 1500L

    /** Por debajo de este adelanto (cable) no se nota y no se toca nada. */
    const val MIN_LEAD_MS = 300

    const val MAX_LEAD_MS = 6000

    fun isNewUtterance(nowMs: Long, lastSpeechPacketMs: Long): Boolean =
        lastSpeechPacketMs <= 0L || nowMs - lastSpeechPacketMs > NEW_UTTERANCE_GAP_MS

    /**
     * Cuánto adelanta la voz a la música (ms): lo que la app debe mantener baja la música. 0 = nada que hacer.
     * [mediaPendingMs]/[speechPendingMs]: audio recibido y aún sin sonar en cada canal; -1 si no se sabe.
     */
    fun leadMs(mediaPendingMs: Int, speechPendingMs: Int): Int {
        if (mediaPendingMs < 0) return 0
        val lead = mediaPendingMs - speechPendingMs.coerceAtLeast(0)
        return if (lead < MIN_LEAD_MS) 0 else lead.coerceAtMost(MAX_LEAD_MS)
    }
}
