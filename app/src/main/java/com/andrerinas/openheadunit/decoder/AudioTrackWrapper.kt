package com.andrerinas.openheadunit.decoder

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.audiofx.Equalizer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.utils.AppLog
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AudioTrackWrapper(
    stream: Int,
    sampleRateInHz: Int,
    bitDepth: Int,
    channelCount: Int,
    private val isAac: Boolean = false,
    gain: Float,
    private val audioLatencyMultiplier: Int = 8,
    private val audioQueueCapacity: Int = 0,
    private val mixer: AudioMixer? = null,
    private val channelId: Int = -1,
    private val attachHwDspEqualizer: Boolean = false,
    private val minBufferDurationMs: Int = 0,
    private val preRollDurationMs: Int = 0
) : Thread() {

    private data class AudioChunk(
        val data: ByteArray,
        val size: Int
    )

    companion object {
        private const val AUDIO_BUFFER_POOL_LIMIT = 16
        private const val MIN_POOLED_AUDIO_BUFFER_SIZE = 4096
        /** One AAC-LC frame carries 1024 samples per channel. */
        private const val AAC_FRAME_SAMPLES = 1024L
        internal const val MAX_AUDIO_TRACK_BUFFER_BYTES = 1024 * 1024 // 5.4 s at 48 kHz stereo: room for the 4.8 s Wi-Fi coexistence floor

        internal fun computeBufferSizeBytes(
            safeMin: Int,
            multiplier: Int,
            sampleRateInHz: Int,
            bytesPerFrame: Int,
            minBufferDurationMs: Int,
        ): Int {
            val frameSize = bytesPerFrame.coerceAtLeast(1)
            val baseSize = safeMin * multiplier.coerceAtLeast(1)
            val durationBytes = if (minBufferDurationMs > 0 && sampleRateInHz > 0) {
                ((sampleRateInHz.toLong() * frameSize * minBufferDurationMs) / 1000L).toInt()
            } else {
                0
            }
            val alignedDuration = if (durationBytes > 0) {
                ((durationBytes + frameSize - 1) / frameSize) * frameSize
            } else {
                0
            }
            val maxAligned = (MAX_AUDIO_TRACK_BUFFER_BYTES / frameSize) * frameSize
            return maxOf(baseSize, alignedDuration)
                .coerceAtMost(maxAligned)
                .coerceAtLeast(frameSize)
        }

        /** A pre-roll at least this long is a Wi-Fi media cushion, not a short clip. */
        internal const val LONG_PREROLL_MS = 800

        /**
         * How long playback may wait for its pre-roll. A short clip starts almost at once; a Wi-Fi
         * media cushion waits up to twice its length, because starting it half-filled is exactly
         * what lets the next radio stall be heard.
         */
        internal fun preRollPatienceMs(preRollDurationMs: Int): Long =
            if (preRollDurationMs >= LONG_PREROLL_MS) preRollDurationMs * 2L else preRollDurationMs + 150L

        internal fun computePreRollBytes(
            bufferSizeBytes: Int,
            sampleRateInHz: Int,
            bytesPerFrame: Int,
            preRollDurationMs: Int,
        ): Int {
            if (preRollDurationMs <= 0 || sampleRateInHz <= 0 || bufferSizeBytes <= 0) return 0
            val frameSize = bytesPerFrame.coerceAtLeast(1)
            val raw = ((sampleRateInHz.toLong() * frameSize * preRollDurationMs) / 1000L).toInt()
            val aligned = ((raw + frameSize - 1) / frameSize) * frameSize
            val maxSafe = ((bufferSizeBytes / 2) / frameSize) * frameSize
            return aligned.coerceAtMost(maxSafe).coerceAtLeast(0)
        }
    }

    private val audioTrack: AudioTrack?
    private var decoder: MediaCodec? = null
    private var codecHandlerThread: HandlerThread? = null
    private val freeInputBuffers = LinkedBlockingQueue<Int>()
    private val writeExecutor: java.util.concurrent.ExecutorService? =
        if (isAac) Executors.newSingleThreadExecutor() else null
    private val writeSemaphore = java.util.concurrent.Semaphore(3)
    private var equalizer: Equalizer? = null
    @Volatile private var soundFxSession = 0

    // Limit queue capacity to provide backpressure to the network thread if audio playback is slow
    private val dataQueue = if (audioQueueCapacity > 0)
        LinkedBlockingQueue<AudioChunk>(audioQueueCapacity)
    else
        LinkedBlockingQueue<AudioChunk>()
    private val audioBufferPool = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var isRunning = true

    @Volatile
    private var currentGain: Float = gain

    private val statsSampleRate = sampleRateInHz

    /** Audio written to the track and not yet played, for the on-screen meter; -1 when unknown. */
    fun bufferedMs(): Int {
        val track = audioTrack ?: return -1
        if (mixer != null || statsSampleRate <= 0) return -1
        val played = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(-1L)
        if (played < 0L) return -1
        return ((framesWritten - played).coerceAtLeast(0L) * 1000L / statsSampleRate).toInt()
    }

    /**
     * Audio already received from the phone and not yet heard: chunks still queued plus what the
     * track (or the shared mixer) holds. This is how far the sound lags behind the position the
     * phone reports, so the karaoke subtracts it. -1 when unknown.
     */
    fun pendingPlaybackMs(): Int {
        if (statsSampleRate <= 0) return -1
        val held = if (mixer != null) mixer.channelBufferedMs(channelId) else bufferedMs()
        if (held < 0) return -1
        var queuedFrames = 0L
        for (chunk in dataQueue) {
            queuedFrames += if (isAac) AAC_FRAME_SAMPLES else (chunk.size / bytesPerFrame).toLong()
        }
        return (held + queuedFrames * 1000L / statsSampleRate).toInt()
    }

    /** Underruns of this track since it started, for the on-screen meter. */
    fun underrunsNow(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { audioTrack?.underrunCount ?: 0 }.getOrDefault(0)
        } else {
            0
        }

    fun setVolume(gain: Float) {
        currentGain = gain
        val track = audioTrack
        if (track != null) {
            try {
                val hwGain = gain.coerceAtMost(1.0f)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    track.setVolume(hwGain)
                } else {
                    @Suppress("DEPRECATION")
                    track.setStereoVolume(hwGain, hwGain)
                }
            } catch (e: Exception) {
                AppLog.e("Failed to set volume on AudioTrack", e)
            }
        } else {
            mixer?.setChannelGain(channelId, gain)
        }
    }

    private fun applyGain(buffer: ByteArray, size: Int) {
        if (currentGain <= 1.0f) return
        for (i in 0 until size - 1 step 2) {
            val low = buffer[i].toInt() and 0xFF
            val high = buffer[i + 1].toInt() // High byte handles sign
            val sample = (high shl 8) or low
            val clippedS = (sample * currentGain).toInt().coerceIn(-98304, 98304); val modifiedSample = when { clippedS > 22528 -> 22528 + ((clippedS - 22528) * 10239) / ((clippedS - 22528) + 20478); clippedS < -22528 -> -(22528 + ((-clippedS - 22528) * 10239) / ((-clippedS - 22528) + 20478)); else -> clippedS }
            buffer[i] = (modifiedSample and 0xFF).toByte()
            buffer[i + 1] = (modifiedSample shr 8).toByte()
        }
    }

    // Track frames written for better draining
    private var framesWritten: Long = 0
    private var lastUnderrunCount: Int = 0
    private var lastUnderrunLogMs: Long = 0L
    private val bytesPerFrame: Int = channelCount * (if (bitDepth == 16) 2 else 1)
    private var audioTrackBufferSizeBytes: Int = 0
    private var preRollTargetBytes: Int = 0
    private val preRollLock = Any()
    @Volatile
    private var trackStarted: Boolean = false
    private var preRolledBytes: Int = 0
    private var preRollStartMs: Long = 0L

    init {
        this.name = "AudioPlaybackThread"
        audioTrack = if (mixer == null) {
            createAudioTrack(stream, sampleRateInHz, bitDepth, channelCount, audioLatencyMultiplier)
        } else {
            null
        }

        if (mixer != null) {
            mixer.registerChannel(channelId, sampleRateInHz, channelCount, preRollDurationMs)
            mixer.setChannelGain(channelId, gain)
            trackStarted = true
        } else {
            preRollTargetBytes = computePreRollBytes(
                bufferSizeBytes = audioTrackBufferSizeBytes,
                sampleRateInHz = sampleRateInHz,
                bytesPerFrame = bytesPerFrame,
                preRollDurationMs = preRollDurationMs,
            )
            setVolume(gain)
            audioTrack?.let { track ->
                attachHwDspEqualizerQuietly(track.audioSessionId)
                if (channelId == Channel.ID_AUD) {
                    soundFxSession = track.audioSessionId
                    com.headqlink.unit.sound.SoundFx.attach(track.audioSessionId, "AA media")
                }
                if (preRollTargetBytes <= 0) {
                    track.play()
                    trackStarted = true
                }
            }
        }

        if (isAac) {
            initDecoder(sampleRateInHz, channelCount)
        }

        this.start()
    }

    private fun initDecoder(sampleRate: Int, channels: Int) {
        try {
            val mime = "audio/mp4a-latm"
            val format = MediaFormat.createAudioFormat(mime, sampleRate, channels)
            format.setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)

            // CSD for RAW AAC-LC (AudioSpecificConfig)
            val csd = makeAacCsd(sampleRate, channels)
            format.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd))

            decoder = MediaCodec.createDecoderByType(mime)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                // Use a HandlerThread for the codec callback but set its priority to AUDIO
                // to prevent it from being starved by the video decoder.
                codecHandlerThread = object : HandlerThread("AacCodecThread") {
                    override fun onLooperPrepared() {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                    }
                }
                codecHandlerThread!!.start()

                val callback = object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                        freeInputBuffers.offer(index)
                    }

                    override fun onOutputBufferAvailable(
                        codec: MediaCodec,
                        index: Int,
                        info: MediaCodec.BufferInfo
                    ) {
                        try {
                            if (!isRunning) return
                            val outputBuffer = codec.getOutputBuffer(index)
                            if (outputBuffer != null && info.size > 0) {
                                val chunk = ByteArray(info.size)
                                outputBuffer.position(info.offset)
                                outputBuffer.get(chunk)
                                outputBuffer.clear()

                                writeSemaphore.acquire()
                                // Write to AudioTrack or Mixer using executor
                                val exec = writeExecutor
                                if (exec == null) {
                                    writeSemaphore.release()
                                } else {
                                    try {
                                        exec.submit {
                                            try {
                                                writeToTrack(chunk)
                                            } catch (e: Exception) {
                                                AppLog.e("Error writing decoded AAC to AudioTrack", e)
                                            } finally {
                                                writeSemaphore.release()
                                            }
                                        }
                                    } catch (e: java.util.concurrent.RejectedExecutionException) {
                                        writeSemaphore.release()
                                    }
                                }
                            }
                            codec.releaseOutputBuffer(index, false)
                        } catch (e: Exception) {
                            AppLog.e("Error processing AAC output", e)
                            if (e is InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                        }
                    }

                    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                        AppLog.e("AAC Codec Error", e)
                    }

                    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                        AppLog.i("AAC Output Format Changed: $format")
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val handler = Handler(codecHandlerThread!!.looper)
                    decoder!!.setCallback(callback, handler)
                } else {
                    decoder!!.setCallback(callback)
                }
            }

            decoder?.configure(format, null, null, 0)
            decoder?.start()
            AppLog.i("AAC Decoder started for $sampleRate Hz, $channels channels (Async)")
        } catch (e: Exception) {
            AppLog.e("Failed to init AAC decoder", e)
        }
    }

    private fun writeToTrack(buffer: ByteArray) {
        writeToTrack(buffer, buffer.size)
    }

    private fun writeToTrack(buffer: ByteArray, size: Int) {
        if (mixer != null) {
            mixer.feed(channelId, buffer, 0, size)
            framesWritten += size / bytesPerFrame
        } else {
            applyGain(buffer, size)
            val track = audioTrack
            val result = track?.write(buffer, 0, size) ?: 0
            if (result > 0) {
                framesWritten += result / bytesPerFrame
                if (!trackStarted && track != null) {
                    synchronized(preRollLock) {
                        if (!trackStarted) {
                            val now = SystemClock.elapsedRealtime()
                            if (preRollStartMs == 0L) preRollStartMs = now
                            preRolledBytes += result
                            val elapsed = now - preRollStartMs
                            if (preRolledBytes >= preRollTargetBytes || elapsed >= preRollPatienceMs(preRollDurationMs)) {
                                track.play()
                                trackStarted = true
                                AppLog.i("AudioTrackWrapper[ch=$channelId]: pre-roll complete (${preRolledBytes}B / ${preRollTargetBytes}B in ${elapsed}ms) -> play()")
                            }
                        }
                    }
                }
            }
            if (track != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val underruns = runCatching { track.underrunCount }.getOrDefault(lastUnderrunCount)
                if (underruns > lastUnderrunCount) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUnderrunLogMs >= 10_000L) {
                        val delta = underruns - lastUnderrunCount
                        lastUnderrunCount = underruns
                        lastUnderrunLogMs = now
                        AppLog.w("AudioTrackWrapper[ch=$channelId]: audio underruns increased to $underruns (+$delta)")
                    }
                }
            }
        }
    }

    override fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        // Drain the queue even after isRunning is set to false
        while (isRunning || dataQueue.isNotEmpty()) {
            try {
                // Use poll to avoid blocking indefinitely if isRunning becomes false
                val chunk = dataQueue.poll(200, TimeUnit.MILLISECONDS)
                if (chunk != null) {
                    try {
                        if (isAac && decoder != null) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                                queueInput(chunk.data, chunk.size)
                            } else {
                                decodeSync(chunk.data, chunk.size)
                            }
                        } else {
                            // PCM path - direct write in this high-priority thread
                            writeToTrack(chunk.data, chunk.size)
                        }
                    } finally {
                        recycleAudioBuffer(chunk.data)
                    }
                } else if (!trackStarted) {
                    synchronized(preRollLock) {
                        // A Wi-Fi media cushion is not flushed by a 200 ms lull - that lull is the stall
                        // it is there to absorb - only once its patience has run out.
                        val patient = preRollDurationMs >= LONG_PREROLL_MS &&
                            SystemClock.elapsedRealtime() - preRollStartMs < preRollPatienceMs(preRollDurationMs)
                        if (!trackStarted && preRolledBytes > 0 && !patient) {
                            audioTrack?.play()
                            trackStarted = true
                            AppLog.i("AudioTrackWrapper[ch=$channelId]: short-clip pre-roll timeout flush (${preRolledBytes}B) -> play()")
                        }
                    }
                }
            } catch (e: InterruptedException) {
                drainQueuedAudio()
                break
            } catch (e: Exception) {
                AppLog.e("Error in AudioTrackWrapper run loop", e)
                isRunning = false
            }
        }
        cleanup()
        AppLog.i("AudioTrackWrapper thread finished.")
    }

    @Suppress("DEPRECATION")
    private fun decodeSync(inputData: ByteArray, size: Int) {
        try {
            val dec = this.decoder ?: return
            val inputIndex = dec.dequeueInputBuffer(200000)
            if (inputIndex >= 0) {
                val inputBuffer = dec.inputBuffers[inputIndex]
                inputBuffer.clear()
                inputBuffer.put(inputData, 0, size)
                dec.queueInputBuffer(inputIndex, 0, size, 0, 0)
            }

            val info = MediaCodec.BufferInfo()
            var outputIndex = dec.dequeueOutputBuffer(info, 0)
            while (outputIndex >= 0) {
                val outputBuffer = dec.outputBuffers[outputIndex]
                val chunk = ByteArray(info.size)
                outputBuffer.position(info.offset)
                outputBuffer.get(chunk)
                writeToTrack(chunk)
                dec.releaseOutputBuffer(outputIndex, false)
                outputIndex = dec.dequeueOutputBuffer(info, 0)
            }
        } catch (e: Exception) {
            AppLog.e("Error in decodeSync", e)
        }
    }

    @Throws(InterruptedException::class)
    private fun queueInput(inputData: ByteArray, size: Int) {
        try {
            // Wait for input buffer (with timeout to avoid deadlock if codec dies)
            // Restore to 200ms to prevent dropping frames under load
            val inputIndex = freeInputBuffers.poll(200, TimeUnit.MILLISECONDS)

            if (inputIndex != null && inputIndex >= 0) {
                val inputBuffer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    decoder?.getInputBuffer(inputIndex)
                } else {
                    @Suppress("DEPRECATION")
                    decoder?.inputBuffers?.get(inputIndex)
                }

                inputBuffer?.clear()
                inputBuffer?.put(inputData, 0, size)
                decoder?.queueInputBuffer(inputIndex, 0, size, 0, 0)
            } else {
                AppLog.w("AAC Input Buffer timeout (200ms) - dropping frame")
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            AppLog.e("Error queuing AAC input", e)
        }
    }

    private fun makeAacCsd(sampleRate: Int, channelCount: Int): ByteArray {
        val sampleRateIndex = getFrequencyIndex(sampleRate)
        val audioObjectType = 2 // AAC-LC

        // Correct packing: [AOT:5][FreqIdx:4][ChanCfg:4][...padding:3]
        val config = ((audioObjectType and 0x1F) shl 11) or
                     ((sampleRateIndex and 0x0F) shl 7) or
                     ((channelCount and 0x0F) shl 3)

        return byteArrayOf(
            ((config shr 8) and 0xFF).toByte(),
            (config and 0xFF).toByte()
        )
    }

    private fun getFrequencyIndex(sampleRate: Int): Int {
        return when (sampleRate) {
            96000 -> 0
            88200 -> 1
            64000 -> 2
            48000 -> 3
            44100 -> 4
            32000 -> 5
            24000 -> 6
            22050 -> 7
            16000 -> 8
            12000 -> 9
            11025 -> 10
            8000  -> 11
            7350  -> 12
            else  -> 4 // Default 44100
        }
    }

    private fun createAudioTrack(
        stream: Int,
        sampleRateInHz: Int,
        bitDepth: Int,
        channelCount: Int,
        multiplier: Int
    ): AudioTrack {
        val channelConfig =
            if (channelCount == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val dataFormat =
            if (bitDepth == 16) AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_8BIT

        val minBufferSize = AudioTrack.getMinBufferSize(sampleRateInHz, channelConfig, dataFormat)
        val safeMin = if (minBufferSize > 0) {
            minBufferSize
        } else {
            ((sampleRateInHz * bytesPerFrame) / 25).coerceAtLeast(4096)
        }
        val bufferSize = computeBufferSizeBytes(
            safeMin = safeMin,
            multiplier = multiplier,
            sampleRateInHz = sampleRateInHz,
            bytesPerFrame = bytesPerFrame,
            minBufferDurationMs = minBufferDurationMs,
        )
        audioTrackBufferSizeBytes = bufferSize
        val bufferMs = if (sampleRateInHz > 0 && bytesPerFrame > 0) {
            (bufferSize * 1000L) / (sampleRateInHz.toLong() * bytesPerFrame)
        } else {
            0L
        }

        AppLog.i("Audio stream: $stream channel: $channelId buffer size: $bufferSize (~${bufferMs}ms, min: $minBufferSize, floorMs: $minBufferDurationMs) sampleRateInHz: $sampleRateInHz channelCount: $channelCount")

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // Never use USAGE_VOICE_COMMUNICATION on AAOS/LeapOS: it hijacks the car's
            // hands-free HFP/Lyra voice bus. Route Assistant to USAGE_ASSISTANT,
            // Navigation to USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, and Media to USAGE_MEDIA.
            val (usage, contentType) = when {
                channelId == Channel.ID_AU1 -> Pair(
                    AudioAttributes.USAGE_ASSISTANT,
                    AudioAttributes.CONTENT_TYPE_SPEECH
                )
                channelId == Channel.ID_AU2 -> Pair(
                    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                    AudioAttributes.CONTENT_TYPE_SPEECH
                )
                stream == AudioManager.STREAM_NOTIFICATION -> Pair(
                    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                    AudioAttributes.CONTENT_TYPE_SPEECH
                )
                else -> Pair(
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.CONTENT_TYPE_MUSIC
                )
            }

            val attrsBuilder = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(contentType)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                @Suppress("DEPRECATION")
                attrsBuilder.setLegacyStreamType(stream)
            }
            val audioAttributes = attrsBuilder.build()

            val audioFormat = AudioFormat.Builder()
                .setSampleRate(sampleRateInHz)
                .setChannelMask(channelConfig)
                .setEncoding(dataFormat)
                .build()

            AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                stream,
                sampleRateInHz,
                channelConfig,
                dataFormat,
                bufferSize,
                AudioTrack.MODE_STREAM
            )
        }
    }

    private fun attachHwDspEqualizerQuietly(sessionId: Int) {
        if (!attachHwDspEqualizer) return
        // «Mejoras de sonido» already puts a real equalizer on the music session.
        if (channelId == Channel.ID_AUD && com.headqlink.unit.sound.SoundFx.ownsEqualizer()) return
        if (sessionId != AudioManager.AUDIO_SESSION_ID_GENERATE && sessionId > 0) {
            try {
                equalizer?.release()
                val eq = Equalizer(0, sessionId)
                eq.enabled = true
                equalizer = eq
                AppLog.i("Attached dummy Equalizer to audioSessionId $sessionId to trigger HW DSP")
            } catch (t: Throwable) {
                // Ignore if Equalizer or AudioEffect is unsupported on device
            }
        }
    }

    fun write(buffer: ByteArray, offset: Int, size: Int) {
        if (!isRunning) return

        var data: ByteArray? = null
        try {
            data = obtainAudioBuffer(size)
            System.arraycopy(buffer, offset, data, 0, size)
            val success = dataQueue.offer(AudioChunk(data, size), 5, TimeUnit.MILLISECONDS)
            if (!success) {
                recycleAudioBuffer(data)
                AppLog.w("Audio queue is full, dropping audio frame to prevent stalling")
            }
        } catch (e: InterruptedException) {
            data?.let { recycleAudioBuffer(it) }
            Thread.currentThread().interrupt()
            AppLog.w("Interrupted while putting audio data to queue")
        }
    }

    fun setGain(gain: Float) {
        AppLog.d("AudioTrackWrapper: updating gain to $gain")
        setVolume(gain)
    }

    fun stopPlayback() {
        isRunning = false
        // Pause and flush before interrupting so any blocking AudioTrack.write() returns immediately
        // instead of stalling teardown.
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
        }
        this.interrupt()
    }

    private fun cleanup() {
        drainQueuedAudio()
        audioBufferPool.clear()

        // 1. Stop the decoder to stop producing new output buffers
        try {
            decoder?.stop()
            decoder?.release()
            decoder = null
        } catch (e: Exception) {
            AppLog.e("Error releasing audio decoder", e)
        }

        // 2. Wait for AAC writes that were already submitted to the executor
        writeExecutor?.let { exec ->
            exec.shutdown()
            try {
                if (!exec.awaitTermination(1, TimeUnit.SECONDS)) {
                    AppLog.w("Audio write executor did not terminate in time")
                    exec.shutdownNow()
                }
            } catch (e: InterruptedException) {
                AppLog.w("Audio write executor interrupted during shutdown")
                exec.shutdownNow()
            }
            Unit
        }

        if (mixer != null) {
            mixer.unregisterChannel(channelId)
        }

        // 3. Release optional HW DSP equalizer before tearing down AudioTrack
        runCatching { equalizer?.release() }
        equalizer = null
        if (soundFxSession > 0) {
            runCatching { com.headqlink.unit.sound.SoundFx.release(soundFxSession) }
            soundFxSession = 0
        }

        // 4. Stop and flush the AudioTrack cleanly without a multi-second drain stall
        val track = audioTrack
        if (track != null) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                }
                if (track.playState != AudioTrack.PLAYSTATE_STOPPED) {
                    track.stop()
                }
            } catch (e: Exception) {
                AppLog.e("Error during audio track cleanup", e)
            }
        }

        // 5. Release the AudioTrack
        try {
            audioTrack?.release()
        } catch (e: Exception) {
            AppLog.e("Error releasing audio track", e)
        }

        // 6. Clean up the codec handler thread
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
                codecHandlerThread?.quitSafely()
            } else {
                codecHandlerThread?.quit()
            }
            codecHandlerThread = null
        } catch (e: Exception) {
            AppLog.e("Error quitting codec thread", e)
        }
    }

    private fun obtainAudioBuffer(size: Int): ByteArray {
        while (true) {
            val pooled = audioBufferPool.poll() ?: return ByteArray(maxOf(size, MIN_POOLED_AUDIO_BUFFER_SIZE))
            if (pooled.size >= size) return pooled
        }
    }

    private fun recycleAudioBuffer(buffer: ByteArray) {
        if (audioBufferPool.size < AUDIO_BUFFER_POOL_LIMIT) {
            audioBufferPool.offer(buffer)
        }
    }

    private fun drainQueuedAudio() {
        while (true) {
            val chunk = dataQueue.poll() ?: break
            recycleAudioBuffer(chunk.data)
        }
    }
}
