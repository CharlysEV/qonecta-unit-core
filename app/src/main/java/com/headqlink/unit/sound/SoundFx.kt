package com.headqlink.unit.sound

import android.content.Context
import android.content.SharedPreferences
import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import com.andrerinas.openheadunit.utils.AppLog
import java.util.concurrent.ConcurrentHashMap

/**
 * «Mejoras de sonido»: equalizer, bass, stereo width and extra loudness on the MUSIC that Qonecta
 * plays (Android Auto media channel and CarPlay media), never on navigation prompts or calls.
 *
 * Every music AudioTrack registers its session with [attach] and leaves with [release]; settings
 * changes call [apply] and take effect at once, without reconnecting. Off by default: while off no
 * effect is created. Effects the head unit does not have are skipped one by one (logged), so the
 * rest still work. Shared as is by Unit+ and Core.
 */
object SoundFx {
    private const val PREFS = "qu_sound_fx"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PRESET = "preset"
    private const val KEY_CURVE = "curve"
    private const val KEY_BASS = "bass"
    private const val KEY_WIDE = "wide"
    private const val KEY_LOUD = "loud"
    private const val PRIORITY = 1

    @Volatile private var prefs: SharedPreferences? = null

    private class Chain(val session: Int, val tag: String) {
        var eq: Equalizer? = null
        var bass: BassBoost? = null
        var wide: Virtualizer? = null
        var loud: LoudnessEnhancer? = null

        fun releaseEffects() {
            listOf(eq, bass, wide, loud).forEach { e -> runCatching { e?.release() } }
            eq = null; bass = null; wide = null; loud = null
        }
    }

    private val chains = ConcurrentHashMap<Int, Chain>()

