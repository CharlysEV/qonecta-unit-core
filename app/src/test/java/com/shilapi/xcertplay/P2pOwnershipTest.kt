package com.shilapi.xcertplay

import com.shilapi.xcertplay.network.P2pOwnership
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pOwnershipTest {
    private val prefix = P2pOwnership.prefix("com.tencent.qqmusiccar", "scoped-device-id")

    @Test
    fun reclaimsRecordedCarPlaySsid() {
        assertTrue(
            P2pOwnership.canReclaim(
                isOwner = true,
                ssid = "DIRECT-custom-carplay",
                recorded = "DIRECT-custom-carplay",
                prefix = prefix,
            ),
        )
    }

    @Test
    fun reclaimsCarPlayScopedPrefixWithoutRecordedSsid() {
        assertTrue(
            P2pOwnership.canReclaim(
                isOwner = true,
                ssid = "${prefix}A1b2",
                recorded = null,
                prefix = prefix,
            ),
        )
    }

    @Test
    fun reclaimsOwnAndroidAutoRecordedGroupDuringHandoff() {
        assertTrue(
            P2pOwnership.canReclaim(
                isOwner = true,
                ssid = "DIRECT-8S-Android_354b",
                recorded = null,
                prefix = prefix,
                additionalRecorded = "DIRECT-8S-Android_354b",
            ),
        )
    }

    @Test
    fun refusesForeignSsidAndNonOwnerGroups() {
        assertFalse(
            P2pOwnership.canReclaim(
                isOwner = true,
                ssid = "DIRECT-99-OtherApp",
                recorded = "DIRECT-custom-carplay",
                prefix = prefix,
                additionalRecorded = "DIRECT-8S-Android_354b",
            ),
        )
        assertFalse(
            P2pOwnership.canReclaim(
                isOwner = false,
                ssid = "DIRECT-8S-Android_354b",
                recorded = null,
                prefix = prefix,
                additionalRecorded = "DIRECT-8S-Android_354b",
            ),
        )
        assertFalse(
            P2pOwnership.canReclaim(
                isOwner = true,
                ssid = "DIRECT-99-OtherApp",
                recorded = null,
                prefix = prefix,
                additionalRecorded = "",
            ),
        )
    }
}
