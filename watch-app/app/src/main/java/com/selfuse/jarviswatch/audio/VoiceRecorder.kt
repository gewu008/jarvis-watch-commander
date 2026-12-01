package com.selfuse.jarviswatch.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.sqrt

class VoiceRecorder {
    @Volatile
    private var recording = false

    @Volatile
    private var manualStop = false

    private var worker: Thread? = null

    fun isRecording(): Boolean = recording

    @SuppressLint("MissingPermission")
    fun start(
        maxDurationMs: Long = 45_000L,
        silenceStopMs: Long = 2_200L,
        shortSilenceStopMs: Long = 1_300L,
        minRecordMs: Long = 1_100L,
        noSpeechGraceMs: Long = 8_000L,
        onRms: (Float) -> Unit,
        onElapsedSec: (Int) -> Unit = {},
        onFinished: (ByteArray?) -> Unit,
    ) {
        if (recording) return
        recording = true
        manualStop = false
        worker = thread(start = true, isDaemon = true, name = "JarvisVoiceRec") {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(3200)

            var recorder: AudioRecord? = null
            val pcmOut = ByteArrayOutputStream(sampleRate * 8)
            var heardSpeech = false
            var autoAbortedNoSpeech = false
            var voicedDurationMs = 0L
            var peakRms = 0f
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2,
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recording = false
                    onFinished(null)
                    return@thread
                }
                recorder.startRecording()
                val buf = ShortArray(minBuf / 2)
                val tStart = System.currentTimeMillis()
                var lastSpeechAt = tStart
                var lastSecNotified = -1

                // Adaptive ambient noise floor over the first 250ms
                var noiseAccum = 0f
                var noiseFrames = 0
                var noiseFloor = 0.006f
                var errReads = 0

                while (recording) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read <= 0) {
                        errReads++
                        if (errReads >= 25 || (System.currentTimeMillis() - tStart) >= maxDurationMs) {
                            break
                        }
                        runCatching { Thread.sleep(15L) }
                        continue
                    }
                    errReads = 0

                    val bb = ByteBuffer.allocate(read * 2).order(ByteOrder.LITTLE_ENDIAN)
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = buf[i]
                        bb.putShort(s)
                        val norm = s / 32768.0
                        sumSq += norm * norm
                    }
                    pcmOut.write(bb.array())

                    val rms = sqrt(sumSq / read).toFloat()
                    if (rms > peakRms) peakRms = rms
                    val level = (rms * 8.5f).coerceIn(0f, 1f)
                    onRms(level)

                    val now = System.currentTimeMillis()
                    val elapsed = now - tStart
                    val sec = (elapsed / 1000L).toInt()
                    if (sec != lastSecNotified) {
                        lastSecNotified = sec
                        onElapsedSec(sec)
                    }

                    if (elapsed <= 250L) {
                        noiseAccum += rms
                        noiseFrames++
                        if (noiseFrames > 0) {
                            noiseFloor = (noiseAccum / noiseFrames).coerceIn(0.004f, 0.020f)
                        }
                    }

                    val speechThreshold = max(0.011f, noiseFloor * 2.2f)
                    if (rms > speechThreshold) {
                        heardSpeech = true
                        lastSpeechAt = now
                        voicedDurationMs += (read * 1000L) / sampleRate
                    }

                    val activeSilenceMs = if (voicedDurationMs < 2_500L) shortSilenceStopMs else silenceStopMs
                    if (elapsed >= maxDurationMs) break
                    if (heardSpeech && elapsed >= minRecordMs && (now - lastSpeechAt) >= activeSilenceMs) {
                        break
                    }
                    if (!heardSpeech && elapsed >= noSpeechGraceMs) {
                        autoAbortedNoSpeech = true
                        break
                    }
                }
            } catch (_: Throwable) {
                recording = false
                onFinished(null)
                return@thread
            } finally {
                recording = false
                try {
                    recorder?.stop()
                } catch (_: Throwable) {
                }
                try {
                    recorder?.release()
                } catch (_: Throwable) {
                }
                onRms(0f)
            }

            val pcm = pcmOut.toByteArray()
            val shouldDeliver = when {
                manualStop -> pcm.size >= 8000 && peakRms >= 0.018f // User tapped early, still require speech energy
                autoAbortedNoSpeech || !heardSpeech -> false
                voicedDurationMs < 350L || peakRms < 0.030f -> false // Anti-hallucination energy+duration gate
                else -> pcm.size >= 6400
            }
            if (!shouldDeliver) {
                onFinished(null)
            } else {
                onFinished(wrapWav(pcm, sampleRate, 1, 16))
            }
        }
    }

    fun stop(userInitiated: Boolean = false) {
        if (userInitiated) {
            manualStop = true
        }
        recording = false
    }

    private fun wrapWav(pcm: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val totalDataLen = pcm.size + 36
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort((channels * bitsPerSample / 8).toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcm.size)
        }.array()
        return ByteArray(header.size + pcm.size).also {
            System.arraycopy(header, 0, it, 0, header.size)
            System.arraycopy(pcm, 0, it, header.size, pcm.size)
        }
    }
}
