package com.selfuse.jarviswatch.net

import android.content.Context
import com.selfuse.jarviswatch.Prefs
import com.selfuse.jarviswatch.agent.WatchMemo
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class SessionInfo(
    val index: Int,
    val convId: String,
    val title: String,
    val workspace: String,
    val runState: String,
    val stepCount: Int,
)

data class VoiceResponse(
    val transcript: String,
    val intent: String,
    val speech: String,
    val audioUrl: String,
    val focusConvId: String,
    val focusTitle: String,
    val autoListen: Boolean,
    val fleet: List<SessionInfo>,
    val runningCount: Int,
)

data class VertexProvisionResult(
    val configured: Boolean,
    val saJson: String = "",
    val projectId: String = "",
    val location: String = "global",
    val fallbackLocation: String = "us-central1",
    val model: String = "gemini-2.5-flash",
    val ttsVoice: String = "cmn-CN-Wavenet-B",
)

data class SyncMemosResult(
    val ok: Boolean,
    val syncedCount: Int,
    val speech: String,
    val audioUrl: String,
    val focusConvId: String,
    val focusTitle: String,
)

data class PcReportResult(
    val ok: Boolean,
    val convId: String,
    val title: String,
    val workspace: String,
    val runState: String,
    val summaryText: String,
    val rawText: String,
)

object CommanderClient {
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(90, TimeUnit.SECONDS)
        .build()

