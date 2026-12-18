package com.andrerinas.openheadunit.utils

import org.junit.Assert.assertTrue
import org.junit.Test

class CrashRecorderTest {

    @Test
    fun formatKeepsVersionThreadAndCause() {
        val error = IllegalStateException("split screen", NullPointerException("route plan"))
        val text = CrashRecorder.format("0.6.49-extended", "main", error, 0L)
        assertTrue(text, text.contains("v0.6.49-extended · thread=main"))
        assertTrue(text, text.contains("IllegalStateException: split screen"))
        assertTrue(text, text.contains("Caused by: java.lang.NullPointerException: route plan"))
    }
}
