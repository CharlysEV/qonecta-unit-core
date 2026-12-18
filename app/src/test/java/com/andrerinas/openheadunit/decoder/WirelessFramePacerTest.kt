package com.andrerinas.openheadunit.decoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessFramePacerTest {

    private val ms = 1_000_000L

    /** Feeds frames that each become ready at their arrival and returns the planned releases. */
    private fun play(pacer: WirelessFramePacer, arrivalsMs: List<Long>): List<Long?> {
        var now = 0L
        return arrivalsMs.map { a ->
            now = maxOf(now, a * ms)
            val t = pacer.plan(a * ms, now)
            if (t != null) now = t
            t
        }
    }

    @Test
    fun steadyCadenceIsReleasedOnArrivalWithoutDelay() {
        val pacer = WirelessFramePacer()
        val arrivals = (0 until 100).map { 1_000L + it * 40L }
        val releases = play(pacer, arrivals)
        assertTrue(releases.all { it != null })
        // After warm-up the source cadence is learned and frames are not held back.
        assertTrue("delay ${pacer.lastDelayNs / ms}ms", pacer.lastDelayNs < 15 * ms)
        assertEquals(40.0, pacer.intervalNs / ms.toDouble(), 3.0)
    }

    @Test
    fun burstAfterRadioPauseIsSpacedOutInsteadOfSkipped() {
        val pacer = WirelessFramePacer()
        // 25 fps, then a 160 ms radio pause after which four frames arrive at once.
        val arrivals = (0 until 50).map { 1_000L + it * 40L }.toMutableList()
        val last = arrivals.last()
        arrivals += listOf(last + 160, last + 160, last + 161, last + 161)
        arrivals += (1..20).map { last + 161 + it * 40L }
        val releases = play(pacer, arrivals)

        assertTrue("no frame skipped", releases.all { it != null })
        val burst = releases.subList(50, 54).map { it!! }
        for (i in 1 until burst.size) {
            val gap = (burst[i] - burst[i - 1]) / ms
            assertTrue("burst frames spaced ($gap ms)", gap >= 30)
        }
    }

    @Test
    fun delayIsBoundedAndRecoversTowardTarget() {
        val pacer = WirelessFramePacer()
        val arrivals = (0 until 50).map { 1_000L + it * 40L }.toMutableList()
        val last = arrivals.last()
        // A long pause and a large burst: eight frames together.
        arrivals += List(8) { last + 190 }
        arrivals += (1..150).map { last + 190 + it * 40L }
        play(pacer, arrivals)
        assertTrue(
            "delay recovered to ${pacer.lastDelayNs / ms}ms",
            pacer.lastDelayNs <= WirelessFramePacer.DEFAULT_TARGET_DELAY_NS,
        )
    }

    @Test
    fun frameOlderThanMaxLatencyIsSkipped() {
        val pacer = WirelessFramePacer()
        assertNotNull(pacer.plan(1_000 * ms, 1_000 * ms))
        assertNull(pacer.plan(1_010 * ms, 1_300 * ms))
    }

    // --- Source clock: the phone's own timestamps ---

    /** Phone produces a frame every [periodMs]; [arrivalMs] gives each one's arrival at the car. */
    private fun playWithSource(pacer: WirelessFramePacer, periodMs: Long, arrivalMs: List<Long>): List<Long?> {
        var now = 0L
        return arrivalMs.mapIndexed { i, a ->
            now = maxOf(now, a * ms)
            val sourceUs = 5_000_000L + i * periodMs * 1000L
            val t = pacer.plan(a * ms, now, sourceUs)
            if (t != null) now = t
            t
        }
    }

    @Test
    fun sourceClockReproducesThePhoneSpacingThroughABurst() {
        val pacer = WirelessFramePacer()
        // Phone at 25 fps; arrivals regular, then a 120 ms radio stall releases four frames at once.
        val arrivals = (0 until 60).map { 1_000L + it * 40L }.toMutableList()
        val stallEnd = arrivals.last() + 40 + 120
        arrivals += listOf(stallEnd, stallEnd, stallEnd + 1, stallEnd + 1)
        arrivals += (1..30).map { stallEnd + 1 + it * 40L }
        val releases = playWithSource(pacer, 40, arrivals)

        assertTrue("no frame skipped", releases.all { it != null })
        assertTrue(pacer.usingSourceClock)
        // After the stall the four frames keep the phone's 40 ms spacing instead of clumping.
        val after = releases.subList(60, 66).map { it!! }
        for (i in 1 until after.size) {
            val gap = (after[i] - after[i - 1]) / ms
            assertTrue("gap $gap ms", gap in 30..50)
        }
    }

    @Test
    fun sourceClockDelayFollowsJitterWithinBounds() {
        val pacer = WirelessFramePacer()
        playWithSource(pacer, 40, (0 until 100).map { 1_000L + it * 40L })
        // Perfectly regular arrivals: the delay sits at its floor.
        assertEquals(WirelessFramePacer.MIN_SOURCE_DELAY_NS, pacer.sourceDelayNs)

        val jittery = WirelessFramePacer()
        val arrivals = (0 until 100).map { 1_000L + it * 40L + if (it % 10 == 0) 90L else 0L }
        playWithSource(jittery, 40, arrivals)
        assertTrue(jittery.sourceDelayNs > WirelessFramePacer.MIN_SOURCE_DELAY_NS)
        assertTrue(jittery.sourceDelayNs <= WirelessFramePacer.MAX_SOURCE_DELAY_NS)
    }

    @Test
    fun sourceTimestampGoingBackwardsRestartsTheMapping() {
        val pacer = WirelessFramePacer()
        playWithSource(pacer, 40, (0 until 30).map { 1_000L + it * 40L })
        // A new stream (phone restarted encoding) with an earlier clock must not be held back.
        val t = pacer.plan(3_000 * ms, 3_000 * ms, 1_000L)
        assertNotNull(t)
        assertTrue("released within the delay floor", t!! - 3_000 * ms <= WirelessFramePacer.MAX_SOURCE_DELAY_NS)
    }

    @Test
    fun withoutSourceTimestampTheEstimatedCadenceIsUsed() {
        val pacer = WirelessFramePacer()
        pacer.plan(1_000 * ms, 1_000 * ms, 0L)
        assertFalse(pacer.usingSourceClock)
    }

    @Test
    fun neverPlansBeforeNow() {
        val pacer = WirelessFramePacer()
        val t = pacer.plan(1_000 * ms, 1_050 * ms)
        assertNotNull(t)
        assertTrue(t!! >= 1_050 * ms)
    }

    @Test
    fun implausibleTimestampIsTreatedAsArrivingNow() {
        val pacer = WirelessFramePacer()
        // In the future, zero, and far in the past: none of these may be skipped as "too old".
        assertNotNull(pacer.plan(5_000 * ms, 1_000 * ms))
        assertNotNull(pacer.plan(0L, 1_100 * ms))
        assertNotNull(pacer.plan(1 * ms, 9_000 * ms))
    }

    @Test
    fun staticScreenPauseDoesNotDistortCadenceOrDelayTheNextFrame() {
        val pacer = WirelessFramePacer()
        play(pacer, (0 until 50).map { 1_000L + it * 40L })
        val before = pacer.intervalNs
        val t = pacer.plan(10_000 * ms, 10_000 * ms)
        assertEquals(10_000 * ms, t)
        assertEquals(before, pacer.intervalNs)
    }
}
