package com.selfuse.jarviswatch.net

import android.content.Context
import com.selfuse.jarviswatch.Prefs
import com.selfuse.jarviswatch.agent.VertexNetworkRouter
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
    val model: String = "gemini-3-flash-preview",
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

    @Volatile
    var preferBluetoothForPc: Boolean = false
        private set

    @Volatile
    var lastPcReachable: Boolean = false
        private set

    @Volatile
    var lastPcCheckMs: Long = 0L
        private set

    private fun defaultClient(connectSec: Long, readSec: Long, writeSec: Long): OkHttpClient {
        return http.newBuilder()
            .connectTimeout(connectSec, TimeUnit.SECONDS)
            .readTimeout(readSec, TimeUnit.SECONDS)
            .writeTimeout(writeSec, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Execute a call against the PC Sidecar with automatic dual-path failover between
     * system default network (LAN/BT) and explicit TRANSPORT_BLUETOOTH companion proxy
     * (fixes dual-subnet Watch Wi-Fi 192.168.3.x failing to reach 192.168.8.x LAN).
     */
    fun <T> executeWithTransportFallback(
        ctx: Context,
        connectSec: Long = 2L,
        readSec: Long = 15L,
        writeSec: Long = 15L,
        call: (OkHttpClient) -> T?,
    ): T? {
        fun tryDefault(): T? = runCatching { call(defaultClient(connectSec, readSec, writeSec)) }.getOrNull()

        fun tryBluetooth(): T? = runCatching {
            VertexNetworkRouter.acquireSession(ctx, connectSec = connectSec, readSec = readSec, writeSec = writeSec).use { sess ->
                if (!sess.usingBluetooth) return@use null
                call(sess.client)
            }
        }.getOrNull()

        val tryBtFirst = preferBluetoothForPc
        val first = if (tryBtFirst) tryBluetooth() else tryDefault()
        if (first != null) {
            preferBluetoothForPc = tryBtFirst
            lastPcReachable = true
            lastPcCheckMs = System.currentTimeMillis()
            return first
        }

        val second = if (tryBtFirst) tryDefault() else tryBluetooth()
        if (second != null) {
            preferBluetoothForPc = !tryBtFirst
            lastPcReachable = true
            lastPcCheckMs = System.currentTimeMillis()
            return second
        }

        lastPcReachable = false
        lastPcCheckMs = System.currentTimeMillis()
        return null
    }

    fun checkHealth(ctx: Context): Boolean {
        val ok = executeWithTransportFallback(ctx, connectSec = 2L, readSec = 3L, writeSec = 3L) { client ->
            val req = Request.Builder()
                .url("${Prefs.getServerUrl(ctx)}/health")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) true else null
            }
        }
        return ok == true
    }

    fun fetchFleet(ctx: Context): Pair<Int, List<SessionInfo>>? {
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/fleet")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .get()
            .build()
        return executeWithTransportFallback(ctx, connectSec = 2L, readSec = 10L, writeSec = 10L) { client ->
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val obj = JSONObject(resp.body?.string().orEmpty())
                parseFleet(obj)
            }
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
        return executeWithTransportFallback(ctx, connectSec = 2L, readSec = 15L, writeSec = 10L) { client ->
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.bytes()
            }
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
            .url("$wsBase/ws")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .build()

        if (preferBluetoothForPc) {
            val btWs = runCatching {
                VertexNetworkRouter.acquireSession(ctx, connectSec = 3L, readSec = 0L, writeSec = 15L).use { sess ->
                    if (!sess.usingBluetooth) null else sess.client.newBuilder().pingInterval(90, TimeUnit.SECONDS).build()
                }
            }.getOrNull()
            if (btWs != null) {
                return btWs.newWebSocket(req, listener)
            }
        }
        return http.newWebSocket(req, listener)
    }

    fun fetchVertexProvision(ctx: Context): VertexProvisionResult? {
        val req = Request.Builder()
            .url("${Prefs.getServerUrl(ctx)}/api/provision/vertex")
            .header("Authorization", "Bearer ${Prefs.getAuthToken(ctx)}")
            .get()
            .build()
        return executeWithTransportFallback(ctx, connectSec = 2L, readSec = 10L, writeSec = 10L) { client ->
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val obj = JSONObject(resp.body?.string().orEmpty())
                if (!obj.optBoolean("configured", false)) {
                    return@use VertexProvisionResult(configured = false)
                }
                VertexProvisionResult(
                    configured = true,
                    saJson = obj.optString("sa_json", ""),
                    projectId = obj.optString("project_id", ""),
                    location = obj.optString("location", "global"),
                    fallbackLocation = obj.optString("fallback_location", "us-central1"),
                    model = obj.optString("model", "gemini-3-flash-preview"),
                    ttsVoice = obj.optString("tts_voice", "cmn-CN-Wavenet-B"),
                )
            }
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
        return executeWithTransportFallback(ctx, connectSec = 2L, readSec = 15L, writeSec = 15L) { client ->
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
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
        return executeWithTransportFallback(ctx, connectSec = 2L, readSec = 15L, writeSec = 10L) { client ->
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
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
        return executeWithTransportFallback(ctx, connectSec = 2L, readSec = 20L, writeSec = 15L) { client ->
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use (false to "HTTP ${resp.code}")
                val obj = JSONObject(resp.body?.string().orEmpty())
                obj.optBoolean("ok", false) to obj.optString("speech", "")
            }
        } ?: (false to "未能连接电脑总管")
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
        return executeWithTransportFallback(ctx, connectSec = 2L, readSec = 20L, writeSec = 15L) { client ->
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use (false to "HTTP ${resp.code}")
                val obj = JSONObject(resp.body?.string().orEmpty())
                obj.optBoolean("ok", false) to obj.optString("speech", "")
            }
        } ?: (false to "未能连接电脑总管")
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
}
