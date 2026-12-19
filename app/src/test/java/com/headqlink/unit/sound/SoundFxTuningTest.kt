package com.headqlink.unit.sound

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundFxTuningTest {
    private val flat = SoundFxTuning.Tune(IntArray(5), 0, 0, 0)

    @Test
    fun aFiveBandEqualizerAtTheNominalFrequenciesGetsTheCurveAsIs() {
        val road = SoundFxTuning.tuneFor(SoundFxTuning.Preset.ROAD, flat)
        val centers = SoundFxTuning.CURVE_HZ.map { it * 1000 }.toIntArray()
        assertArrayEquals(road.curveMb, SoundFxTuning.levelsFor(road.curveMb, centers, -1500, 1500))
    }

    @Test
    fun bandsBetweenPointsAreInterpolatedAndOutsideAreFlat() {
        val curve = intArrayOf(600, 0, 0, 0, 600)
        // Below 60 Hz and above 14 kHz: the end values; halfway (log) between 60 and 230 Hz: half.
        val mid = kotlin.math.sqrt(60.0 * 230.0)
        val levels = SoundFxTuning.levelsFor(curve, intArrayOf(30_000, (mid * 1000).toInt(), 20_000_000), -1500, 1500)
        assertEquals(600, levels[0])
        assertEquals(300, levels[1])
        assertEquals(600, levels[2])
    }

    @Test
    fun levelsAreClampedToWhatTheCarAccepts() {
        val levels = SoundFxTuning.levelsFor(intArrayOf(1200, 1200, -1200, 0, 0), intArrayOf(60_000, 230_000, 910_000), -900, 900)
        assertArrayEquals(intArrayOf(900, 900, -900), levels)
    }

    @Test
    fun everyPresetStaysWithinRangeAndNaturalChangesNothing() {
        SoundFxTuning.Preset.values().forEach { p ->
            val t = SoundFxTuning.tuneFor(p, flat)
            assertEquals(t, t.clamped())
        }
        val natural = SoundFxTuning.tuneFor(SoundFxTuning.Preset.NATURAL, flat)
        assertTrue(natural.curveMb.all { it == 0 } && natural.bass == 0 && natural.wide == 0 && natural.loudMb == 0)
    }

    @Test
    fun customIsClampedAndUnknownKeysFallBackToRoad() {
        val wild = SoundFxTuning.Tune(intArrayOf(5000, -5000, 0, 0, 0), 9999, -3, 4000)
        val t = SoundFxTuning.tuneFor(SoundFxTuning.Preset.CUSTOM, wild)
        assertEquals(1200, t.curveMb[0]); assertEquals(-1200, t.curveMb[1])
        assertEquals(1000, t.bass); assertEquals(0, t.wide); assertEquals(SoundFxTuning.LOUD_MAX_MB, t.loudMb)
        assertEquals(SoundFxTuning.Preset.ROAD, SoundFxTuning.Preset.of("nope"))
        assertEquals(SoundFxTuning.Preset.ROAD, SoundFxTuning.Preset.of(null))
    }
}
