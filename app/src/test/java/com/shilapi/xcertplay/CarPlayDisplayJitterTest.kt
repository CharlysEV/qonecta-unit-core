package com.shilapi.xcertplay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayDisplayJitterTest {
    @Test
    fun theSplitBoxIsNotANewScreen() {
        // #136: in split view the surface shrinks to 1273x612; the session goes on at 2448x1176.
        assertTrue(CarPlayDisplayJitter.ignore(true, true, 2448, 1176, 1273, 612))
        assertTrue(CarPlayDisplayJitter.ignore(true, false, 2448, 1176, 2472, 810))
        // A real rotation restarts it; without a session there is nothing to keep.
        assertFalse(CarPlayDisplayJitter.ignore(true, false, 2448, 1176, 1176, 2448))
        assertFalse(CarPlayDisplayJitter.ignore(false, true, 2448, 1176, 1273, 612))
    }
}
