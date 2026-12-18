package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #143: por Wi-Fi Direct la voz del navegador adelanta a la música; la Unit+ baja la música ese rato. */
class GuidanceDuckPolicyTest {
    @Test
    fun wirelessCushionGivesTheLeadToHold() {
        // Música con 2,1 s en cola, voz con 0,1 s: la voz suena 2 s antes que la música ya bajada.
        assertEquals(2000, GuidanceDuckPolicy.leadMs(mediaPendingMs = 2100, speechPendingMs = 100))
    }

    @Test
    fun cableOrNoMusicNeedsNothing() {
        assertEquals(0, GuidanceDuckPolicy.leadMs(mediaPendingMs = 180, speechPendingMs = 60))
        assertEquals(0, GuidanceDuckPolicy.leadMs(mediaPendingMs = -1, speechPendingMs = 60))
    }

    @Test
    fun leadIsCapped() {
        assertEquals(GuidanceDuckPolicy.MAX_LEAD_MS, GuidanceDuckPolicy.leadMs(mediaPendingMs = 20_000, speechPendingMs = -1))
    }

    @Test
    fun onlyTheFirstPacketOfAPhraseCounts() {
        assertTrue(GuidanceDuckPolicy.isNewUtterance(nowMs = 10_000, lastSpeechPacketMs = 0))
        assertFalse(GuidanceDuckPolicy.isNewUtterance(nowMs = 10_040, lastSpeechPacketMs = 10_000))
        assertTrue(GuidanceDuckPolicy.isNewUtterance(nowMs = 12_000, lastSpeechPacketMs = 10_000))
    }
}

/** #143: el colchón de la música por Wi‑Fi lo elige el conductor; Auto mantiene lo de antes. */
class WirelessCushionChoiceTest {
    @Test
    fun autoKeepsTheProtection() {
        assertEquals(AapAudio.WIRELESS_MEDIA_PREROLL_MS,
            AapAudio.mediaPreRollDurationMs(Channel.ID_AUD, isWireless = true, coexistenceWarningActive = false, userCushionMs = -1))
        assertEquals(AapAudio.WIRELESS_COEX_MEDIA_MIN_BUFFER_MS,
            AapAudio.mediaMinBufferDurationMs(Channel.ID_AUD, isWireless = true, coexistenceWarningActive = true, userCushionMs = -1))
    }

    @Test
    fun driverChoiceWinsEvenWithCoexistenceWarning() {
        assertEquals(500, AapAudio.mediaPreRollDurationMs(Channel.ID_AUD, true, true, userCushionMs = 500))
        assertEquals(1000, AapAudio.mediaMinBufferDurationMs(Channel.ID_AUD, true, true, userCushionMs = 500))
        assertEquals(0, AapAudio.mediaPreRollDurationMs(Channel.ID_AUD, true, false, userCushionMs = 0))
        assertEquals(0, AapAudio.mediaMinBufferDurationMs(Channel.ID_AUD, true, false, userCushionMs = 0))
    }

    @Test
    fun cableAndSpeechChannelsNeverGetACushion() {
        assertEquals(0, AapAudio.mediaPreRollDurationMs(Channel.ID_AUD, isWireless = false, coexistenceWarningActive = false, userCushionMs = 3000))
        assertEquals(0, AapAudio.mediaPreRollDurationMs(Channel.ID_AU2, isWireless = true, coexistenceWarningActive = false, userCushionMs = 3000))
    }
}
