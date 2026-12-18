package com.shilapi.xcertplay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #167: the cluster's CarPlay stayed in the previous look; a change is sent once, only when it is new. */
class CarPlayNightFollowerTest {
    @Test
    fun onlyANewLookIsSent() {
        assertTrue(CarPlayNightFollower.needsSend(null, true))
        assertTrue(CarPlayNightFollower.needsSend(false, true))
        assertTrue(CarPlayNightFollower.needsSend(true, false))
        assertFalse(CarPlayNightFollower.needsSend(true, true))
    }
}
