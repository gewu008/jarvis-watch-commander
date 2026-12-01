package com.selfuse.jarviswatch.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

class AudioWavePlayer {
    @Volatile
    private var playing = false
    private val playGen = AtomicLong(0L)
    private var track: AudioTrack? = null
    private var mp: MediaPlayer? = null

    fun stop() {
        playGen.incrementAndGet()
        playing = false
        try {
            track?.pause()
            track?.flush()
            track?.release()
        } catch (_: Throwable) {
        }
        track = null
        try {
            mp?.stop()
            mp?.release()
        } catch (_: Throwable) {
        }
        mp = null
    }

    fun playWavBytes(
        wavBytes: ByteArray,
        onWave: (rms: Float, bands: FloatArray) -> Unit,
        onComplete: () -> Unit,
    ) {
        stop()
        if (wavBytes.size < 48) {
            onComplete()
            return
        }
        playing = true
        thread(start = true, isDaemon = true, name = "JarvisWavPlayer") {
            val bands = FloatArray(12)
            try {
                // Locate sampleRate and "data" chunk robustly
                val bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
                val sampleRate = bb.getInt(24).coerceIn(8000, 48000)
                val channels = bb.getShort(22).toInt().coerceIn(1, 2)
                var dataOffset = 44
                var dataLen = wavBytes.size - 44
                var pos = 12
                while (pos + 8 <= wavBytes.size) {
                    val id = String(wavBytes, pos, 4, Charsets.US_ASCII)
                    val sz = bb.getInt(pos + 4).coerceAtLeast(0)
                    if (id == "data") {
                        dataOffset = pos + 8
                        dataLen = min(sz, wavBytes.size - dataOffset)
                        break
                    }
                    pos += 8 + sz
                }

                val chMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(2048)
                val at = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(chMask)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track = at
                at.play()

                val chunkBytes = 1920 // ~40ms at 24kHz mono 16-bit
                var offset = dataOffset
                val end = dataOffset + dataLen
                while (playing && offset < end) {
                    val n = min(chunkBytes, end - offset)
                    val written = at.write(wavBytes, offset, n)
                    if (written > 0) {
                        computeBands(wavBytes, offset, written, bands)
                        val rms = bands.average().toFloat().coerceIn(0f, 1f)
                        onWave(rms, bands.copyOf())
                        offset += written
                    } else {
                        break
                    }
                }
                if (playing) {
                    Thread.sleep(160)
                }
            } catch (_: Throwable) {
            } finally {
                playing = false
                onWave(0f, FloatArray(12))
                try {
                    track?.stop()
                    track?.release()
                } catch (_: Throwable) {
                }
                track = null
                onComplete()
            }
        }
    }

    fun playRawMp3(ctx: Context, rawResId: Int, onComplete: () -> Unit = {}) {
        stop()
        try {
            val player = MediaPlayer.create(ctx, rawResId)
            if (player == null) {
                onComplete()
                return
            }
            mp = player
            player.setOnCompletionListener {
                try {
                    it.release()
                } catch (_: Throwable) {
                }
                if (mp === it) mp = null
                onComplete()
            }
            player.start()
        } catch (_: Throwable) {
            onComplete()
        }
    }

    fun playMp3Bytes(
        ctx: Context,
        mp3Bytes: ByteArray,
        onWave: (rms: Float, bands: FloatArray) -> Unit,
        onComplete: () -> Unit = {},
    ) {
        stop()
        if (mp3Bytes.size < 64) {
            onComplete()
            return
        }
        val myGen = playGen.incrementAndGet()
        playing = true
        val doneOnce = AtomicBoolean(false)
        fun finishOnce() {
            if (doneOnce.compareAndSet(false, true)) {
                playing = false
                onWave(0f, FloatArray(12))
                onComplete()
            }
        }

        thread(start = true, isDaemon = true, name = "JarvisMp3Play") {
            var localPlayer: MediaPlayer? = null
            try {
                if (myGen != playGen.get() || !playing) {
                    finishOnce()
                    return@thread
                }
                val tmpFile = File(ctx.cacheDir, "jarvis_reply_tts.mp3")
                tmpFile.writeBytes(mp3Bytes)
                if (myGen != playGen.get() || !playing) {
                    finishOnce()
                    return@thread
                }

                localPlayer = MediaPlayer()
                synchronized(this@AudioWavePlayer) {
                    if (myGen != playGen.get() || !playing) {
                        runCatching { localPlayer.release() }
                        finishOnce()
                        return@thread
                    }
                    mp = localPlayer
                }

                localPlayer.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                localPlayer.setDataSource(tmpFile.absolutePath)
                localPlayer.setOnCompletionListener { player ->
                    runCatching { player.release() }
                    synchronized(this@AudioWavePlayer) {
                        if (mp === player) mp = null
                    }
                    finishOnce()
                }
                localPlayer.setOnErrorListener { player, _, _ ->
                    runCatching { player.release() }
                    synchronized(this@AudioWavePlayer) {
                        if (mp === player) mp = null
                    }
                    finishOnce()
                    true
                }
                localPlayer.prepare()
                if (myGen != playGen.get() || !playing) {
                    runCatching { localPlayer.release() }
                    synchronized(this@AudioWavePlayer) {
                        if (mp === localPlayer) mp = null
                    }
                    finishOnce()
                    return@thread
                }
                localPlayer.start()

                var t = 0f
                val bands = FloatArray(12)
                while (playing && myGen == playGen.get()) {
                    val active = runCatching { localPlayer.isPlaying }.getOrDefault(false)
                    if (!active && t > 0.4f) break
                    for (i in bands.indices) {
                        bands[i] = (0.30f + 0.56f * abs(sin(t * 1.55f + i * 0.58f))).coerceIn(0f, 1f)
                    }
                    onWave(bands.average().toFloat().coerceIn(0f, 1f), bands.copyOf())
                    t += 0.25f
                    try {
                        Thread.sleep(45L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } catch (_: Throwable) {
                runCatching { localPlayer?.release() }
                synchronized(this@AudioWavePlayer) {
                    if (mp === localPlayer) mp = null
                }
                finishOnce()
            }
        }
    }

    private fun computeBands(pcm: ByteArray, offset: Int, len: Int, out: FloatArray) {
        val sampleCount = len / 2
        if (sampleCount <= 0) {
            out.fill(0f)
            return
        }
        val step = (sampleCount / out.size).coerceAtLeast(1)
        val bb = ByteBuffer.wrap(pcm, offset, len).order(ByteOrder.LITTLE_ENDIAN)
        for (b in out.indices) {
            val start = b * step
            val end = min(sampleCount, start + step)
            var sumSq = 0.0
            var cnt = 0
            for (i in start until end) {
                val s = bb.getShort(offset + i * 2) / 32768.0
                sumSq += s * s
                cnt++
            }
            val rms = if (cnt > 0) sqrt(sumSq / cnt).toFloat() else 0f
            val gain = (rms * 5.2f).coerceIn(0f, 1f)
            // Subtle neighbor smoothing for clean organic blade movement
            out[b] = (out[b] * 0.3f + gain * 0.7f + abs(gain) * 0.1f).coerceIn(0f, 1f)
        }
    }
}
