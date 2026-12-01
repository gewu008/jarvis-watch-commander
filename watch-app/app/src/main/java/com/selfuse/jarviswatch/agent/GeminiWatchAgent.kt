package com.selfuse.jarviswatch.agent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.provider.AlarmClock
import android.util.Base64
import com.selfuse.jarviswatch.Prefs
import com.selfuse.jarviswatch.net.CommanderClient
import com.selfuse.jarviswatch.service.WatchDutyService
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AgentReply(
    val ok: Boolean,
    val speech: String,
    val usedTools: List<String> = emptyList(),
    val errorHint: String = "",
    val transportLabel: String = "",
)

object GeminiWatchAgent {
    // Compact rolling text-only history (never retains raw WAV blobs)
    private val textHistory = ArrayList<Pair<String, String>>(12)
    private const val MAX_HISTORY_TURNS = 6

    private val systemPrompt = """
        你是钢铁侠风格的智能手表管家“贾维斯”（J.A.R.V.I.S.），运行在用户的 Galaxy Watch 8 Classic 上。
        称呼用户为“先生”，用简洁、沉稳、自然的中文口语回答。
        每次回答严格控制在 2 到 4 句短句之内（不超过 140 字），禁止输出 Markdown 符号、代码块、列表编号或网址。
        工具使用规范：
        1. 记事、备忘、待办：调用 add_watch_memo / list_watch_memos / delete_watch_memo。
        2. 手表备忘录默认只存本地，绝不擅自同步；只有当用户明确语音要求“同步给电脑 / 发给窗口”时才调用 sync_memos_to_pc。
        3. 需要查询新闻、天气、实时数据或百科知识时，调用 web_search。
        4. 设置倒计时调用 set_watch_timer；查询电量时间或本地备忘数量调用 get_watch_status。
    """.trimIndent()