    fun fetchFleet(ctx: Context): Pair<Int, List<SessionInfo>>? {
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/fleet")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .get()
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string().orEmpty())
                parseFleet(obj)
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun sendVoiceWav(
        ctx: Context,
        wavBytes: ByteArray,
        focusConvId: String,
        pendingAlertId: String,
        expectNextStep: Boolean,
    ): VoiceResponse? {
        val body = wavBytes.toRequestBody("audio/wav".toMediaType())
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/voice")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .header("X-Focus-Conv-Id", focusConvId)
            .header("X-Pending-Alert-Id", pendingAlertId)
            .header("X-Expect-Next-Step", if (expectNextStep) "1" else "0")
            .post(body)
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                parseVoiceResponse(JSONObject(resp.body?.string().orEmpty()))
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun sendAction(
        ctx: Context,
        action: String,
        convId: String = "",
        detailed: Boolean = false,
        text: String = "",
    ): VoiceResponse? {
        val payload = JSONObject().apply {
            put("action", action)
            put("conv_id", convId)
            put("detailed", detailed)
            put("text", text)
        }.toString()
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/action")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                parseVoiceResponse(JSONObject(resp.body?.string().orEmpty()))
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun fetchAudioBytes(ctx: Context, relativeUrl: String): ByteArray? {
        if (relativeUrl.isBlank()) return null
        val fullUrl = if (relativeUrl.startsWith("http")) relativeUrl else "${Prefs.getServerUrl(ctx)}$relativeUrl"
        val req = Request.Builder()
            .url(fullUrl)
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .get()
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes()
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun openWebSocket(ctx: Context, listener: WebSocketListener): WebSocket {
        val base = Prefs.getServerUrl(ctx)
        val wsBase = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> "ws://$base"
        }
        val req = Request.Builder()
            .url("$wsBase/ws?token=${Prefs.getAuthToken(ctx)}")
            .build()
        return http.newWebSocket(req, listener)
    }

    fun fetchVertexProvision(ctx: Context): VertexProvisionResult? {
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/provision/vertex")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .get()
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string().orEmpty())
                if (!obj.optBoolean("configured", false)) {
                    return VertexProvisionResult(configured = false)
                }
                VertexProvisionResult(
                    configured = true,
                    saJson = obj.optString("sa_json", ""),
                    projectId = obj.optString("project_id", ""),
                    location = obj.optString("location", "global"),
                    fallbackLocation = obj.optString("fallback_location", "us-central1"),
                    model = obj.optString("model", "gemini-2.5-flash"),
                    ttsVoice = obj.optString("tts_voice", "cmn-CN-Wavenet-B"),
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun syncMemosToPc(
        ctx: Context,
        memos: List<WatchMemo>,
        targetHint: String,
        focusConvId: String = "",
    ): SyncMemosResult? {
        val arr = JSONArray()
        for (m in memos) {
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("content", m.content)
                    put("created_at", m.createdAt)
                }
            )
        }
        val payload = JSONObject().apply {
            put("action", "sync_memos")
            put("conv_id", focusConvId)
            put("target_hint", targetHint)
            put("memos", arr)
        }.toString()
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/action")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string().orEmpty())
                SyncMemosResult(
                    ok = obj.optBoolean("ok", false),
                    syncedCount = obj.optInt("synced_count", 0),
                    speech = obj.optString("speech", ""),
                    audioUrl = obj.optString("audio_url", ""),
                    focusConvId = obj.optString("focus_conv_id", ""),
                    focusTitle = obj.optString("focus_title", ""),
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun fetchSessionReportText(
        ctx: Context,
        convId: String = "",
        targetHint: String = "",
    ): PcReportResult? {
        val payload = JSONObject().apply {
            put("action", "report_text")
            put("conv_id", convId)
            put("target_hint", targetHint)
        }.toString()
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/action")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string().orEmpty())
                PcReportResult(
                    ok = obj.optBoolean("ok", false),
                    convId = obj.optString("conv_id", ""),
                    title = obj.optString("title", ""),
                    workspace = obj.optString("workspace", ""),
                    runState = obj.optString("run_state", "idle"),
                    summaryText = obj.optString("summary_text", ""),
                    rawText = obj.optString("raw_text", ""),
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun dispatchInstruction(
        ctx: Context,
        instruction: String,
        convId: String = "",
        targetHint: String = "",
    ): Pair<Boolean, String> {
        val payload = JSONObject().apply {
            put("action", "send")
            put("conv_id", convId)
            put("target_hint", targetHint)
            put("text", instruction)
        }.toString()
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/action")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false to "HTTP ${resp.code}"
                val obj = JSONObject(resp.body?.string().orEmpty())
                obj.optBoolean("ok", false) to obj.optString("speech", "")
            }
        } catch (_: Throwable) {
            false to "未能连接电脑总管"
        }
    }

    fun createNewSession(ctx: Context, prompt: String): Pair<Boolean, String> {
        val payload = JSONObject().apply {
            put("action", "new_conv")
            put("text", prompt)
        }.toString()
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/action")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false to "HTTP ${resp.code}"
                val obj = JSONObject(resp.body?.string().orEmpty())
                obj.optBoolean("ok", false) to obj.optString("speech", "")
            }
        } catch (_: Throwable) {
            false to "未能连接电脑总管"
        }
    }

    fun parseFleet(obj: JSONObject): Pair<Int, List<SessionInfo>> {
        val arr = obj.optJSONArray("conversations") ?: JSONArray()
        val list = ArrayList<SessionInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            list.add(
                SessionInfo(
                    index = it.optInt("index", i + 1),
                    convId = it.optString("conv_id"),
                    title = it.optString("title", "未命名会话"),
                    workspace = it.optString("workspace", ""),
                    runState = it.optString("run_state", "idle"),
                    stepCount = it.optInt("step_count", 0),
                )
            )
        }
        return obj.optInt("running_count", 0) to list
    }

    private fun parseVoiceResponse(obj: JSONObject): VoiceResponse {
        val fleetObj = obj.optJSONObject("fleet")
        val (running, list) = if (fleetObj != null) parseFleet(fleetObj) else (0 to emptyList())
        return VoiceResponse(
            transcript = obj.optString("transcript", ""),
            intent = obj.optString("intent", ""),
            speech = obj.optString("speech", ""),
            audioUrl = obj.optString("audio_url", ""),
            focusConvId = obj.optString("focus_conv_id", ""),
            focusTitle = obj.optString("focus_title", ""),
            autoListen = obj.optBoolean("auto_listen", false),
            fleet = list,
            runningCount = running,
        )
    }
}
