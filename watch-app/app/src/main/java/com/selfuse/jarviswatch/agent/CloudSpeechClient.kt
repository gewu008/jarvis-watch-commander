package com.selfuse.jarviswatch.agent

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import com.selfuse.jarviswatch.Prefs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.sin

object CloudSpeechClient {
    private const val ENDPOINT = "https://texttospeech.googleapis.com/v1/text:synthesize"
    private const val FALLBACK_VOICE = "cmn-CN-Standard-B"

    /**
     * Synthesize 24kHz LINEAR16 WAV via Google Cloud Text-to-Speech (covered by $300 GCP trial credits).
     * Returns null when API is unavailable/disabled so caller cleanly falls back to LocalFallbackSpeaker.
     */
    fun synthesizeWav(ctx: Context, text: String, client: OkHttpClient? = null): ByteArray? {
        val clean = text.trim()
        if (clean.isBlank()) return null
        if (client == null) {
            return VertexNetworkRouter.acquireSession(ctx, connectSec = 5L, readSec = 15L, writeSec = 10L).use { sess ->
                synthesizeWav(ctx, clean, sess.client)
            }
        }
        val token = VertexAuthClient.getAccessToken(ctx, client).getOrNull() ?: return null
        val projectId = VertexAuthClient.getProjectId(ctx)
        val primaryVoice = Prefs.getVertexTtsVoice(ctx).ifBlank { "cmn-CN-Wavenet-B" }

        val first = callSynthesize(client, token, projectId, clean, primaryVoice, "LINEAR16")
        if (first != null) return first
        if (primaryVoice != FALLBACK_VOICE) {
            return callSynthesize(client, token, projectId, clean, FALLBACK_VOICE, "LINEAR16")
        }
        return null
    }

    /**
     * Synthesize compact MP3 audio (5x-10x smaller than LINEAR16 WAV over Bluetooth).
     */
    fun synthesizeMp3(ctx: Context, text: String, client: OkHttpClient? = null): ByteArray? {
        val clean = text.trim()
        if (clean.isBlank()) return null
        if (client == null) {
            return VertexNetworkRouter.acquireSession(ctx, connectSec = 5L, readSec = 15L, writeSec = 10L).use { sess ->
                synthesizeMp3(ctx, clean, sess.client)
            }
        }
        val token = VertexAuthClient.getAccessToken(ctx, client).getOrNull() ?: return null
        val projectId = VertexAuthClient.getProjectId(ctx)
        val primaryVoice = Prefs.getVertexTtsVoice(ctx).ifBlank { "cmn-CN-Wavenet-B" }

        val first = callSynthesize(client, token, projectId, clean, primaryVoice, "MP3")
        if (first != null) return first
        if (primaryVoice != FALLBACK_VOICE) {
            return callSynthesize(client, token, projectId, clean, FALLBACK_VOICE, "MP3")
        }
        return null
    }

    private fun callSynthesize(
        httpClient: OkHttpClient,
        token: String,
        projectId: String,
        text: String,
        voiceName: String,
        encoding: String,
    ): ByteArray? {
        val payload = JSONObject().apply {
            put("input", JSONObject().put("text", text))
            put(
                "voice",
                JSONObject().apply {
                    put("languageCode", "cmn-CN")
                    put("name", voiceName)
                    put("ssmlGender", "MALE")
                },
            )
            put(
                "audioConfig",
                JSONObject().apply {
                    put("audioEncoding", encoding)
                    if (encoding == "LINEAR16") {
                        put("sampleRateHertz", 24000)
                    }
                    put("speakingRate", 0.98)
                    put("pitch", -3.5)
                },
            )
        }.toString()

        val reqBuilder = Request.Builder()
            .url(ENDPOINT)
            .header("Authorization", "Bearer $token")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (projectId.isNotBlank()) {
            reqBuilder.header("x-goog-user-project", projectId)
        }

        return try {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string().orEmpty())
                val b64 = obj.optString("audioContent").trim()
                if (b64.isBlank()) return null
                Base64.decode(b64, Base64.DEFAULT)
            }
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * On-device Android TextToSpeech fallback with synthetic wave animation
 * so J.A.R.V.I.S. always speaks even if Cloud TTS API is disabled or offline.
 */
class LocalFallbackSpeaker(ctx: Context) {
    private val appCtx = ctx.applicationContext
    @Volatile
    private var ready = false
    @Volatile
    private var speaking = false
    private val uttGen = AtomicLong(0L)
    private var tts: TextToSpeech? = null
    private var pendingText: String? = null
    private var pendingWave: ((Float, FloatArray) -> Unit)? = null
    private var pendingComplete: (() -> Unit)? = null