    /** Call once from Application.onCreate. */
    fun init(context: Context) {
        if (prefs == null) prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    // ---- settings --------------------------------------------------------------------------

    /**
     * Off in CORE for now (19/12): turning it on lowered the volume from 200 % to 100 % in the car. It comes back once
     * it is proven in Unit+'s lab. Off here also means off for anyone who had turned it on.
     */
    val available: Boolean get() = false

    var enabled: Boolean
        get() = available && (prefs?.getBoolean(KEY_ENABLED, false) ?: false)
        set(value) { prefs?.edit()?.putBoolean(KEY_ENABLED, value)?.apply(); apply() }

    var preset: SoundFxTuning.Preset
        get() = SoundFxTuning.Preset.of(prefs?.getString(KEY_PRESET, null))
        set(value) { prefs?.edit()?.putString(KEY_PRESET, value.key)?.apply(); apply() }

    /** The hand-made sound (preset «Custom»); starts as a copy of «Road». */
    var custom: SoundFxTuning.Tune
        get() {
            val p = prefs ?: return SoundFxTuning.tuneFor(SoundFxTuning.Preset.ROAD, SoundFxTuning.Tune(IntArray(5), 0, 0, 0))
            val curve = p.getString(KEY_CURVE, null)?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
            if (curve == null || curve.size != SoundFxTuning.CURVE_HZ.size) {
                return SoundFxTuning.tuneFor(SoundFxTuning.Preset.ROAD, SoundFxTuning.Tune(IntArray(5), 0, 0, 0))
            }
            return SoundFxTuning.Tune(curve.toIntArray(), p.getInt(KEY_BASS, 0), p.getInt(KEY_WIDE, 0), p.getInt(KEY_LOUD, 0)).clamped()
        }
        set(value) {
            val t = value.clamped()
            prefs?.edit()
                ?.putString(KEY_CURVE, t.curveMb.joinToString(","))
                ?.putInt(KEY_BASS, t.bass)?.putInt(KEY_WIDE, t.wide)?.putInt(KEY_LOUD, t.loudMb)
                ?.apply()
            apply()
        }

    /** What is playing now: the chosen preset (or the custom sound). */
    fun currentTune(): SoundFxTuning.Tune = SoundFxTuning.tuneFor(preset, custom)

    // ---- sessions --------------------------------------------------------------------------

    /** A music AudioTrack started; [tag] says which one in the log («AA media», «CarPlay media»). */
    fun attach(sessionId: Int, tag: String) {
        if (sessionId <= 0) return
        val chain = Chain(sessionId, tag)
        chains.put(sessionId, chain)?.releaseEffects()
        applyTo(chain)
    }

    /** The AudioTrack of [sessionId] is going away: free its effects first. */
    fun release(sessionId: Int) {
        if (sessionId <= 0) return
        chains.remove(sessionId)?.releaseEffects()
    }

    /** Settings changed: re-tune every live music track (or remove the effects when turned off). */
    fun apply() {
        chains.values.forEach(::applyTo)
    }

    /** Whether the dummy HW-DSP equalizer should stay away: ours already holds the session. */
    fun ownsEqualizer(): Boolean = enabled

    @Synchronized
    private fun applyTo(chain: Chain) {
        if (!enabled) {
            chain.releaseEffects()
            return
        }
        val tune = currentTune()
        val notes = ArrayList<String>(4)
        // What the equalizer gave up to stay at or below 0 dB (SoundFxTuning.asCuts), returned as extra volume.
        var eqShift = 0
        // Equalizer: fit the curve to the head unit's own bands, as cuts only.
        runCatching {
            val eq = chain.eq ?: Equalizer(PRIORITY, chain.session).also { chain.eq = it }
            val bands = eq.numberOfBands.toInt()
            val range = eq.bandLevelRange
            val centers = IntArray(bands) { eq.getCenterFreq(it.toShort()) }
            val (levels, shift) = SoundFxTuning.asCuts(
                SoundFxTuning.levelsFor(tune.curveMb, centers, range[0].toInt(), range[1].toInt()),
            )
            levels.forEachIndexed { b, mb -> eq.setBandLevel(b.toShort(), mb.coerceAtLeast(range[0].toInt()).toShort()) }
            eq.enabled = true
            eqShift = shift
            notes += "eq=$bands bands (-${shift}mB)"
        }.onFailure { notes += "eq=no (${it.javaClass.simpleName})"; runCatching { chain.eq?.release() }; chain.eq = null }
        runCatching {
            if (tune.bass > 0) {
                val bb = chain.bass ?: BassBoost(PRIORITY, chain.session).also { chain.bass = it }
                if (bb.strengthSupported) bb.setStrength(tune.bass.toShort())
                bb.enabled = true
                notes += "bass=${tune.bass}"
            } else {
                runCatching { chain.bass?.release() }; chain.bass = null
            }
        }.onFailure { notes += "bass=no (${it.javaClass.simpleName})"; runCatching { chain.bass?.release() }; chain.bass = null }
        runCatching {
            if (tune.wide > 0) {
                val v = chain.wide ?: Virtualizer(PRIORITY, chain.session).also { chain.wide = it }
                if (v.strengthSupported) v.setStrength(tune.wide.toShort())
                v.enabled = true
                notes += "wide=${tune.wide}"
            } else {
                runCatching { chain.wide?.release() }; chain.wide = null
            }
        }.onFailure { notes += "wide=no (${it.javaClass.simpleName})"; runCatching { chain.wide?.release() }; chain.wide = null }
        runCatching {
            val makeup = SoundFxTuning.makeupMb(tune, eqShift)
            if (makeup > 0) {
                val l = chain.loud ?: LoudnessEnhancer(chain.session).also { chain.loud = it }
                l.setTargetGain(makeup)
                l.enabled = true
                notes += "loud=${makeup}mB"
            } else {
                runCatching { chain.loud?.release() }; chain.loud = null
            }
        }.onFailure { notes += "loud=no (${it.javaClass.simpleName})"; runCatching { chain.loud?.release() }; chain.loud = null }
        AppLog.i("[SoundFx] ${chain.tag} session=${chain.session} preset=${preset.key}: ${notes.joinToString(", ")}")
    }

    /** For the diagnostic report: which audio effects this head unit offers. */
    fun availableEffectsLine(): String = runCatching {
        val names = AudioEffect.queryEffects().orEmpty().map { it.name }.distinct().sorted()
        "Audio effects (${names.size}): ${names.joinToString("; ").ifBlank { "none" }}; Qonecta sound improvements=${if (enabled) preset.key else "off"}"
    }.getOrElse { "Audio effects: unavailable (${it.javaClass.simpleName})" }
}
