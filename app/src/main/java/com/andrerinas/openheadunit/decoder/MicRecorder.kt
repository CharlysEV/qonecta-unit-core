package com.andrerinas.openheadunit.decoder

import com.andrerinas.openheadunit.R
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * On-demand head-unit microphone capture for Qonecta Unit.
 *
 * Disabled by default ([Settings.experimentalCarMicEnabled] == false) so Android Auto omits
 * Channel.ID_MIC and captures voice on the phone with zero Audio HAL impact.
 *
 * When the user explicitly enables the lab toggle and grants RECORD_AUDIO, opens a single
 * AudioRecord using [MediaRecorder.AudioSource.VOICE_COMMUNICATION] (7) at 16 kHz mono PCM16
 * — the Qualcomm `msmnile` / Leapmotor C10 audio route documented by CPC200-CCPA — without
 * probing loops, Bluetooth SCO, AudioManager.setMode(), or MAX_PRIORITY threads.
 */
class MicRecorder(private val sampleRate: Int, private val context: Context) {

    interface Listener {
        fun onMicDataAvailable(mic_buf: ByteArray, mic_audio_len: Int)
    }

    data class SelfTestResult(
        val ok: Boolean,
        val peak: Int,
        val rms: Int,
        val totalBytes: Int,
        val chunks: Int,
        val error: String? = null,
    )

    var listener: Listener? = null

    private val running = AtomicBoolean(false)
    @Volatile
    private var recorder: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var worker: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(): Int {
        if (!canHeadUnitCaptureAudio(context)) {
            AppLog.i("MicRecorder: Head-unit mic capture disabled (using phone mic).")
            return -1
        }
        if (!running.compareAndSet(false, true)) {
            return 0
        }

        val captureRate = if (sampleRate == 8000 || sampleRate == 16000) sampleRate else DEFAULT_SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            captureRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            AppLog.e("MicRecorder: getMinBufferSize failed ($minBuf) for rate=$captureRate")
            running.set(false)
            return -1
        }