    fun warmUp() {
        ensureInit()
    }

    private fun ensureInit() {
        if (tts != null) return
        tts = TextToSpeech(appCtx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.let { engine ->
                    engine.language = Locale.SIMPLIFIED_CHINESE
                    engine.setPitch(0.85f)
                    engine.setSpeechRate(0.95f)
                    ready = true
                    val pText = pendingText
                    val pWave = pendingWave
                    val pDone = pendingComplete
                    if (pText != null && pWave != null && pDone != null) {
                        pendingText = null
                        pendingWave = null
                        pendingComplete = null
                        speak(pText, pWave, pDone)
                    }
                }
            } else {
                ready = false
                val cb = pendingComplete
                pendingText = null
                pendingWave = null
                pendingComplete = null
                cb?.invoke()
            }
        }
    }

    fun speak(
        text: String,
        onWave: (rms: Float, bands: FloatArray) -> Unit,
        onComplete: () -> Unit,
    ) {
        val clean = text.trim()
        if (clean.isBlank()) {
            onComplete()
            return
        }
        ensureInit()
        val engine = tts
        if (engine == null || !ready) {
            pendingText = clean
            pendingWave = onWave
            pendingComplete = onComplete
            thread(start = true, isDaemon = true, name = "JarvisTtsWait") {
                Thread.sleep(3000)
                if (!ready && pendingText != null) {
                    val cb = pendingComplete
                    pendingText = null
                    pendingWave = null
                    pendingComplete = null
                    cb?.invoke()
                }
            }
            return
        }

        stop()
        val myGen = uttGen.incrementAndGet()
        speaking = true
        val doneOnce = AtomicBoolean(false)
        fun finishOnce() {
            if (doneOnce.compareAndSet(false, true)) {
                if (uttGen.get() == myGen) {
                    speaking = false
                }
                onWave(0f, FloatArray(12))
                onComplete()
            }
        }

        val uttId = UUID.randomUUID().toString()
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (uttGen.get() == myGen) {
                    startPulseLoop(myGen, onWave)
                }
            }

            override fun onDone(utteranceId: String?) {
                finishOnce()
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                finishOnce()
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                finishOnce()
            }
        })
        val code = engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, uttId)
        if (code != TextToSpeech.SUCCESS) {
            finishOnce()
        }
    }

    private fun startPulseLoop(gen: Long, onWave: (rms: Float, bands: FloatArray) -> Unit) {
        thread(start = true, isDaemon = true, name = "JarvisLocalWave") {
            var t = 0f
            val bands = FloatArray(12)
            while (speaking && uttGen.get() == gen) {
                for (i in bands.indices) {
                    bands[i] = (0.28f + 0.52f * abs(sin(t * 1.4f + i * 0.55f))).coerceIn(0f, 1f)
                }
                val rms = bands.average().toFloat().coerceIn(0f, 1f)
                onWave(rms, bands.copyOf())
                t += 0.25f
                try {
                    Thread.sleep(45L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    fun stop() {
        uttGen.incrementAndGet()
        speaking = false
        val cb = pendingComplete
        pendingText = null
        pendingWave = null
        pendingComplete = null
        cb?.invoke()
        runCatching { tts?.stop() }
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }
}
