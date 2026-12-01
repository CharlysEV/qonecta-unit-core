package com.shilapi.xcertplay.transport

import com.shilapi.xcertplay.airplay.AirPlayDisplaySettings
import org.junit.Assert.assertEquals
import org.junit.Test

class NcmUsbBridgeResyncTest {

    @Test
    fun findsNth16SignatureAfterLeadingNoiseOrPadBytes() {
        val frame = ByteArray(16) { (it + 1).toByte() }
        val block = Ntb16Codec.build(frame, sequence = 1)
        val noisy = byteArrayOf(0x00, 0x11, 0x22, 0x4e, 0x43, 0x00) + block

        val offset = NcmUsbBridge.findNth16SignatureOffset(noisy, noisy.size)
        assertEquals(6, offset)
        val parsed = Ntb16Codec.parse(noisy, offset, block.size)
        assertEquals(1, parsed.size)
        assertEquals(frame.toList(), parsed[0].toList())
    }

    @Test
    fun returnsMinusOneWhenSignatureAbsentOrIncomplete() {
        val partial = byteArrayOf(0x01, 0x02, 0x4e, 0x43, 0x4d)
        assertEquals(-1, NcmUsbBridge.findNth16SignatureOffset(partial, partial.size))
        assertEquals(-1, NcmUsbBridge.findNth16SignatureOffset(byteArrayOf(0x4e, 0x43), 2))
    }

    @Test
    fun carPlayDefaultFpsUses30FpsToAvoidWirelessLinkSaturation() {
        assertEquals(30, AirPlayDisplaySettings.DEFAULT_FPS)
    }
}
