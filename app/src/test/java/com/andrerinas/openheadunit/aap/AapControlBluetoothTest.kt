package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.utils.BluetoothHelper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AapControlBluetoothTest {

    @Test
    fun sanitizeBluetoothMacNormalizesAndRejectsSentinels() {
        assertEquals("AA:BB:CC:11:22:33", BluetoothHelper.sanitizeBluetoothMac(" aa-bb-cc-11-22-33 "))
        assertEquals("12:34:56:78:9A:BC", BluetoothHelper.sanitizeBluetoothMac("12:34:56:78:9a:bc"))
        assertNull(BluetoothHelper.sanitizeBluetoothMac("02:00:00:00:00:00"))
        assertNull(BluetoothHelper.sanitizeBluetoothMac("00:00:00:00:00:00"))
        assertNull(BluetoothHelper.sanitizeBluetoothMac("ff:ff:ff:ff:ff:ff"))
        assertNull(BluetoothHelper.sanitizeBluetoothMac(""))
        assertNull(BluetoothHelper.sanitizeBluetoothMac("not-a-mac"))
    }

    @Test
    fun rawFrameAndBluetoothResponsesAreProperlyFramed() {
        val sent = mutableListOf<AapMessage>()
        val ctrl = AapControlBluetooth { sent += it }

        ctrl.execute(AapMessage.raw(Channel.ID_BTH, AapControlBluetooth.MSG_PAIRING_REQUEST, byteArrayOf(0x08, 0x04)))
        assertEquals(1, sent.size)
        val pairingResp = sent[0]
        assertEquals(Channel.ID_BTH, pairingResp.channel)
        assertEquals(AapControlBluetooth.MSG_PAIRING_RESPONSE, pairingResp.type)
        // 4-byte AAP header + 2-byte msgType + 4-byte payload = 10 bytes; frame len = 6
        assertEquals(10, pairingResp.size)
        assertArrayEquals(byteArrayOf(0x08, 0x01, 0x10, 0x01), pairingResp.data.copyOfRange(6, 10))

        ctrl.execute(AapMessage.raw(Channel.ID_BTH, AapControlBluetooth.MSG_AUTH_DATA, byteArrayOf()))
        assertEquals(2, sent.size)
        val authResp = sent[1]
        assertEquals(Channel.ID_BTH, authResp.channel)
        assertEquals(AapControlBluetooth.MSG_AUTH_RESULT, authResp.type)
        assertEquals(8, authResp.size)
        assertArrayEquals(byteArrayOf(0x08, 0x00), authResp.data.copyOfRange(6, 8))
    }
}
