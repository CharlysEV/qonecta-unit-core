package com.shilapi.xcertplay

/**
 * A change in the CarPlay surface's size while a session runs: ignored (the session keeps its size) when the split view
 * shrinks the picture or the orientation stays the same; only a real rotation restarts CarPlay.
 *
 * #136 (Christian, 11/12): the ignored size was still remembered as the screen's size, so after a reconnection CarPlay
 * came back at the split box's size, 1273x612 instead of 2448x1176, and stayed small in full screen.
 */
internal object CarPlayDisplayJitter {
    fun ignore(sessionActive: Boolean, splitActive: Boolean, previousW: Int, previousH: Int, newW: Int, newH: Int): Boolean =
        sessionActive && (splitActive || (previousW > previousH) == (newW > newH))
}
