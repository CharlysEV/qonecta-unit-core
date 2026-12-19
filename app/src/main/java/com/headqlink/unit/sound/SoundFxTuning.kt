package com.headqlink.unit.sound

import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * The sound of each preset as plain numbers, independent of the car: a curve on five nominal
 * frequencies (millibels, 100 mB = 1 dB) plus bass boost, stereo width (0..1000) and extra
 * loudness (mB). [levelsFor] then fits the curve to whatever bands the head unit's equalizer has.
 * Pure: unit-tested without Android.
 */
object SoundFxTuning {
    /** Nominal centres of the five curve points, in Hz. */
    val CURVE_HZ = intArrayOf(60, 230, 910, 3600, 14000)

    const val BAND_MIN_MB = -1200
    const val BAND_MAX_MB = 1200
    const val STRENGTH_MAX = 1000
    const val LOUD_MAX_MB = 800

    enum class Preset(val key: String) {
        ROAD("road"),
        BASS("bass"),
        VOICE("voice"),
        CONCERT("concert"),
        ROCK("rock"),
        NATURAL("natural"),
        CUSTOM("custom");

        companion object {
            fun of(key: String?): Preset = values().firstOrNull { it.key == key } ?: ROAD
        }
    }

    data class Tune(val curveMb: IntArray, val bass: Int, val wide: Int, val loudMb: Int) {
        override fun equals(other: Any?): Boolean =
            other is Tune && curveMb.contentEquals(other.curveMb) && bass == other.bass && wide == other.wide && loudMb == other.loudMb

        override fun hashCode(): Int = ((curveMb.contentHashCode() * 31 + bass) * 31 + wide) * 31 + loudMb

        /** Within the ranges every control accepts. */
        fun clamped(): Tune = Tune(
            IntArray(CURVE_HZ.size) { i -> curveMb.getOrElse(i) { 0 }.coerceIn(BAND_MIN_MB, BAND_MAX_MB) },
            bass.coerceIn(0, STRENGTH_MAX),
            wide.coerceIn(0, STRENGTH_MAX),
            loudMb.coerceIn(0, LOUD_MAX_MB),
        )
    }

    /**
     * Presets tuned for a car cabin: road and tyre noise mask the low end and the top, so most of
     * them lift both and leave the voices in the middle alone. «Road» is the default when the user
     * turns the improvements on, so the change is heard at once.
     */
    fun tuneFor(preset: Preset, custom: Tune): Tune = when (preset) {
        Preset.ROAD -> Tune(intArrayOf(450, 200, 0, 250, 350), bass = 350, wide = 250, loudMb = 300)
        Preset.BASS -> Tune(intArrayOf(700, 400, -100, 0, 150), bass = 650, wide = 150, loudMb = 150)
        Preset.VOICE -> Tune(intArrayOf(-300, -100, 300, 450, 100), bass = 0, wide = 0, loudMb = 250)
        Preset.CONCERT -> Tune(intArrayOf(350, 150, -150, 200, 450), bass = 250, wide = 750, loudMb = 150)
        Preset.ROCK -> Tune(intArrayOf(500, 250, -250, 250, 500), bass = 300, wide = 300, loudMb = 200)
        Preset.NATURAL -> Tune(IntArray(CURVE_HZ.size), bass = 0, wide = 0, loudMb = 0)
        Preset.CUSTOM -> custom.clamped()
    }

    /**
     * The level for each of the head unit's bands: the curve read at the band's centre, linear in
     * log-frequency between the five points and flat beyond the ends, then clamped to what the
     * equalizer accepts.
     */
    fun levelsFor(curveMb: IntArray, centersMilliHz: IntArray, minMb: Int, maxMb: Int): IntArray {
        val xs = DoubleArray(CURVE_HZ.size) { ln(CURVE_HZ[it].toDouble()) }
        return IntArray(centersMilliHz.size) { b ->
            val hz = (centersMilliHz[b] / 1000.0).coerceAtLeast(1.0)
            val x = ln(hz)
            val level = when {
                x <= xs.first() -> curveMb.first().toDouble()
                x >= xs.last() -> curveMb.last().toDouble()
                else -> {
                    val i = (0 until xs.size - 1).first { x <= xs[it + 1] }
                    val t = (x - xs[i]) / (xs[i + 1] - xs[i])
                    curveMb[i] + t * (curveMb[i + 1] - curveMb[i])
                }
            }
            level.roundToInt().coerceIn(minMb, maxMb)
        }
    }
}
