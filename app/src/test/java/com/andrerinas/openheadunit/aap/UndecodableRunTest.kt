package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #124: a USB stream that stopped decoding is dropped after a few messages, not after the phone resets USB. */
class UndecodableRunTest {

    @Test fun threeUndecodableInARowDropTheStream() {
        val run = AapReadRecoveryPolicy.UndecodableRun()
        assertFalse(run.record(false))
        assertFalse(run.record(false))
        assertTrue(run.record(false))
    }

    @Test fun aDecodedMessageStartsTheCountAgain() {
        val run = AapReadRecoveryPolicy.UndecodableRun()
        assertFalse(run.record(false))
        assertFalse(run.record(false))
        assertFalse(run.record(true))
        assertFalse(run.record(false))
        assertFalse(run.record(false))
        assertTrue(run.record(false))
    }

    @Test fun aHealthyStreamNeverDrops() {
        val run = AapReadRecoveryPolicy.UndecodableRun()
        repeat(10_000) { assertFalse(run.record(true)) }
    }
}
