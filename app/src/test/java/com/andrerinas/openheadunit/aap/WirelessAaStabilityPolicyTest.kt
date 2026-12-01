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
        // 2400 ms at 48 kHz stereo = 460,800 bytes
        val floor2400 = AudioTrackWrapper.computeBufferSizeBytes(
            safeMin = 7680,
            multiplier = 1,
            sampleRateInHz = 48_000,
            bytesPerFrame = bytesPerFrame,
            minBufferDurationMs = 2400,
        )
        assertEquals(460_800, floor2400)
        assertEquals(0, floor2400 % bytesPerFrame)

        // 3200 ms at 48 kHz stereo = 614,400 bytes
        val floor3200 = AudioTrackWrapper.computeBufferSizeBytes(
            safeMin = 7680,
            multiplier = 8,
            sampleRateInHz = 48_000,
            bytesPerFrame = bytesPerFrame,
            minBufferDurationMs = 3200,
        )
        assertEquals(614_400, floor3200)
        assertEquals(0, floor3200 % bytesPerFrame)

        // Explicit larger multiplier (e.g. 64 * 10_000) caps safely at MAX_AUDIO_TRACK_BUFFER_BYTES (768 KB)
        val capped = AudioTrackWrapper.computeBufferSizeBytes(
            safeMin = 20_000,
            multiplier = 40,
            sampleRateInHz = 48_000,
            bytesPerFrame = bytesPerFrame,
            minBufferDurationMs = 3200,
        )
        assertEquals(AudioTrackWrapper.MAX_AUDIO_TRACK_BUFFER_BYTES, capped)
        assertEquals(768 * 1024, capped)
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

        // 500 ms @ 48 kHz stereo 16-bit = 96,000 bytes
        val pre500 = AudioTrackWrapper.computePreRollBytes(
            bufferSizeBytes = 460_800,
            sampleRateInHz = 48_000,
            bytesPerFrame = 4,
            preRollDurationMs = 500,
        )
        assertEquals(96_000, pre500)
        assertEquals(0, pre500 % 4)

        assertEquals(
            0,
            AudioTrackWrapper.computePreRollBytes(
                bufferSizeBytes = 460_800,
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
