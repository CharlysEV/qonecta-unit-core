package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.DoublePressPolicy.Output
import com.andrerinas.openheadunit.aap.DoublePressPolicy.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DoublePressPolicyTest {

    private val w = DoublePressPolicy.WINDOW_MS
    private val gap = DoublePressPolicy.GAP_MS

    /** Drives the policy the way CommManager does, firing the timer when it is due. */
    private class Key {
        var state = DoublePressPolicy.State()
        var timerAt: Long? = null
        val sent = mutableListOf<Pair<Output, Long>>()

        private fun apply(r: DoublePressPolicy.Result, now: Long) {
            state = r.state
            timerAt = r.timerAt
            r.emit.forEach { sent.add(it to now) }
        }

        /** Runs any timer due up to [now], then delivers the edge at [now]. */
        fun edge(isPress: Boolean, now: Long) {
            advance(now)
            apply(DoublePressPolicy.onEdge(state, isPress, now), now)
        }

        fun advance(now: Long) {
            while (true) {
                val at = timerAt ?: return
                if (at > now) return
                apply(DoublePressPolicy.onTimer(state, at), at)
            }
        }

        fun outputs() = sent.map { it.first }
    }

    @Test
    fun `single short press reaches the phone once the window has passed`() {
        val k = Key()
        k.edge(true, 0)
        k.edge(false, 100)
        assertEquals(emptyList<Output>(), k.outputs())
        k.advance(100 + gap)
        assertEquals(listOf(Output.PRESS, Output.RELEASE), k.outputs())
        assertEquals(100 + gap, k.sent.first().second)
        assertEquals(Phase.IDLE, k.state.phase)
        assertNull(k.timerAt)
    }

    @Test
    fun `double press fires the assistant and never the single action`() {
        val k = Key()
        k.edge(true, 0)
        k.edge(false, 80)
        k.edge(true, 250)
        k.edge(false, 330)
        k.advance(5_000)
        assertEquals(listOf(Output.DOUBLE), k.outputs())
        assertEquals(Phase.IDLE, k.state.phase)
    }

    @Test
    fun `second press after the window counts as two single presses`() {
        val k = Key()
        k.edge(true, 0)
        k.edge(false, 80)
        k.edge(true, 80 + gap + 50)
        k.edge(false, 80 + gap + 120)
        k.advance(10_000)
        assertEquals(
            listOf(Output.PRESS, Output.RELEASE, Output.PRESS, Output.RELEASE),
            k.outputs()
        )
    }

    @Test
    fun `late timer still replays the first tap before a new press`() {
        // The handler did not run: the second press arrives with the window already over.
        var state = DoublePressPolicy.onEdge(DoublePressPolicy.State(), true, 0).state
        state = DoublePressPolicy.onEdge(state, false, 50).state
        val r = DoublePressPolicy.onEdge(state, true, 50 + gap + 1)
        assertEquals(listOf(Output.PRESS, Output.RELEASE), r.emit)
        assertEquals(Phase.FIRST_HELD, r.state.phase)
    }

    @Test
    fun `long press is forwarded while still held and released on release`() {
        val k = Key()
        k.edge(true, 0)
        k.advance(w)
        assertEquals(listOf(Output.PRESS), k.outputs())
        k.edge(false, 1_500)
        assertEquals(listOf(Output.PRESS, Output.RELEASE), k.outputs())
        assertEquals(1_500L, k.sent.last().second)
        assertEquals(Phase.IDLE, k.state.phase)
    }

    @Test
    fun `repeated press edges while held do not count as a second press`() {
        val k = Key()
        k.edge(true, 0)
        k.edge(true, 30) // key repeat / second delivery route
        k.edge(false, 90)
        k.advance(10_000)
        assertEquals(listOf(Output.PRESS, Output.RELEASE), k.outputs())
    }

    @Test
    fun `stray release with nothing held emits nothing`() {
        val k = Key()
        k.edge(false, 0)
        k.advance(10_000)
        assertEquals(emptyList<Output>(), k.outputs())
        assertEquals(Phase.IDLE, k.state.phase)
    }

    @Test
    fun `early timer is rescheduled instead of acting`() {
        val first = DoublePressPolicy.onEdge(DoublePressPolicy.State(), true, 0)
        val early = DoublePressPolicy.onTimer(first.state, w - 1)
        assertEquals(emptyList<Output>(), early.emit)
        assertEquals(first.timerAt, early.timerAt)
    }

    @Test
    fun `double press without downTime survives deduplication but route duplicates do not`() {
        // Broadcast routes carry no downTime: KeyDebouncePolicy only has its time window.
        var dedup = KeyDebouncePolicy.KeyState()
        val k = Key()
        fun deliver(isPress: Boolean, now: Long) {
            val d = KeyDebouncePolicy.decide(dedup, isPress, null, false, now,
                windowMs = DoublePressPolicy.DEDUP_WINDOW_MS)
            dedup = d.state
            if (d.forward) k.edge(isPress, now)
        }
        deliver(true, 0)
        deliver(true, 15)   // same press by a second route
        deliver(false, 90)
        deliver(false, 100) // its release by the second route
        deliver(true, 200)  // the real second press, under the default 300 ms window
        deliver(false, 280)
        k.advance(10_000)
        assertEquals(listOf(Output.DOUBLE), k.outputs())
    }

    @Test
    fun `window is short enough not to make single presses feel slow`() {
        assert(DoublePressPolicy.WINDOW_MS in 250L..350L)
        assert(DoublePressPolicy.GAP_MS in 400L..600L)
    }

    @Test
    fun `clicks delivered as press and release together still make a double press`() {
        // The car's media routes: each click is a press and a release at the same instant, so the
        // whole time between two relaxed clicks (450 ms here) has to fit in the gap (forum #180).
        val k = Key()
        k.edge(true, 0)
        k.edge(false, 0)
        k.edge(true, 450)
        k.edge(false, 450)
        k.advance(10_000)
        assertEquals(listOf(Output.DOUBLE), k.outputs())
    }

    @Test
    fun `pause then play from the wheel are the same key`() {
        // C10: the wheel click reaches the media session as pause() and, on the next click, play().
        val pause = 127
        val play = 126
        assert(DoublePressPolicy.isTrigger(pause, pause))
        assert(DoublePressPolicy.isTrigger(play, pause))
        assert(DoublePressPolicy.isTrigger(85, play))
        assert(DoublePressPolicy.isTrigger(79, pause))
        // Next / previous are other buttons, and an unset key matches nothing.
        assert(!DoublePressPolicy.isTrigger(87, pause))
        assert(!DoublePressPolicy.isTrigger(pause, 0))
        assert(!DoublePressPolicy.isTrigger(0, 0))
        // A key outside the family only matches itself.
        assert(DoublePressPolicy.isTrigger(1005, 1005))
        assert(!DoublePressPolicy.isTrigger(play, 1005))
    }
}
