package com.shilapi.xcertplay

import com.shilapi.xcertplay.orchestration.isRetryableCarPlayError
import com.shilapi.xcertplay.transport.IphoneUsbException
import com.shilapi.xcertplay.transport.LockdownPairingException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CarPlayErrorClassificationTest {

    @Test
    fun retryableError_stopsOnLockdownPasscodeOrTrustDenialOrVpnBlock() {
        val passwordError = LockdownPairingException.PasswordProtected
        assertFalse(
            isRetryableCarPlayError(passwordError, passwordError.message ?: ""),
        )

        val userDeniedError = LockdownPairingException.UserDeniedPairing
        assertFalse(
            isRetryableCarPlayError(userDeniedError, userDeniedError.message ?: ""),
        )

        val vpnEstablishNull = IOException("VpnService.establish returned null")
        assertFalse(
            isRetryableCarPlayError(vpnEstablishNull, vpnEstablishNull.message ?: ""),
        )

        val vpnRevoked = IOException("CarPlay VPN permission revoked")
        assertFalse(
            isRetryableCarPlayError(vpnRevoked, vpnRevoked.message ?: ""),
        )
    }

    @Test
    fun retryableError_continuesOnTransientUsbAndTunnelErrors() {
        val usbTransfer = IphoneUsbException.Protocol("CarPlay configuration request transferred -1 of 1 bytes")
        assertTrue(
            isRetryableCarPlayError(usbTransfer, usbTransfer.message ?: ""),
        )

        val tunnelClosed = IOException("Wireless iAP2 tunnel closed")
        assertTrue(
            isRetryableCarPlayError(tunnelClosed, tunnelClosed.message ?: ""),
        )
    }

    @Test
    fun classifyStage_separatesLockdownVpnAndUsbFailuresFromGenericInterrupted() {
        assertEquals(
            CarPlayStageCategory.UNLOCK_IPHONE,
            classifyCarPlayStage("Failed: The iPhone is password protected"),
        )
        assertEquals(
            CarPlayStageCategory.TRUST_IPHONE,
            classifyCarPlayStage("Failed: The user denied Lockdown pairing"),
        )
        assertEquals(
            CarPlayStageCategory.VPN_ERROR,
            classifyCarPlayStage("Failed: VpnService.establish returned null"),
        )
        assertEquals(
            CarPlayStageCategory.VPN_ERROR,
            classifyCarPlayStage("VPN consent was denied"),
        )
        assertEquals(
            CarPlayStageCategory.USB_DATA_ERROR,
            classifyCarPlayStage("Failed: CarPlay configuration request transferred -1 of 1 bytes"),
        )
        assertEquals(
            CarPlayStageCategory.USB_DATA_ERROR,
            classifyCarPlayStage("Failed: Android could not claim USBMUX interface 1"),
        )
        assertEquals(
            CarPlayStageCategory.INTERRUPTED,
            classifyCarPlayStage("Failed: something generic"),
        )
    }

    @Test
    fun extractStageDetail_keepsShortRedactedFailureDetailAndHidesProgressStages() {
        assertEquals(
            "CarPlay configuration request transferred -1 of 1 bytes",
            extractStageDetail("Failed: CarPlay configuration request transferred -1 of 1 bytes"),
        )
        assertNull(extractStageDetail("Discovering iPhone"))
        assertNotNull(extractStageDetail("Failed: VpnService.establish returned null"))
    }
}
