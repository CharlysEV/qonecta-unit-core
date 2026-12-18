package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSearchPolicyTest {

    @Test
    fun `a pinned favourite is the only projection that starts on its own`() {
        assertTrue(AutoSearchPolicy.mayAutoStartAndroidAuto("aa", "carplay"))
        assertFalse(AutoSearchPolicy.mayAutoStartCarPlay("aa", "carplay"))
        assertTrue(AutoSearchPolicy.mayAutoStartCarPlay("carplay", "aa"))
        assertFalse(AutoSearchPolicy.mayAutoStartAndroidAuto("carplay", "aa"))
    }

    /** #95: an iPhone-only car must not bring up the Android Auto Wi-Fi Direct group at start. */
    @Test
    fun `with Last as favourite the protocol used last decides`() {
        assertFalse(AutoSearchPolicy.mayAutoStartAndroidAuto("last", "carplay"))
        assertTrue(AutoSearchPolicy.mayAutoStartCarPlay("last", "carplay"))
        assertTrue(AutoSearchPolicy.mayAutoStartAndroidAuto("last", "aa"))
        assertFalse(AutoSearchPolicy.mayAutoStartCarPlay("last", "aa"))
    }

    @Test
    fun `with Car as favourite the protocol used last decides`() {
        assertTrue(AutoSearchPolicy.mayAutoStartAndroidAuto("car", "aa"))
        assertTrue(AutoSearchPolicy.mayAutoStartCarPlay("car", "carplay"))
    }

    /** #192: the phone stays on the car's Bluetooth until Connect is tapped. */
    @Test
    fun `automatic connection off keeps wireless Android Auto down`() {
        assertFalse(AutoSearchPolicy.mayAutoStartAndroidAuto("aa", "aa", autoConnectWireless = false))
        assertTrue(AutoSearchPolicy.mayAutoStartAndroidAuto("aa", "aa", autoConnectWireless = true))
        assertFalse(AutoSearchPolicy.mayAutoStartAndroidAuto("carplay", "aa", autoConnectWireless = true))
    }

    @Test
    fun `a dropped session listens again only with automatic connection on`() {
        assertTrue(AutoSearchPolicy.mayRearmAfterDrop(isUserExit = false, suppressed = false, autoConnectWireless = true))
        assertFalse(AutoSearchPolicy.mayRearmAfterDrop(isUserExit = false, suppressed = false, autoConnectWireless = false))
        assertFalse(AutoSearchPolicy.mayRearmAfterDrop(isUserExit = true, suppressed = false, autoConnectWireless = true))
        assertFalse(AutoSearchPolicy.mayRearmAfterDrop(isUserExit = false, suppressed = true, autoConnectWireless = true))
    }
}
