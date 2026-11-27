package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.decoder.AudioTrackWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessAaStabilityPolicyTest {

    @Test
    fun mediaMinBufferFloorWidensOnlyForWirelessMediaAndWidensMoreOnCoexistence() {
        assertEquals(
            0,
            AapAudio.mediaMinBufferDurationMs(Channel.ID_AUD, isWireless = false, coexistenceWarningActive = false),
        )
        assertEquals(
            0,
            AapAudio.mediaMinBufferDurationMs(Channel.ID_AUD, isWireless = false, coexistenceWarningActive = true),
        )
        assertEquals(
            AapAudio.WIRELESS_MEDIA_MIN_BUFFER_MS,
            AapAudio.mediaMinBufferDurationMs(Channel.ID_AUD, isWireless = true, coexistenceWarningActive = false),
        )
        assertEquals(
            AapAudio.WIRELESS_COEX_MEDIA_MIN_BUFFER_MS,
            AapAudio.mediaMinBufferDurationMs(Channel.ID_AUD, isWireless = true, coexistenceWarningActive = true),
        )
        // Voice and navigation channels stay low-latency even over wireless.
        assertEquals(
            0,
            AapAudio.mediaMinBufferDurationMs(Channel.ID_AU1, isWireless = true, coexistenceWarningActive = true),
        )
        assertEquals(
            0,
            AapAudio.mediaMinBufferDurationMs(Channel.ID_AU2, isWireless = true, coexistenceWarningActive = true),
        )
    }

    @Test
    fun computeBufferSizeEnforcesFloorFrameAlignmentAndCeiling() {
        // 48 kHz stereo 16-bit PCM = 4 bytes/frame -> 192,000 bytes/sec
        val bytesPerFrame = 4
        val floor1200 = AudioTrackWrapper.computeBufferSizeBytes(
            safeMin = 7680,
            multiplier = 1,
            sampleRateInHz = 48_000,
            bytesPerFrame = bytesPerFrame,
            minBufferDurationMs = 1200,
        )
        assertEquals(230_400, floor1200)
        assertEquals(0, floor1200 % bytesPerFrame)

        // 1800 ms at 48 kHz stereo = 345,600 bytes
        val floor1800 = AudioTrackWrapper.computeBufferSizeBytes(
            safeMin = 7680,
            multiplier = 8,
            sampleRateInHz = 48_000,
            bytesPerFrame = bytesPerFrame,
            minBufferDurationMs = 1800,
        )
        assertEquals(345_600, floor1800)
        assertEquals(0, floor1800 % bytesPerFrame)

        // Explicit larger multiplier (e.g. 64 * 10_000) caps safely at MAX_AUDIO_TRACK_BUFFER_BYTES (512 KB)
        val capped = AudioTrackWrapper.computeBufferSizeBytes(
            safeMin = 20_000,
            multiplier = 40,
            sampleRateInHz = 48_000,
            bytesPerFrame = bytesPerFrame,
            minBufferDurationMs = 1800,
        )
        assertEquals(AudioTrackWrapper.MAX_AUDIO_TRACK_BUFFER_BYTES, capped)
        assertTrue(capped % bytesPerFrame == 0)
    }

    @Test
    fun mediaPreRollWidensForWirelessAndNeverExceedsHalfBuffer() {
        assertEquals(
            0,
            AapAudio.mediaPreRollDurationMs(Channel.ID_AUD, isWireless = false, coexistenceWarningActive = true),
        )
        assertEquals(
            0,
            AapAudio.mediaPreRollDurationMs(Channel.ID_AU1, isWireless = true, coexistenceWarningActive = true),
        )
        assertEquals(
            0,
            AapAudio.mediaPreRollDurationMs(Channel.ID_AU2, isWireless = true, coexistenceWarningActive = true),
        )
        assertEquals(
            AapAudio.WIRELESS_MEDIA_PREROLL_MS,
            AapAudio.mediaPreRollDurationMs(Channel.ID_AUD, isWireless = true, coexistenceWarningActive = false),
        )
        assertEquals(
            AapAudio.WIRELESS_COEX_MEDIA_PREROLL_MS,
            AapAudio.mediaPreRollDurationMs(Channel.ID_AUD, isWireless = true, coexistenceWarningActive = true),
        )

        // 240 ms @ 48 kHz stereo 16-bit = 46,080 bytes
        val pre240 = AudioTrackWrapper.computePreRollBytes(
            bufferSizeBytes = 230_400,
            sampleRateInHz = 48_000,
            bytesPerFrame = 4,
            preRollDurationMs = 240,
        )
        assertEquals(46_080, pre240)
        assertEquals(0, pre240 % 4)

        assertEquals(
            0,
            AudioTrackWrapper.computePreRollBytes(
                bufferSizeBytes = 230_400,
                sampleRateInHz = 48_000,
                bytesPerFrame = 4,
                preRollDurationMs = 0,
            ),
        )

        // Clamped safely to <= bufferSizeBytes / 2
        val clamped = AudioTrackWrapper.computePreRollBytes(
            bufferSizeBytes = 40_000,
            sampleRateInHz = 48_000,
            bytesPerFrame = 4,
            preRollDurationMs = 500,
        )
        assertTrue(clamped <= 20_000)
        assertEquals(0, clamped % 4)
    }
}
