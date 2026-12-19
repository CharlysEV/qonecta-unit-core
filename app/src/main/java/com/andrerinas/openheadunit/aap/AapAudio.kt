package com.andrerinas.openheadunit.aap

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.andrerinas.openheadunit.aap.protocol.AudioConfigs
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.andrerinas.openheadunit.decoder.AudioDecoder
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.BluetoothHelper
import com.andrerinas.openheadunit.utils.Settings

internal class AapAudio(
    private val audioDecoder: AudioDecoder,
    private val audioManager: AudioManager,
    private val settings: Settings,
    private val context: Context,
    private val isWirelessProvider: () -> Boolean = { false }
) {

    private val staticAudioFocus = settings.staticAudioFocus
    private val separateAudioStreams = settings.separateAudioStreams
    private val mediaVolumeOffset = settings.mediaVolumeOffset
    private val assistantVolumeOffset = settings.assistantVolumeOffset
    private val navigationVolumeOffset = settings.navigationVolumeOffset
    private val audioLatencyMultiplier = settings.audioLatencyMultiplier
    private val useAacAudio = settings.useAacAudio
    private val audioQueueCapacity = settings.audioQueueCapacity
    private val enableAudioSink = settings.enableAudioSink
    private val attachHwDspEqualizer = settings.attachHwDspEqualizer
    // Read each time: it depends on whether this session left the music to the car's Bluetooth, known only
    // once the services have been announced (ServiceDiscoveryResponse), after this object is built.
    private val playbackFocusMode get() = settings.effectivePlaybackFocusMode

    // Single unified AudioFocusRequest slot guarded by a monotonic generation token.
    // All static, protocol, and dynamic playback focus transitions share this slot so two
    // AudioFocusRequests from this app can never compete with or evict each other.
    private val focusLock = Any()
    @Volatile
    private var focusGeneration = 0L
    private var currentFocusRequest: AudioFocusRequest? = null
    private var currentLegacyFocusListener: AudioManager.OnAudioFocusChangeListener? = null
    @Volatile
    private var currentFocusGainType: Int = AudioManager.AUDIOFOCUS_NONE

    private val activeAudioChannels = mutableSetOf<Int>()

    @Volatile
    private var holdingPlaybackFocus = false
    var onExternalAudioFocusLost: (() -> Unit)? = null
    var onExternalAudioFocusRegained: (() -> Unit)? = null
    var onPlaybackAudioFocusAcquired: (() -> Unit)? = null
    @Volatile
    var externalFocusLossUntilMs = 0L
    @Volatile
    private var transientFocusLost = false

    @Volatile
    private var focusAcquiredAtMs = 0L
    @Volatile
    private var selfDefeatingStops = 0
    @Volatile
    private var selfDefeatingLatched = false

    @Volatile
    private var isDucked = false
    private val handler = Handler(Looper.getMainLooper())
    private val unduckRunnable = Runnable {
        unduckMedia()
    }

    /** #143: la app baja la música al empezar la voz, hasta que llega la música que ya bajó el móvil. */
    @Volatile private var guidanceDuck = false
    @Volatile private var systemCanDuck = false
    @Volatile private var lastSpeechPacketMs = 0L
    private val guidanceUnduckRunnable = Runnable {
        if (!guidanceDuck) return@Runnable
        guidanceDuck = false
        if (!softTransientDuck && !systemCanDuck) unduckMedia()
    }

    private fun abandonCurrentFocusLocked() {
        currentFocusGainType = AudioManager.AUDIOFOCUS_NONE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            currentFocusRequest?.let { req ->
                runCatching { audioManager.abandonAudioFocusRequest(req) }
            }
            currentFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            currentLegacyFocusListener?.let { listener ->
                runCatching { audioManager.abandonAudioFocus(listener) }
            }
            currentLegacyFocusListener = null
        }
    }

    private fun abandonUnifiedFocus() {
        synchronized(focusLock) {
            focusGeneration++
            abandonCurrentFocusLocked()
        }
    }

    private fun acquireUnifiedFocus(
        stream: Int,
        gainType: Int,
        extraCallback: AudioManager.OnAudioFocusChangeListener? = null,
        skipIfAlreadyHoldingMedia: Boolean = false
    ): Int {
        synchronized(focusLock) {
            if (skipIfAlreadyHoldingMedia &&
                (currentFocusGainType == AudioManager.AUDIOFOCUS_GAIN ||
                    currentFocusGainType == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            ) {
                return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }

            val gen = ++focusGeneration
            abandonCurrentFocusLocked()

            val listener = AudioManager.OnAudioFocusChangeListener { focusChange ->
                if (gen != focusGeneration) {
                    AppLog.d("AapAudio: ignoring stale audio focus change $focusChange (gen=$gen != $focusGeneration)")
                    return@OnAudioFocusChangeListener
                }
                AppLog.i("AapAudio: unified system audio focus changed: $focusChange")
                extraCallback?.onAudioFocusChange(focusChange)
                when (focusChange) {
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        onExternalFocusLoss("systemFocus($focusChange)")
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        onTransientLossFromCar(focusChange)
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        systemCanDuck = true
                        duckMedia()
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        systemCanDuck = false
                        softTransientDuck = false
                        focusHandler.removeCallbacks(softDuckCheck)
                        unduckMedia()
                        if (transientFocusLost) {
                            transientFocusLost = false
                            externalFocusLossUntilMs = 0L
                            AppLog.i("AapAudio: transient audio focus regained (AUDIOFOCUS_GAIN)")
                            onExternalAudioFocusRegained?.invoke()
                        }
                    }
                }
            }

            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Never map to USAGE_VOICE_COMMUNICATION on AAOS/LeapOS: it hijacks HFP/Lyra calls.
                val (usage, contentType) = when (stream) {
                    AudioManager.STREAM_NOTIFICATION -> Pair(
                        AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                        AudioAttributes.CONTENT_TYPE_SPEECH
                    )
                    else -> Pair(
                        AudioAttributes.USAGE_MEDIA,
                        AudioAttributes.CONTENT_TYPE_MUSIC
                    )
                }
                val audioAttributes = AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(contentType)
                    .build()
                val req = AudioFocusRequest.Builder(gainType)
                    .setAudioAttributes(audioAttributes)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(listener)
                    .build()
                val r = runCatching { audioManager.requestAudioFocus(req) }
                    .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
                if (r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    currentFocusRequest = req
                    currentFocusGainType = gainType
                }
                r
            } else {
                @Suppress("DEPRECATION")
                val safeStream = if (stream == AudioManager.STREAM_VOICE_CALL) {
                    AudioManager.STREAM_NOTIFICATION
                } else {
                    stream
                }
                @Suppress("DEPRECATION")
                val r = runCatching { audioManager.requestAudioFocus(listener, safeStream, gainType) }
                    .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
                if (r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    currentLegacyFocusListener = listener
                    currentFocusGainType = gainType
                }
                r
            }
            AppLog.i(
                "AapAudio: unified focus request (stream=$stream, gainType=$gainType) -> " +
                    if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "GRANTED" else "FAILED ($result)"
            )
            return result
        }
    }

    fun clearTransientFocusLoss() {
        transientFocusLost = false
        externalFocusLossUntilMs = 0L
    }

    private val focusHandler = Handler(Looper.getMainLooper())
    @Volatile private var softTransientDuck = false

    private fun isInCall(): Boolean = runCatching {
        audioManager.mode == AudioManager.MODE_IN_CALL ||
            audioManager.mode == AudioManager.MODE_IN_COMMUNICATION ||
            audioManager.mode == AudioManager.MODE_RINGTONE
    }.getOrDefault(false)

    private fun activePlaybackUsages(): List<Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { audioManager.activePlaybackConfigurations.map { it.audioAttributes.usage } }
                .getOrDefault(emptyList())
        } else {
            emptyList()
        }

    /** After a soft duck, confirm what took the focus; a call or an assistant gets the music paused. */
    private val softDuckCheck = Runnable {
        if (!softTransientDuck) return@Runnable
        val usages = activePlaybackUsages()
        val inCall = isInCall()
        AppLog.i("AapAudio: car took transient focus - mode=${audioManager.mode} activeUsages=$usages")
        if (inCall || usages.any { requiresSilence(it) }) {
            softTransientDuck = false
            unduckMedia()
            onTransientFocusLoss("systemFocus(-2) exclusive: inCall=$inCall usages=$usages")
        }
    }

    /**
     * The C10 takes transient focus for its own short prompts (about 10 s each on the measured car).
     * Pausing the phone for each one silenced the music far longer than the prompt, then restarted
     * it from a fresh cushion. Lower it instead, as cars do, and keep the pause for a call or a
     * voice assistant - checked a moment later, once the competing player has started.
     */
    private fun onTransientLossFromCar(focusChange: Int) {
        if (isInCall()) {
            onTransientFocusLoss("systemFocus($focusChange) inCall")
            return
        }
        AppLog.i("AapAudio: transient focus loss outside a call - ducking music instead of pausing the phone")
        softTransientDuck = true
        duckMedia()
        focusHandler.removeCallbacks(softDuckCheck)
        focusHandler.postDelayed(softDuckCheck, SOFT_DUCK_CHECK_DELAY_MS)
    }

    private fun onTransientFocusLoss(reason: String) {
        AppLog.i("AapAudio: transient audio focus loss ($reason) - keeping listener for post-call regain")
        transientFocusLost = true
        externalFocusLossUntilMs = SystemClock.elapsedRealtime() + 3500L
        synchronized(activeAudioChannels) { activeAudioChannels.remove(Channel.ID_AUD) }
        holdingPlaybackFocus = false
        runCatching { audioDecoder.stop(Channel.ID_AUD) }
        onExternalAudioFocusLost?.invoke()
    }

    fun onExternalFocusLoss(reason: String) {
        AppLog.i("AapAudio: yielding audio focus to external car audio/radio ($reason)")
        transientFocusLost = false
        externalFocusLossUntilMs = SystemClock.elapsedRealtime() + 3500L
        synchronized(activeAudioChannels) { activeAudioChannels.clear() }
        holdingPlaybackFocus = false
        abandonUnifiedFocus()
        runCatching { audioDecoder.stop(Channel.ID_AUD) }
        onExternalAudioFocusLost?.invoke()
    }

    private fun duckMedia() {
        if (!isDucked) {
            val mediaTrack = audioDecoder.getTrack(Channel.ID_AUD)
            if (mediaTrack != null) {
                val duckedVolume = getMediaGain() * DUCK_VOLUME_FACTOR
                AppLog.i("Static Audio Focus: Ducking media volume to $duckedVolume")
                mediaTrack.setVolume(duckedVolume)
                isDucked = true
            }
        }
    }

    private fun unduckMedia() {
        if (isDucked) {
            val mediaTrack = audioDecoder.getTrack(Channel.ID_AUD)
            if (mediaTrack != null) {
                val originalVolume = getMediaGain()
                AppLog.i("Static Audio Focus: Restoring media volume to $originalVolume")
                mediaTrack.setVolume(originalVolume)
            }
            isDucked = false
        }
    }

    private fun getMediaGain(): Float {
        return (1.0f + (mediaVolumeOffset / 100.0f)).coerceIn(0.0f, 2.0f)
    }

    fun shouldHonourProtocolFocusRequest(isRelease: Boolean): Boolean {
        if (isRelease) return true

        val btMediaLinkActive = BluetoothHelper.isA2dpMediaLinkActive(context)
        val honour = PlaybackFocusPolicy.shouldAcquire(
            mode = playbackFocusMode,
            staticAudioFocus = staticAudioFocus,
            audioSinkEnabled = enableAudioSink,
            isAudioChannel = true,
            btMediaLinkActive = btMediaLinkActive,
            selfDefeatingLatched = selfDefeatingLatched
        )

        if (!honour) {
            AppLog.i(
                "AapAudio: phone asked for audio focus - leaving system audio focus alone " +
                    "(mode=$playbackFocusMode, bluetoothMedia=$btMediaLinkActive, latched=$selfDefeatingLatched)"
            )
        }
        return honour
    }

    fun requestFocusChange(
        stream: Int,
        focusRequest: Int,
        callback: AudioManager.OnAudioFocusChangeListener? = null
    ): Int {
        AppLog.i("Audio Focus Request: stream=$stream, type=$focusRequest")
        return when (focusRequest) {
            Control.AudioFocusRequestNotification.AudioFocusRequestType.RELEASE_VALUE -> {
                AppLog.i("AapAudio: Releasing audio focus")
                holdingPlaybackFocus = false
                abandonUnifiedFocus()
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
            Control.AudioFocusRequestNotification.AudioFocusRequestType.GAIN_VALUE -> {
                acquireUnifiedFocus(stream, AudioManager.AUDIOFOCUS_GAIN, callback)
            }
            Control.AudioFocusRequestNotification.AudioFocusRequestType.GAIN_TRANSIENT_VALUE -> {
                acquireUnifiedFocus(stream, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, callback)
            }
            Control.AudioFocusRequestNotification.AudioFocusRequestType.GAIN_TRANSIENT_MAY_DUCK_VALUE -> {
                acquireUnifiedFocus(stream, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, callback)
            }
            else -> AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
    }

    private fun requestPlaybackFocus() {
        acquireUnifiedFocus(
            stream = AudioManager.STREAM_MUSIC,
            gainType = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            extraCallback = null,
            skipIfAlreadyHoldingMedia = true
        )
    }

    private fun releasePlaybackFocus() {
        AppLog.i("AapAudio: Releasing playback transient audio focus")
        abandonUnifiedFocus()
    }

    fun releaseAllFocus() {
        AppLog.i("AapAudio: Releasing all audio focus.")
        handler.removeCallbacks(unduckRunnable)
        handler.removeCallbacks(guidanceUnduckRunnable)
        guidanceDuck = false
        systemCanDuck = false
        lastSpeechPacketMs = 0L
        isDucked = false
        synchronized(activeAudioChannels) { activeAudioChannels.clear() }
        // The latch is a property of one connection, not of the head unit: re-arm it so a session
        // that reconnects with Bluetooth off gets the car-radio behaviour back.
        holdingPlaybackFocus = false
        transientFocusLost = false
        externalFocusLossUntilMs = 0L
        focusAcquiredAtMs = 0L
        selfDefeatingStops = 0
        selfDefeatingLatched = false
        abandonUnifiedFocus()
    }

    /**
     * Processes a message as an audio stream packet.
     * Returns true if the packet was identified and processed as audio data, false otherwise.
     */
    fun process(message: AapMessage): Boolean {
        // Media stream packets have msgType 0 or 1.
        // Control packets on audio channels (Setup, Start, Stop) have types > 32767.
        if (message.type == 0 || message.type == 1) {
            if (message.size >= 10) {
                decode(message.channel, 10, message.data, message.size - 10)
            }
            return true
        }
        return false
    }

    private fun startAudioTrack(channel: Int) {
        if (audioDecoder.getTrack(channel) != null) return

        val config = AudioConfigs.get(channel)
        val stream = AudioConfigs.stream(channel, separateAudioStreams)

        val offset = when (channel) {
            Channel.ID_AUD -> mediaVolumeOffset
            Channel.ID_AU1 -> assistantVolumeOffset
            Channel.ID_AU2 -> navigationVolumeOffset
            else -> 0
        }
        val gain = (1.0f + (offset / 100.0f)).coerceIn(0.0f, 2.0f)

        // Voice and Navigation benefit from lower latency. Cap the multiplier for those channels.
        val effectiveMultiplier = if (channel == Channel.ID_AUD) {
            audioLatencyMultiplier
        } else {
            audioLatencyMultiplier.coerceAtMost(4)
        }
        val isWireless = isWirelessProvider()
        val coexActive = AapService.wifiCoexistenceWarning.value != null
        val cushionMs = settings.wirelessMediaCushionMs
        val minBufferMs = mediaMinBufferDurationMs(
            channel = channel,
            isWireless = isWireless,
            coexistenceWarningActive = coexActive,
            userCushionMs = cushionMs,
        )
        val preRollMs = mediaPreRollDurationMs(
            channel = channel,
            isWireless = isWireless,
            coexistenceWarningActive = coexActive,
            userCushionMs = cushionMs,
        )
        val effectiveQueueCapacity = if (channel == Channel.ID_AUD && isWireless && audioQueueCapacity > 0) {
            maxOf(audioQueueCapacity, WIRELESS_MEDIA_MIN_QUEUE_CAPACITY)
        } else {
            audioQueueCapacity
        }

        AppLog.i("AudioDecoder.start: channel=$channel, stream=$stream, gain=$gain, sampleRate=${config.sampleRate}, numberOfBits=${config.numberOfBits}, numberOfChannels=${config.numberOfChannels}, isAac=$useAacAudio, latencyMultiplier=$effectiveMultiplier, minBufferMs=$minBufferMs, preRollMs=$preRollMs, queueCapacity=$effectiveQueueCapacity, attachHwDspEqualizer=$attachHwDspEqualizer")
        audioDecoder.start(channel, stream, config.sampleRate, config.numberOfBits, config.numberOfChannels, useAacAudio, gain, effectiveMultiplier, effectiveQueueCapacity, staticAudioFocus, attachHwDspEqualizer, minBufferMs, preRollMs)
        onAudioPlaybackStarted(channel)
    }

    private fun onAudioPlaybackStarted(channel: Int) {
        if (staticAudioFocus || !enableAudioSink || !Channel.isAudio(channel)) return

        val wasEmpty = synchronized(activeAudioChannels) {
            if (channel == Channel.ID_AUD && (transientFocusLost || SystemClock.elapsedRealtime() < externalFocusLossUntilMs)) {
                AppLog.i("AapAudio: suppressing playback focus re-grab during external car radio cooldown")
                return
            }
            val empty = activeAudioChannels.isEmpty()
            activeAudioChannels.add(channel)
            empty
        }
        if (!wasEmpty) return

        val btMediaLinkActive = BluetoothHelper.isA2dpMediaLinkActive(context)
        val acquire = PlaybackFocusPolicy.shouldAcquire(
            mode = playbackFocusMode,
            staticAudioFocus = staticAudioFocus,
            audioSinkEnabled = enableAudioSink,
            isAudioChannel = true,
            btMediaLinkActive = btMediaLinkActive,
            selfDefeatingLatched = selfDefeatingLatched
        )

        if (!acquire) {
            AppLog.i(
                "AapAudio: AA audio started (${Channel.name(channel)}) - leaving system audio focus alone " +
                    "(mode=$playbackFocusMode, bluetoothMedia=$btMediaLinkActive, latched=$selfDefeatingLatched)"
            )
            return
        }

        AppLog.i(
            "AapAudio: AA audio started (${Channel.name(channel)}) - acquiring transient system audio focus " +
                "(mode=$playbackFocusMode, bluetoothMedia=$btMediaLinkActive)"
        )
        focusAcquiredAtMs = SystemClock.elapsedRealtime()
        holdingPlaybackFocus = true
        requestPlaybackFocus()
        if (channel == Channel.ID_AUD) {
            onPlaybackAudioFocusAcquired?.invoke()
        }
    }

    private fun onAudioPlaybackStopped(channel: Int) {
        if (staticAudioFocus || !enableAudioSink || !Channel.isAudio(channel)) return

        val nowEmpty = synchronized(activeAudioChannels) {
            activeAudioChannels.remove(channel)
            activeAudioChannels.isEmpty()
        }
        if (!nowEmpty || !holdingPlaybackFocus) return

        noteStopWhileHoldingFocus(channel)

        AppLog.i("AapAudio: last AA audio channel stopped - releasing transient system audio focus")
        holdingPlaybackFocus = false
        releasePlaybackFocus()
    }

    private fun noteStopWhileHoldingFocus(channel: Int) {
        if (selfDefeatingLatched || focusAcquiredAtMs == 0L) return

        val elapsedMs = SystemClock.elapsedRealtime() - focusAcquiredAtMs
        if (!PlaybackFocusPolicy.countsAsSelfDefeating(channel == Channel.ID_AUD, elapsedMs)) {
            selfDefeatingStops = 0
            return
        }

        selfDefeatingStops++
        AppLog.d(
            "AapAudio: media stopped ${elapsedMs}ms after taking audio focus " +
                "($selfDefeatingStops/${PlaybackFocusPolicy.SELF_DEFEATING_LIMIT})"
        )
        if (selfDefeatingStops >= PlaybackFocusPolicy.SELF_DEFEATING_LIMIT) {
            selfDefeatingLatched = true
            AppLog.w(
                "AapAudio: taking system audio focus is stopping the phone's own playback " +
                    "(the head unit is most likely its Bluetooth audio sink) - not acquiring it again this session"
            )
        }
    }

    fun precreateAudioTrack(channel: Int) {
        if (!staticAudioFocus) return
        if (channel != Channel.ID_AU2) return
        startAudioTrack(channel)
    }

    private fun decode(channel: Int, start: Int, buf: ByteArray, len: Int) {
        // Drop trailing phone media packets during external audio-focus cooldown so we never
        // recreate an AudioTrack without focus and bleed audio over the car's FM/DAB radio.
        if (channel == Channel.ID_AUD && (transientFocusLost || SystemClock.elapsedRealtime() < externalFocusLossUntilMs)) {
            return
        }

        var length = len
        if (length > AUDIO_BUFS_SIZE) {
            AppLog.e("Error audio len: %d  aud_buf_BUFS_SIZE: %d", length, AUDIO_BUFS_SIZE)
            length = AUDIO_BUFS_SIZE
        }

        if (audioDecoder.getTrack(channel) == null) {
            startAudioTrack(channel)
        }

        audioDecoder.decode(channel, buf, start, length)

        if ((channel == Channel.ID_AU1 || channel == Channel.ID_AU2) && staticAudioFocus) {
            duckMedia()
            handler.removeCallbacks(unduckRunnable)
            handler.postDelayed(unduckRunnable, UNDUCK_DELAY_MS)
        } else if (channel == Channel.ID_AU1 || channel == Channel.ID_AU2) {
            duckAheadOfPhone(channel)
        }
    }

    private fun duckAheadOfPhone(speechChannel: Int) {
        val now = SystemClock.elapsedRealtime()
        val newUtterance = GuidanceDuckPolicy.isNewUtterance(now, lastSpeechPacketMs)
        lastSpeechPacketMs = now
        if (!newUtterance) return
        val lead = GuidanceDuckPolicy.leadMs(
            mediaPendingMs = audioDecoder.getTrack(Channel.ID_AUD)?.pendingPlaybackMs() ?: -1,
            speechPendingMs = audioDecoder.getTrack(speechChannel)?.pendingPlaybackMs() ?: -1,
        )
        if (lead <= 0) return
        AppLog.i("AapAudio: ${Channel.name(speechChannel)} speaks ${lead}ms ahead of the buffered music - ducking it here until the phone's ducked music arrives")
        guidanceDuck = true
        duckMedia()
        handler.removeCallbacks(guidanceUnduckRunnable)
        handler.postDelayed(guidanceUnduckRunnable, lead.toLong())
    }

    fun updateGains() {
        val mediaGain = (1.0f + (settings.mediaVolumeOffset / 100.0f)).coerceIn(0.0f, 2.0f)
        val assistantGain = (1.0f + (settings.assistantVolumeOffset / 100.0f)).coerceIn(0.0f, 2.0f)
        val navGain = (1.0f + (settings.navigationVolumeOffset / 100.0f)).coerceIn(0.0f, 2.0f)

        audioDecoder.setGain(Channel.ID_AUD, mediaGain)
        audioDecoder.setGain(Channel.ID_AU1, assistantGain)
        audioDecoder.setGain(Channel.ID_AU2, navGain)
    }

    fun restartAudio() {
        AppLog.i("AapAudio: Restarting all audio tracks")
        audioDecoder.stop()
    }

    fun stopAudio(channel: Int) {
        AppLog.i("Audio Stop: " + Channel.name(channel))
        if ((channel == Channel.ID_AU1 || channel == Channel.ID_AU2) && staticAudioFocus) {
            // Keep the speech wrappers alive to prevent recreate overhead and keep state consistent.
            // Just restore media volume.
            handler.removeCallbacks(unduckRunnable)
            unduckMedia()
        } else {
            audioDecoder.stop(channel)
            onAudioPlaybackStopped(channel)
        }
    }

    companion object {
        private const val SOFT_DUCK_CHECK_DELAY_MS = 400L

        /** Competing playback that needs the music stopped, not just lowered. */
        internal fun requiresSilence(usage: Int): Boolean = usage == AudioAttributes.USAGE_VOICE_COMMUNICATION ||
            usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING ||
            usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE ||
            usage == AudioAttributes.USAGE_ASSISTANT

        private const val AUDIO_BUFS_SIZE = 65536 * 4  // Up to 256 Kbytes
        private const val DUCK_VOLUME_FACTOR = 0.4f
        private const val UNDUCK_DELAY_MS = 1500L
        // The pre-roll is capped at half the track buffer, so the buffer is twice the cushion.
        internal const val WIRELESS_MEDIA_MIN_BUFFER_MS = 4000
        internal const val WIRELESS_COEX_MEDIA_MIN_BUFFER_MS = 4800
        // Measured on the C10: music started on a 256 ms cushion (0.6.31) and underran; with 1 s
        // (0.6.33) it still underran on ~1.5 s whole-process stalls. 2 s rides those out.
        internal const val WIRELESS_MEDIA_PREROLL_MS = 2000
        internal const val WIRELESS_COEX_MEDIA_PREROLL_MS = 2400
        internal const val WIRELESS_MEDIA_MIN_QUEUE_CAPACITY = 240

        /** Steps of the "Wi‑Fi music cushion" bar in Settings (ms); -1 = Auto. */
        val WIRELESS_CUSHION_STEPS_MS = listOf(-1, 0, 500, 1000, 1500, 2000, 3000)

        internal fun mediaMinBufferDurationMs(
            channel: Int,
            isWireless: Boolean,
            coexistenceWarningActive: Boolean,
            userCushionMs: Int = -1,
        ): Int {
            if (channel != Channel.ID_AUD || !isWireless) return 0
            // The track holds twice the cushion, as with the automatic values.
            if (userCushionMs >= 0) return userCushionMs * 2
            return if (coexistenceWarningActive) WIRELESS_COEX_MEDIA_MIN_BUFFER_MS else WIRELESS_MEDIA_MIN_BUFFER_MS
        }

        internal fun mediaPreRollDurationMs(
            channel: Int,
            isWireless: Boolean,
            coexistenceWarningActive: Boolean,
            userCushionMs: Int = -1,
        ): Int {
            if (channel != Channel.ID_AUD || !isWireless) return 0
            if (userCushionMs >= 0) return userCushionMs
            return if (coexistenceWarningActive) WIRELESS_COEX_MEDIA_PREROLL_MS else WIRELESS_MEDIA_PREROLL_MS
        }
    }
}