    fun processVoice(
        ctx: Context,
        wavBytes: ByteArray,
        focusedConvId: String = "",
        session: VertexNetSession? = null,
    ): AgentReply {
        if (session == null) {
            return VertexNetworkRouter.acquireSession(ctx).use { s ->
                processVoice(ctx, wavBytes, focusedConvId, s)
            }
        }

        val httpClient = session.client
        val transport = session.transportLabel
        val tokenRes = VertexAuthClient.getAccessToken(ctx, httpClient)
        if (tokenRes.isFailure) {
            val msg = tokenRes.exceptionOrNull()?.message ?: "凭证不可用"
            return AgentReply(false, "先生，走${transport}连接大脑未就绪：$msg", errorHint = msg, transportLabel = transport)
        }
        val token = tokenRes.getOrThrow()
        val projectId = VertexAuthClient.getProjectId(ctx)
        if (projectId.isBlank()) {
            return AgentReply(false, "先生，未读取到 GCP 项目编号。", errorHint = "missing_project", transportLabel = transport)
        }

        val contents = JSONArray()
        synchronized(textHistory) {
            for ((uText, aText) in textHistory) {
                contents.put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", uText)))
                    }
                )
                contents.put(
                    JSONObject().apply {
                        put("role", "model")
                        put("parts", JSONArray().put(JSONObject().put("text", aText)))
                    }
                )
            }
        }

        val compactWav = downsampleWav16kTo8k(wavBytes)
        val audioB64 = Base64.encodeToString(compactWav, Base64.NO_WRAP)
        val userTurn = JSONObject().apply {
            put("role", "user")
            put(
                "parts",
                JSONArray().apply {
                    put(
                        JSONObject().put(
                            "inlineData",
                            JSONObject().apply {
                                put("mimeType", "audio/wav")
                                put("data", audioB64)
                            },
                        )
                    )
                    put(JSONObject().put("text", "请听取这段语音指令，必要时调用工具后以贾维斯口吻直接回答先生。"))
                },
            )
        }
        contents.put(userTurn)

        val usedTools = mutableListOf<String>()
        var lastError = ""
        for (round in 0 until 3) {
            val body = JSONObject().apply {
                put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                put("contents", contents)
                put("tools", buildToolDeclarations())
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", 0.4)
                        put("maxOutputTokens", 450)
                        put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                    },
                )
            }

            val respResult = callVertexWithFallback(ctx, httpClient, token, projectId, body)
            if (respResult.isFailure) {
                lastError = respResult.exceptionOrNull()?.message ?: "Vertex 请求失败"
                return AgentReply(false, "先生，连线 Vertex 大脑遇到阻断：$lastError", usedTools, lastError, transport)
            }

            val respJson = respResult.getOrThrow()
            val cand = respJson.optJSONArray("candidates")?.optJSONObject(0)
                ?: return AgentReply(false, "先生，云端暂未返回有效响应。", usedTools, "empty_candidate", transport)

            val modelContent = cand.optJSONObject("content") ?: JSONObject()
            val parts = modelContent.optJSONArray("parts") ?: JSONArray()

            val functionCalls = mutableListOf<JSONObject>()
            val textBuf = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                val fc = p.optJSONObject("functionCall")
                if (fc != null) {
                    functionCalls.add(fc)
                } else {
                    val t = p.optString("text")
                    if (t.isNotBlank()) textBuf.append(t)
                }
            }

            if (functionCalls.isEmpty()) {
                val spoken = cleanSpokenText(textBuf.toString())
                val finalSpeech = spoken.ifBlank { "先生，我已经处理妥当。" }
                recordHistory(usedTools, finalSpeech)
                return AgentReply(true, finalSpeech, usedTools, transportLabel = transport)
            }

            // Append model tool-call turn and execute each declared tool locally
            contents.put(
                JSONObject().apply {
                    put("role", "model")
                    put("parts", parts)
                }
            )
            val responseParts = JSONArray()
            for (fc in functionCalls) {
                val fnName = fc.optString("name").trim()
                val args = fc.optJSONObject("args") ?: JSONObject()
                usedTools.add(fnName)
                val toolOut = executeTool(ctx, httpClient, token, projectId, fnName, args, focusedConvId)
                responseParts.put(
                    JSONObject().put(
                        "functionResponse",
                        JSONObject().apply {
                            put("name", fnName)
                            put("response", toolOut)
                        },
                    )
                )
            }
            contents.put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", responseParts)
                }
            )
        }

        return AgentReply(false, "先生，处理链路略复杂已先行中止，请再试一次。", usedTools, lastError, transport)
    }

    private fun recordHistory(usedTools: List<String>, replyText: String) {
        val userTag = if (usedTools.isEmpty()) "(语音指令)" else "(语音指令，曾调用工具: ${usedTools.joinToString(",")})"
        synchronized(textHistory) {
            textHistory.add(userTag to replyText)
            while (textHistory.size > MAX_HISTORY_TURNS) {
                textHistory.removeAt(0)
            }
        }
    }

    private fun buildEndpointUrl(projectId: String, location: String, model: String): String {
        val loc = location.trim().ifBlank { "global" }
        val host = if (loc == "global") "aiplatform.googleapis.com" else "$loc-aiplatform.googleapis.com"
        return "https://$host/v1/projects/$projectId/locations/$loc/publishers/google/models/$model:generateContent"
    }

    private fun callVertexWithFallback(
        ctx: Context,
        httpClient: OkHttpClient,
        token: String,
        projectId: String,
        body: JSONObject,
    ): Result<JSONObject> {
        val primaryLoc = Prefs.getVertexLocation(ctx)
        val fallbackLoc = Prefs.getVertexFallbackLocation(ctx)
        val model = Prefs.getVertexModel(ctx)

        val primaryUrl = buildEndpointUrl(projectId, primaryLoc, model)
        var res = postVertex(httpClient, primaryUrl, token, body)

        // Retry without thinkingConfig if model/endpoint rejects that optional config field
        val errText = res.exceptionOrNull()?.message.orEmpty()
        if (res.isFailure && errText.contains("400") && errText.contains("thinkingConfig", ignoreCase = true)) {
            val stripped = JSONObject(body.toString())
            stripped.optJSONObject("generationConfig")?.remove("thinkingConfig")
            res = postVertex(httpClient, primaryUrl, token, stripped)
        }

        // Retry on regional fallback (e.g. us-central1) if global returns 404
        val afterErr = res.exceptionOrNull()?.message.orEmpty()
        if (res.isFailure && afterErr.contains("404") && fallbackLoc.isNotBlank() && fallbackLoc != primaryLoc) {
            val fbUrl = buildEndpointUrl(projectId, fallbackLoc, model)
            res = postVertex(httpClient, fbUrl, token, body)
        }
        return res
    }

    private fun postVertex(httpClient: OkHttpClient, url: String, token: String, body: JSONObject): Result<JSONObject> {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val errMsg = runCatching {
                        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
                    }.getOrNull().orEmpty().ifBlank { raw.take(120) }
                    return Result.failure(IllegalStateException("HTTP ${resp.code}: $errMsg"))
                }
                Result.success(JSONObject(raw))
            }
        } catch (_: SocketTimeoutException) {
            Result.failure(IllegalStateException("请求 Vertex 超时，请检查手机蓝牙代理链路"))
        } catch (_: ConnectException) {
            Result.failure(IllegalStateException("无法连接 Vertex，请确认手机代理已开启"))
        } catch (_: UnknownHostException) {
            Result.failure(IllegalStateException("无法解析 Vertex 域名，请检查手机网络"))
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun executeTool(
        ctx: Context,
        httpClient: OkHttpClient,
        token: String,
        projectId: String,
        name: String,
        args: JSONObject,
        focusedConvId: String,
    ): JSONObject {
        return when (name) {
            "add_watch_memo" -> {
                val content = args.optString("content").trim()
                if (content.isBlank()) {
                    JSONObject().put("ok", false).put("error", "备忘内容为空")
                } else {
                    val memo = WatchMemoStore.add(ctx, content)
                    JSONObject()
                        .put("ok", true)
                        .put("id", memo.id)
                        .put("content", memo.content)
                        .put("unsynced_count", WatchMemoStore.countUnsynced(ctx))
                }
            }

            "list_watch_memos" -> {
                val all = WatchMemoStore.listAll(ctx)
                val arr = JSONArray()
                all.forEachIndexed { idx, m ->
                    arr.put(
                        JSONObject()
                            .put("index", idx + 1)
                            .put("content", m.content)
                            .put("created_at", m.createdAt)
                            .put("synced", m.synced)
                    )
                }
                JSONObject()
                    .put("total", all.size)
                    .put("unsynced", all.count { !it.synced })
                    .put("memos", arr)
            }

            "delete_watch_memo" -> {
                val q = args.optString("query").trim()
                val removed = WatchMemoStore.deleteByQuery(ctx, q)
                JSONObject()
                    .put("removed_count", removed)
                    .put("remaining", WatchMemoStore.listAll(ctx).size)
            }

            "sync_memos_to_pc" -> {
                val hint = args.optString("target_hint").trim()
                val pending = WatchMemoStore.listUnsynced(ctx)
                if (pending.isEmpty()) {
                    JSONObject().put("ok", true).put("synced_count", 0).put("message", "本地没有待同步的新备忘录")
                } else {
                    val res = CommanderClient.syncMemosToPc(ctx, pending, hint, focusedConvId)
                    if (res != null && res.ok) {
                        WatchMemoStore.markSynced(ctx, pending.map { it.id })
                        JSONObject()
                            .put("ok", true)
                            .put("synced_count", res.syncedCount)
                            .put("target_title", res.focusTitle)
                    } else {
                        JSONObject()
                            .put("ok", false)
                            .put("pending_count", pending.size)
                            .put("message", "当前未能连上家里电脑总管，备忘录已安全保留在手表本地。")
                    }
                }
            }

            "set_watch_timer" -> {
                val seconds = args.optInt("seconds", 60).coerceIn(5, 86400)
                val label = args.optString("label").trim().ifBlank { "贾维斯倒计时" }
                val started = runCatching {
                    val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                        putExtra(AlarmClock.EXTRA_MESSAGE, label)
                        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(intent)
                    true
                }.getOrDefault(false)
                JSONObject().put("ok", started).put("seconds", seconds).put("label", label)
            }

            "get_watch_status" -> {
                val batIntent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
                val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
                JSONObject()
                    .put("time", nowStr)
                    .put("battery_percent", pct)
                    .put("charging", charging)
                    .put("unsynced_memos", WatchMemoStore.countUnsynced(ctx))
                    .put("total_memos", WatchMemoStore.listAll(ctx).size)
                    .put("home_lan_ws_connected", WatchDutyService.isWsConnected)
                    .put("brain_mode", Prefs.getBrainMode(ctx))
            }

            "web_search" -> {
                val q = args.optString("query").trim()
                runGoogleSearchTool(ctx, httpClient, token, projectId, q)
            }

            else -> JSONObject().put("error", "unknown_tool:$name")
        }
    }

    /**
     * Separate clean Vertex call with googleSearch grounding only (avoids mixing googleSearch + functionDeclarations).
     */
    private fun runGoogleSearchTool(
        ctx: Context,
        httpClient: OkHttpClient,
        token: String,
        projectId: String,
        query: String,
    ): JSONObject {
        if (query.isBlank()) return JSONObject().put("ok", false).put("summary", "搜索关键词为空")
        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", "请联网检索以下问题并用不超过120字的纯中文事实回答：$query")))
                    }
                )
            )
            put("tools", JSONArray().put(JSONObject().put("googleSearch", JSONObject())))
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.2)
                    put("maxOutputTokens", 280)
                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                },
            )
        }
        val res = callVertexWithFallback(ctx, httpClient, token, projectId, body)
        if (res.isFailure) {
            return JSONObject().put("ok", false).put("summary", res.exceptionOrNull()?.message ?: "联网检索失败")
        }
        val parts = res.getOrThrow()
            .optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
            ?: JSONArray()
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val t = parts.optJSONObject(i)?.optString("text").orEmpty()
            if (t.isNotBlank()) sb.append(t)
        }
        return JSONObject().put("ok", true).put("summary", cleanSpokenText(sb.toString()).take(140))
    }

    private fun buildToolDeclarations(): JSONArray {
        val decls = JSONArray()
        decls.put(
            fnSchema(
                name = "add_watch_memo",
                desc = "在手表本地私密备忘录新增一条记录（仅本地保存，不会自动发给电脑）",
                props = JSONObject().put("content", propStr("备忘录内容")),
                required = listOf("content"),
            )
        )
        decls.put(
            fnSchema(
                name = "list_watch_memos",
                desc = "读取手表本地保存的全部备忘录",
                props = JSONObject(),
                required = emptyList(),
            )
        )
        decls.put(
            fnSchema(
                name = "delete_watch_memo",
                desc = "按关键词或序号删除手表本地备忘录",
                props = JSONObject().put("query", propStr("序号如1或第1条，或关键词、最新")),
                required = listOf("query"),
            )
        )
        decls.put(
            fnSchema(
                name = "sync_memos_to_pc",
                desc = "仅当用户明确语音下令把手表备忘录同步发送给电脑窗口时才调用",
                props = JSONObject().put("target_hint", propStr("目标窗口提示或新开窗口，无指定可留空")),
                required = emptyList(),
            )
        )
        decls.put(
            fnSchema(
                name = "set_watch_timer",
                desc = "在手表本地设置倒计时提醒",
                props = JSONObject()
                    .put("seconds", JSONObject().put("type", "INTEGER").put("description", "倒计时秒数"))
                    .put("label", propStr("提醒事项名称")),
                required = listOf("seconds"),
            )
        )
        decls.put(
            fnSchema(
                name = "get_watch_status",
                desc = "查询手表当前时间、电量、本地备忘数量及联网大脑模式",
                props = JSONObject(),
                required = emptyList(),
            )
        )
        decls.put(
            fnSchema(
                name = "web_search",
                desc = "通过 Google 搜索最新天气、新闻、汇率、事实百科等互联网实时信息",
                props = JSONObject().put("query", propStr("搜索问题或关键词")),
                required = listOf("query"),
            )
        )
        return JSONArray().put(JSONObject().put("functionDeclarations", decls))
    }

    private fun propStr(desc: String): JSONObject =
        JSONObject().put("type", "STRING").put("description", desc)

    private fun fnSchema(
        name: String,
        desc: String,
        props: JSONObject,
        required: List<String>,
    ): JSONObject {
        val params = JSONObject().apply {
            put("type", "OBJECT")
            put("properties", props)
            if (required.isNotEmpty()) {
                put("required", JSONArray(required))
            }
        }
        return JSONObject().apply {
            put("name", name)
            put("description", desc)
            put("parameters", params)
        }
    }

    fun cleanSpokenText(raw: String): String {
        var s = raw.trim()
        if (s.isBlank()) return ""
        s = s.replace(Regex("```[\\s\\S]*?```"), "。")
        s = s.replace(Regex("`([^`]+)`"), "$1")
        s = s.replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
        s = s.replace(Regex("https?://\\S+"), "")
        s = s.replace("**", "").replace("__", "").replace("###", "").replace("##", "").replace("#", "")
        s = s.replace(Regex("[*•●■◆▶✅❌]"), "")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }

    /**
     * Downsample 16kHz mono 16-bit PCM WAV to 8kHz (50% smaller Bluetooth upload, identical speech comprehension).
     */
    private fun downsampleWav16kTo8k(wavBytes: ByteArray): ByteArray {
        if (wavBytes.size < 48) return wavBytes
        return runCatching {
            val bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
            if (String(wavBytes, 0, 4, Charsets.US_ASCII) != "RIFF") return@runCatching wavBytes
            val channels = bb.getShort(22).toInt()
            val sampleRate = bb.getInt(24)
            val bits = bb.getShort(34).toInt()
            if (channels != 1 || sampleRate != 16000 || bits != 16) return@runCatching wavBytes

            var dataOff = 44
            var dataLen = wavBytes.size - 44
            var pos = 12
            while (pos + 8 <= wavBytes.size) {
                val id = String(wavBytes, pos, 4, Charsets.US_ASCII)
                val sz = bb.getInt(pos + 4).coerceAtLeast(0)
                if (id == "data") {
                    dataOff = pos + 8
                    dataLen = sz.coerceAtMost(wavBytes.size - dataOff)
                    break
                }
                pos += 8 + sz
            }
            val sampleCount = dataLen / 2
            val outSamples = sampleCount / 2
            if (outSamples < 100) return@runCatching wavBytes

            val outPcmSize = outSamples * 2
            val out = ByteArray(44 + outPcmSize)
            val outBb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            outBb.put("RIFF".toByteArray(Charsets.US_ASCII))
            outBb.putInt(outPcmSize + 36)
            outBb.put("WAVE".toByteArray(Charsets.US_ASCII))
            outBb.put("fmt ".toByteArray(Charsets.US_ASCII))
            outBb.putInt(16)
            outBb.putShort(1)
            outBb.putShort(1)
            outBb.putInt(8000)
            outBb.putInt(16000)
            outBb.putShort(2)
            outBb.putShort(16)
            outBb.put("data".toByteArray(Charsets.US_ASCII))
            outBb.putInt(outPcmSize)

            for (i in 0 until outSamples) {
                val s0 = bb.getShort(dataOff + i * 4).toInt()
                val s1 = bb.getShort(dataOff + i * 4 + 2).toInt()
                outBb.putShort(((s0 + s1) / 2).toShort())
            }
            out
        }.getOrElse { wavBytes }
    }
}
