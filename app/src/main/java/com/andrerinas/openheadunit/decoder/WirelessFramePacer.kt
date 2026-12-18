package com.andrerinas.openheadunit.decoder

/**
 * Small adaptive jitter buffer for Wi-Fi projection.
 *
 * Over Wi-Fi the phone's frames reach the head unit in bursts: a radio pause, then several frames
 * at once. The low-latency path keeps only the newest frames of a burst and discards the rest,
 * which is right for USB (frames arrive evenly) but turns every Wi-Fi burst into a visible jump.
 *
 * Two ways to play a burst out evenly:
 *
 * - **Source clock** (preferred): Android Auto stamps every video frame with the phone's own
 *   timestamp. Each frame is released at `source time + offset`, where the offset is the smallest
 *   transit seen recently (best case, followed slowly so clock drift cannot accumulate) plus a
 *   playout delay sized to the jitter actually observed. Frames then appear with exactly the
 *   spacing the phone produced them with, however they arrived - including the irregular cadence
 *   of a screen that only partly moves.
 * - **Estimated cadence** (fallback, no timestamp): frames are spaced at the measured mean interval.
 *
 * Either way the delay is capped at [maxLatencyNs]; a frame later than that is skipped so the
 * picture never drifts behind the phone. Times are System.nanoTime() values; [plan] returns the
 * moment to release the frame, never earlier than now nor before the previous one, or null to skip.
 */
internal class WirelessFramePacer(
    private val targetDelayNs: Long = DEFAULT_TARGET_DELAY_NS,
    private val maxLatencyNs: Long = DEFAULT_MAX_LATENCY_NS,
) {
    companion object {
        const val DEFAULT_TARGET_DELAY_NS = 80_000_000L
        const val DEFAULT_MAX_LATENCY_NS = 250_000_000L
        private const val INITIAL_INTERVAL_NS = 33_333_333L
        private const val MIN_INTERVAL_NS = 1_000_000_000L / 60
        private const val MAX_INTERVAL_NS = 1_000_000_000L / 15
        // A gap longer than this is the phone pausing a static screen, not jitter.
        private const val MAX_CADENCE_GAP_NS = 250_000_000L
        // An arrival this far from now is a timestamp the codec did not carry through.
        private const val MAX_PLAUSIBLE_AGE_NS = 2_000_000_000L
        private const val CATCH_UP_NUM = 9L
        private const val CATCH_UP_DEN = 10L

        // Source-clock mode.
        /** A source timestamp jumping more than this (or backwards) restarts the clock mapping. */
        private const val SOURCE_DISCONTINUITY_NS = 5_000_000_000L
        /** The best-case transit may rise by this per second of arrivals, to follow clock drift. */
        private const val DRIFT_CREEP_PER_S_NS = 2_000_000L
        /** Playout delay bounds; the delay itself follows the jitter observed. */
        const val MIN_SOURCE_DELAY_NS = 40_000_000L
        const val MAX_SOURCE_DELAY_NS = 180_000_000L
        private const val JITTER_MARGIN_NS = 15_000_000L
        /** Per-frame decay of the jitter estimate (about a 5 s memory at 25 fps). */
        private const val JITTER_DECAY_NUM = 127L
        private const val JITTER_DECAY_DEN = 128L
    }

    /** Current estimate of the phone's frame interval (fallback mode). */
    var intervalNs = INITIAL_INTERVAL_NS
        private set

    /** Delay between arrival and release of the last planned frame. */
    var lastDelayNs = 0L
        private set

    /** Jitter estimate in source-clock mode: how much later than best case frames arrive. */
    var jitterNs = 0L
        private set

    /** Whether the last frame was paced by the phone's timestamp. */
    var usingSourceClock = false
        private set

    private var lastArrivalNs = 0L
    private var lastReleaseNs = 0L

    private var minTransitNs = Long.MIN_VALUE
    private var lastSourceNs = Long.MIN_VALUE
    private var lastSourceArrivalNs = 0L

    fun reset() {
        intervalNs = INITIAL_INTERVAL_NS
        lastDelayNs = 0L
        lastArrivalNs = 0L
        lastReleaseNs = 0L
        jitterNs = 0L
        usingSourceClock = false
        resetSourceClock()
    }

    private fun resetSourceClock() {
        minTransitNs = Long.MIN_VALUE
        lastSourceNs = Long.MIN_VALUE
        lastSourceArrivalNs = 0L
    }

    /** Current playout delay in source-clock mode. */
    val sourceDelayNs: Long
        get() = (jitterNs + JITTER_MARGIN_NS).coerceIn(MIN_SOURCE_DELAY_NS, MAX_SOURCE_DELAY_NS)

    fun plan(arrivalNs: Long, nowNs: Long, sourceUs: Long = 0L): Long? {
        val arrival = if (arrivalNs <= 0L || arrivalNs > nowNs || nowNs - arrivalNs > MAX_PLAUSIBLE_AGE_NS) {
            nowNs
        } else {
            arrivalNs
        }

        // The cadence estimate is kept current in both modes, so a fallback starts warm.
        if (lastArrivalNs != 0L) {
            val delta = arrival - lastArrivalNs
            if (delta in 0..MAX_CADENCE_GAP_NS) intervalNs = (intervalNs * 15 + delta) / 16
        }
        if (arrival > lastArrivalNs) lastArrivalNs = arrival

        if (nowNs - arrival > maxLatencyNs) {
            // Already too late to show without drifting behind the phone: skip to catch up.
            return null
        }

        val target = if (sourceUs > 0L) {
            usingSourceClock = true
            planFromSource(sourceUs * 1000L, arrival)
        } else {
            usingSourceClock = false
            planFromCadence(arrival, nowNs)
        }
        val release = maxOf(target, nowNs, lastReleaseNs).coerceAtMost(maxOf(nowNs, arrival + maxLatencyNs))
        lastReleaseNs = release
        lastDelayNs = release - arrival
        return release
    }

    private fun planFromSource(sourceNs: Long, arrival: Long): Long {
        val transit = arrival - sourceNs
        val discontinuous = lastSourceNs == Long.MIN_VALUE ||
            sourceNs < lastSourceNs ||
            sourceNs - lastSourceNs > SOURCE_DISCONTINUITY_NS
        if (discontinuous) {
            minTransitNs = transit
            jitterNs = 0L
        } else {
            val elapsed = (arrival - lastSourceArrivalNs).coerceAtLeast(0L)
            val creep = elapsed * DRIFT_CREEP_PER_S_NS / 1_000_000_000L
            minTransitNs = minOf(minTransitNs + creep, transit)
            val lateness = transit - minTransitNs
            jitterNs = maxOf(lateness, jitterNs * JITTER_DECAY_NUM / JITTER_DECAY_DEN)
        }
        lastSourceNs = sourceNs
        lastSourceArrivalNs = arrival
        return sourceNs + minTransitNs + sourceDelayNs
    }

    private fun planFromCadence(arrival: Long, nowNs: Long): Long {
        val interval = intervalNs.coerceIn(MIN_INTERVAL_NS, MAX_INTERVAL_NS)
        return if (lastReleaseNs == 0L || nowNs - lastReleaseNs > MAX_CADENCE_GAP_NS) {
            nowNs
        } else {
            val aboveTarget = lastReleaseNs + interval - arrival > targetDelayNs
            val step = if (aboveTarget) interval * CATCH_UP_NUM / CATCH_UP_DEN else interval
            maxOf(nowNs, lastReleaseNs + step)
        }
    }
}
