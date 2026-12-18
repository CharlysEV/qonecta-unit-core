package com.andrerinas.openheadunit.aap

/**
 * Tells a double press of one steering-wheel key (forum #180: double click of the scroll wheel for
 * the voice assistant) from a single press, without losing the single press or a long press.
 *
 * Only the key the user picked as the double-press trigger goes through here, so every other key
 * keeps reaching the phone with no delay at all. For that one key a single press reaches the phone
 * [GAP_MS] after it is released, as a press and a release; a key held longer than [WINDOW_MS] is
 * forwarded as soon as that is known, so long presses keep working.
 *
 * Pure: the caller keeps the [State], feeds it the deduplicated key edges and calls [onTimer] at
 * [Result.timerAt]. Times are any monotonic millisecond clock.
 */
object DoublePressPolicy {

    /** How long a first press may be held and still be the first half of a double press. */
    const val WINDOW_MS = 320L

    /**
     * Gap allowed between the release of the first press and the second press. The car's media
     * routes deliver a click as a press and a release at the same instant, so there this is the whole
     * time between the two clicks: the 320 ms it used to be was shorter than a relaxed double click
     * of the wheel, which then counted as two single presses (forum #180).
     */
    const val GAP_MS = 500L

    /**
     * One button on the wheel, several key codes: the C10 hands its click to the media session as
     * pause() and, on the next click, play(), and other routes send PLAY_PAUSE or HEADSETHOOK. A
     * double click therefore arrives as two different codes, and must still count as one key.
     */
    private val PLAY_PAUSE_FAMILY = setOf(
        85,  // KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        79,  // KeyEvent.KEYCODE_HEADSETHOOK
        126, // KeyEvent.KEYCODE_MEDIA_PLAY
        127, // KeyEvent.KEYCODE_MEDIA_PAUSE
    )

    /** Whether [keyCode] is the key the user chose ([chosenKey], 0 = none) or its play/pause twin. */
    fun isTrigger(keyCode: Int, chosenKey: Int): Boolean =
        chosenKey != 0 &&
            (keyCode == chosenKey || (keyCode in PLAY_PAUSE_FAMILY && chosenKey in PLAY_PAUSE_FAMILY))

    /**
     * Duplicate window [KeyDebouncePolicy] uses for this key instead of its 300 ms, which would drop
     * the second press of a double press that comes with no downTime. One press reaching us by
     * several routes arrives well inside it; two human presses do not.
     */
    const val DEDUP_WINDOW_MS = 90L

    enum class Phase { IDLE, FIRST_HELD, WAITING_SECOND, SECOND_HELD, PASSTHROUGH_HELD }

    /** What reaches the phone: the key's own press or release, or the double-press action. */
    enum class Output { PRESS, RELEASE, DOUBLE }

    data class State(val phase: Phase = Phase.IDLE, val deadline: Long = 0L)

    data class Result(
        val state: State,
        val emit: List<Output> = emptyList(),
        /** When [onTimer] must run next, or null for no timer. */
        val timerAt: Long? = null,
    )

    fun onEdge(state: State, isPress: Boolean, now: Long): Result = when (state.phase) {
        Phase.IDLE ->
            if (isPress) firstPress(now) else Result(state) // stray release: nothing held
        Phase.FIRST_HELD ->
            if (isPress) Result(state, timerAt = state.deadline) // repeat of the held press
            else Result(State(Phase.WAITING_SECOND, now + GAP_MS), timerAt = now + GAP_MS)
        Phase.WAITING_SECOND ->
            when {
                !isPress -> Result(state, timerAt = state.deadline)
                now <= state.deadline -> Result(State(Phase.SECOND_HELD), listOf(Output.DOUBLE))
                else -> {
                    // The timer was late: the first tap was a single press, this is a new one.
                    val next = firstPress(now)
                    next.copy(emit = listOf(Output.PRESS, Output.RELEASE))
                }
            }
        Phase.SECOND_HELD ->
            if (isPress) Result(state) else Result(State())
        Phase.PASSTHROUGH_HELD ->
            if (isPress) Result(state) else Result(State(), listOf(Output.RELEASE))
    }

    fun onTimer(state: State, now: Long): Result = when (state.phase) {
        Phase.FIRST_HELD ->
            if (now < state.deadline) Result(state, timerAt = state.deadline)
            else Result(State(Phase.PASSTHROUGH_HELD), listOf(Output.PRESS)) // long press
        Phase.WAITING_SECOND ->
            if (now < state.deadline) Result(state, timerAt = state.deadline)
            else Result(State(), listOf(Output.PRESS, Output.RELEASE)) // single press
        else -> Result(state)
    }

    private fun firstPress(now: Long) =
        Result(State(Phase.FIRST_HELD, now + WINDOW_MS), timerAt = now + WINDOW_MS)
}
