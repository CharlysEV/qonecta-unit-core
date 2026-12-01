package com.shilapi.xcertplay

import com.shilapi.xcertplay.media.AndroidMediaSink
import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidMediaSinkAltScreenTest {

    @Test
    fun altScreenCallbacksDispatchOnlyWhenEnabled() {
        val disabledEvents = mutableListOf<Pair<Int, Boolean>>()
        val disabledSink = AndroidMediaSink(
            onScreenStreamActiveChanged = { type, active -> disabledEvents += type to active },
            alternateScreenEnabled = false,
        )
        disabledSink.onScreenStreamActive(111, true)
        disabledSink.onScreenStreamActive(111, false)
        assertEquals(emptyList<Pair<Int, Boolean>>(), disabledEvents)

        val enabledEvents = mutableListOf<Pair<Int, Boolean>>()
        val enabledSink = AndroidMediaSink(
            alternateVideoWidth = 720,
            alternateVideoHeight = 720,
            onScreenStreamActiveChanged = { type, active -> enabledEvents += type to active },
            alternateScreenEnabled = true,
        )
        enabledSink.onScreenStreamActive(111, true)
        enabledSink.onScreenStreamActive(111, false)
        assertEquals(listOf(111 to true, 111 to false), enabledEvents)
    }
}