        val bufferSize = maxOf(minBuf * 2, READ_CHUNK_BYTES * 4)
        val audioRecord = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                captureRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
        } catch (t: Throwable) {
            AppLog.e("MicRecorder: AudioRecord init threw for VOICE_COMMUNICATION", t)
            running.set(false)
            return -1
        }

        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            AppLog.e("MicRecorder: AudioRecord not initialized (state=${audioRecord.state})")
            runCatching { audioRecord.release() }
            running.set(false)
            return -1
        }

        attachEffects(audioRecord.audioSessionId)
        recorder = audioRecord

        return try {
            audioRecord.startRecording()
            AppLog.i(
                "MicRecorder: started VOICE_COMMUNICATION(7) rate=${captureRate}Hz " +
                    "buf=${bufferSize}B session=${audioRecord.audioSessionId}"
            )
            worker = Thread({ captureLoop(audioRecord) }, "qonecta-aa-mic").apply {
                isDaemon = true
                start()
            }
            0
        } catch (t: Throwable) {
            AppLog.e("MicRecorder: startRecording failed", t)
            stop()
            -1
        }
    }

    private fun attachEffects(sessionId: Int) {
        val settings = Settings(context)
        if (settings.micEchoCanceler) {
            runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                }
            }
        }
        if (settings.micNoiseSuppressor) {
            runCatching {
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                }
            }
        }
        if (settings.micAutoGainControl) {
            runCatching {
                if (AutomaticGainControl.isAvailable()) {
                    agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
                }
            }
        }
    }

    private fun captureLoop(audioRecord: AudioRecord) {
        val buf = ByteArray(READ_CHUNK_BYTES)
        var chunkIndex = 0
        var lastLevelLogMs = 0L
        try {
            while (running.get()) {
                val read = audioRecord.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                if (read < 0) {
                    if (running.get()) AppLog.e("MicRecorder: read error $read")
                    break
                }
                if (read == 0) continue

                chunkIndex++
                val nowMs = System.currentTimeMillis()
                if (chunkIndex <= 3 || nowMs - lastLevelLogMs >= 1000L) {
                    lastLevelLogMs = nowMs
                    val (peak, rms) = measurePcm16(buf, read)
                    AppLog.i("MicRecorder: chunk#$chunkIndex bytes=$read peak=$peak rms=$rms")
                }

                listener?.onMicDataAvailable(buf, read)
            }
        } catch (t: Throwable) {
            if (running.get()) AppLog.e("MicRecorder: capture loop failed", t)
        } finally {
            running.set(false)
        }
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        val current = recorder
        recorder = null
        if (current != null) {
            runCatching {
                if (wasRunning) current.stop()
            }
            runCatching { current.release() }
        }
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        runCatching { agc?.release() }
        agc = null

        worker?.let { t ->
            if (Thread.currentThread() !== t) {
                runCatching { t.join(STOP_JOIN_MS) }
                if (t.isAlive) t.interrupt()
            }
        }
        worker = null
    }

    companion object {
        const val SOURCE_BLUETOOTH_SCO = 4
        private const val DEFAULT_SAMPLE_RATE = 16000
        private const val READ_CHUNK_BYTES = 2048
        private const val STOP_JOIN_MS = 500L

        fun canHeadUnitCaptureAudio(context: Context): Boolean {
            if (!runCatching { Settings(context).experimentalCarMicEnabled }.getOrDefault(false)) {
                return false
            }
            return runCatching {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        }

        internal fun measurePcm16(bytes: ByteArray, length: Int): Pair<Int, Int> {
            val sampleCount = length / 2
            if (sampleCount <= 0) return 0 to 0
            var peak = 0
            var sumSq = 0.0
            var idx = 0
            while (idx + 1 < length) {
                val lo = bytes[idx].toInt() and 0xFF
                val hi = bytes[idx + 1].toInt()
                val sample = (hi shl 8) or lo
                val mag = abs(sample)
                if (mag > peak) peak = mag
                sumSq += sample.toDouble() * sample.toDouble()
                idx += 2
            }
            val rms = sqrt(sumSq / sampleCount).toInt()
            return peak to rms
        }

        @SuppressLint("MissingPermission")
        fun runSelfTest(context: Context, durationMs: Long = 2000L): SelfTestResult {
            val permGranted = runCatching {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            if (!permGranted) {
                return SelfTestResult(false, 0, 0, 0, 0, context.getString(R.string.qy_mic_no_perm))
            }

            val minBuf = AudioRecord.getMinBufferSize(
                DEFAULT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                return SelfTestResult(false, 0, 0, 0, 0, "AudioRecord.getMinBufferSize=$minBuf")
            }

            val bufferSize = maxOf(minBuf * 2, READ_CHUNK_BYTES * 4)
            val audioRecord = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    DEFAULT_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize,
                )
            } catch (t: Throwable) {
                AppLog.e("MicRecorder.runSelfTest: init failed", t)
                return SelfTestResult(false, 0, 0, 0, 0, t.message ?: t.javaClass.simpleName)
            }

            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { audioRecord.release() }
                return SelfTestResult(
                    false, 0, 0, 0, 0,
                    "STATE_INITIALIZED failed (state=${audioRecord.state})",
                )
            }

            val buf = ByteArray(READ_CHUNK_BYTES)
            var maxPeak = 0
            var totalSq = 0.0
            var totalSamples = 0L
            var totalBytes = 0
            var chunks = 0
            val deadline = System.currentTimeMillis() + durationMs.coerceIn(500L, 5000L)

            try {
                audioRecord.startRecording()
                while (System.currentTimeMillis() < deadline) {
                    val read = audioRecord.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                    if (read < 0) {
                        return SelfTestResult(false, maxPeak, 0, totalBytes, chunks, "read=$read")
                    }
                    if (read == 0) continue
                    chunks++
                    totalBytes += read
                    var i = 0
                    while (i + 1 < read) {
                        val sample = ((buf[i + 1].toInt()) shl 8) or (buf[i].toInt() and 0xFF)
                        val mag = abs(sample)
                        if (mag > maxPeak) maxPeak = mag
                        totalSq += sample.toDouble() * sample.toDouble()
                        totalSamples++
                        i += 2
                    }
                }
                val rms = if (totalSamples > 0L) sqrt(totalSq / totalSamples).toInt() else 0
                AppLog.i(
                    "MicRecorder.runSelfTest(VOICE_COMMUNICATION 16kHz): " +
                        "chunks=$chunks bytes=$totalBytes peak=$maxPeak rms=$rms"
                )
                return SelfTestResult(
                    ok = totalBytes > 0,
                    peak = maxPeak,
                    rms = rms,
                    totalBytes = totalBytes,
                    chunks = chunks,
                    error = if (totalBytes == 0) "0 bytes capturados" else null,
                )
            } catch (t: Throwable) {
                AppLog.e("MicRecorder.runSelfTest: capture failed", t)
                return SelfTestResult(false, maxPeak, 0, totalBytes, chunks, t.message ?: t.javaClass.simpleName)
            } finally {
                runCatching { audioRecord.stop() }
                runCatching { audioRecord.release() }
            }
        }
    }
}
