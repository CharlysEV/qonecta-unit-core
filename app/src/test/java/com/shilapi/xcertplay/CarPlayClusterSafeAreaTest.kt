package com.shilapi.xcertplay

import com.shilapi.xcertplay.airplay.AirPlayInsets
import com.shilapi.xcertplay.airplay.CarPlayClusterSafeArea
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayClusterSafeAreaTest {
    @Test
    fun defaultLeavesOutTheStripPushedPastTheRightEdge() {
        assertEquals(AirPlayInsets(top = 144, bottom = 72, left = 0, right = 80), CarPlayClusterSafeArea.forMarker(0, 0))
    }

    @Test
    fun arrowsLeftBringTheStripBackUntilNothingIsCut() {
        assertEquals(40, CarPlayClusterSafeArea.forMarker(-1, 0).right)
        assertEquals(0, CarPlayClusterSafeArea.forMarker(-2, 0).right)
        assertEquals(0, CarPlayClusterSafeArea.forMarker(-12, 0).right)
    }

    @Test
    fun arrowsDownCutTheBottomAndUpCutTheTop() {
        val down = CarPlayClusterSafeArea.forMarker(0, 4)
        assertEquals(72 + 100, down.bottom)
        assertEquals(144, down.top)
        val up = CarPlayClusterSafeArea.forMarker(0, -4)
        assertEquals(72, up.bottom)
        assertEquals(144 + 100, up.top)
    }

    @Test
    fun extremesKeepHalfTheSquareSafe() {
        for (x in -12..12) for (y in -12..12) {
            val s = CarPlayClusterSafeArea.forMarker(x, y)
            assertTrue(s.left + s.right <= CarPlayClusterSafeArea.SIZE / 2)
            assertTrue(s.top <= CarPlayClusterSafeArea.SIZE / 2 && s.bottom <= CarPlayClusterSafeArea.SIZE / 2)
            assertTrue(s.top + s.bottom < CarPlayClusterSafeArea.SIZE)
        }
    }
}
