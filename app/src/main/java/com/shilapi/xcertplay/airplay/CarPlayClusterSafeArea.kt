package com.shilapi.xcertplay.airplay

/**
 * The CarPlay instrument-cluster stream is a 720x720 square drawn at the right edge of the cluster and pushed
 * 80 px + the user's arrows (40 px per step across, 25 px per step down; ClusterMapActivity) past it. What falls
 * outside the screen is cut, but the iPhone didn't know: Maps placed the car in a safe area that included the hidden
 * strip, so with a route (#161) it slid towards the cut edge. Here the safe area leaves the cut part out, so Maps keeps
 * the car inside what is really on screen. Read at connection time (/info): arrow changes apply on reconnect.
 */
object CarPlayClusterSafeArea {
    const val SIZE = 720
    private const val BASE_TOP = 144
    private const val BASE_BOTTOM = 72
    private const val BASE_SHIFT_X = 80
    private const val STEP_X = 40
    private const val STEP_Y = 25
    /** At least this much of the square stays in the safe area whatever the arrows say. */
    private const val MAX_CUT = SIZE / 2

    fun forMarker(markerX: Int, markerY: Int): AirPlayInsets {
        val shiftX = BASE_SHIFT_X + markerX * STEP_X
        val shiftY = markerY * STEP_Y
        val right = shiftX.coerceIn(0, MAX_CUT)
        val bottom = (BASE_BOTTOM + shiftY.coerceAtLeast(0)).coerceAtMost(MAX_CUT)
        val top = (BASE_TOP + (-shiftY).coerceAtLeast(0)).coerceAtMost(MAX_CUT)
        return AirPlayInsets(top = top, bottom = bottom, left = 0, right = right)
    }
}
