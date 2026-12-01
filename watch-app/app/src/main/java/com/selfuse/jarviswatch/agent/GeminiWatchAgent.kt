package com.selfuse.jarviswatch.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.provider.AlarmClock
import android.util.Base64
import androidx.core.content.ContextCompat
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
    val silentNoSpeech: Boolean = false,
    val fastLocalSpeech: Boolean = false,
)

object GeminiWatchAgent {
    // Compact rolling text-only history (never retains raw WAV blobs)
    private val textHistory = ArrayList<Pair<String, String>>(12)
    private const val MAX_HISTORY_TURNS = 6

    private val systemPrompt = """
        你是钢铁侠风格的智能手表管家“贾维斯”（J.A.R.V.I.S.），运行在用户的 Galaxy Watch 8 Classic 上，称呼用户为“先生”。
        用简洁、沉稳、自然的中文口语回复，每次控制在 2 到 4 句短句之内（不超过 140 字），禁止输出 Markdown 符号、代码块、列表编号或网址。

        【铁律 · 严禁幻觉编造】
        - 如果音频里没有清晰、明确的中文或英文人声指令（例如只有空白、风噪、键盘声或含糊杂音），必须立刻只输出 `[NO_SPEECH]`，绝对禁止脑补任何问题，严禁擅自调用工具或虚构备忘录！

        【铁律 · 绝不谎报】
        - 若工具返回 ok=false 或 exact=false，必须如实向先生说明失败原因或实际打开的降级页面，绝对禁止谎称已打开或已完成！

        【统一工具路由】
        1. 电脑端 Antigravity 多窗口总管：
           - 问“谁在干活 / 窗口进度” -> list_pc_sessions
           - 听某窗口汇报 -> get_pc_session_report
           - 让某窗口继续干下一步 / 发指令 -> dispatch_pc_instruction
           - 新开电脑任务窗口 -> create_pc_session
        2. 手表本地备忘录（严格只存本地，绝不自动同步）：
           - 记事 / 删除 / 查 / 清空全部 -> add_watch_memo / list_watch_memos / delete_watch_memo
           - 仅当用户明确语音要求“把备忘录同步给电脑”时 -> sync_memos_to_pc
        3. 手表系统控制：
           - 倒计时 / 闹钟 -> set_watch_timer / set_watch_alarm
           - 音量 / 静音 / 勿扰 -> control_watch_audio
           - 亮度 / 手电筒 / 音乐播放切歌 / 打开健康天气找手机或设置 -> control_watch_display_and_media
           - 查电量 / 时间 / 备忘数 / 通知服务与电脑连接状态 -> get_watch_status
        4. 手机通讯录、电话与微信通知：
           - 查电话号码 -> search_contacts
           - 打电话（多名候选时先念出让先生确认） -> make_phone_call
           - 问“谁发微信了 / 未接来电 / 念一下微信内容” -> get_recent_notifications
           - 回复某人微信或短信 -> reply_notification
        5. 实时资讯、天气、汇率或百科 -> web_search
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
                    put(JSONObject().put("text", "请仔细辨别这段音频里是否有清晰的人声指令；若无清晰语音请只回复 [NO_SPEECH]。若有清晰指令则按需调用工具后以贾维斯口吻回答先生。"))
                },
            )
        }
        val userTurnIndex = contents.length()
        contents.put(userTurn)

        return runVertexAgentLoop(
            ctx = ctx,
            httpClient = httpClient,
            token = token,
            projectId = projectId,
            contents = contents,
            userTurnIndex = userTurnIndex,
            stripAudioAfterRound0 = true,
            focusedConvId = focusedConvId,
            transport = transport,
        )
    }

    /**
     * Text-only entry point used after on-device ASR already transcribed speech locally.
     * Avoids uploading WAV audio over Bluetooth completely.
     */
    fun processText(
        ctx: Context,
        userText: String,
        focusedConvId: String = "",
        session: VertexNetSession? = null,
    ): AgentReply {
        val clean = userText.trim()
        if (clean.isBlank()) {
            return AgentReply(ok = true, speech = "", silentNoSpeech = true)
        }
        if (session == null) {
            return VertexNetworkRouter.acquireSession(ctx).use { s ->
                processText(ctx, clean, focusedConvId, s)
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
        val userTurnIndex = contents.length()
        contents.put(
            JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", clean)))
            }
        )

        return runVertexAgentLoop(
            ctx = ctx,
            httpClient = httpClient,
            token = token,
            projectId = projectId,
            contents = contents,
            userTurnIndex = userTurnIndex,
            stripAudioAfterRound0 = false,
            focusedConvId = focusedConvId,
            transport = transport,
        )
    }

    private fun runVertexAgentLoop(
        ctx: Context,
        httpClient: OkHttpClient,
        token: String,
        projectId: String,
        contents: JSONArray,
        userTurnIndex: Int,
        stripAudioAfterRound0: Boolean,
        focusedConvId: String,
        transport: String,
    ): AgentReply {
        val usedTools = mutableListOf<String>()
        var lastError = ""
        for (round in 0 until 4) {
            val body = JSONObject().apply {
                put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                put("contents", contents)
                put("tools", buildToolDeclarations())
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", 0.35)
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
                val rawOut = textBuf.toString().trim()
                if (usedTools.isEmpty() && rawOut.contains("[NO_SPEECH]")) {
                    return AgentReply(ok = true, speech = "", usedTools = usedTools, transportLabel = transport, silentNoSpeech = true)
                }
                val spoken = cleanSpokenText(rawOut)
                val finalSpeech = spoken.ifBlank { "先生，我已经处理妥当。" }
                recordHistory(usedTools, finalSpeech)
                return AgentReply(
                    ok = true,
                    speech = finalSpeech,
                    usedTools = usedTools,
                    transportLabel = transport,
                    fastLocalSpeech = finalSpeech.length <= 28,
                )
            }

            contents.put(
                JSONObject().apply {
                    put("role", "model")
                    put("parts", parts)
                }
            )
            val responseParts = JSONArray()
            val executedPairs = ArrayList<Pair<String, JSONObject>>(functionCalls.size)
            for (fc in functionCalls) {
                val fnName = fc.optString("name").trim()
                val args = fc.optJSONObject("args") ?: JSONObject()
                usedTools.add(fnName)
                val toolOut = executeTool(ctx, httpClient, token, projectId, fnName, args, focusedConvId)
                executedPairs.add(fnName to toolOut)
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

            // 1-round deterministic short-circuit: avoid wasting a 2nd Vertex round-trip for straightforward confirmations
            if (round == 0) {
                val shortSpeech = buildShortCircuitSpeech(executedPairs)
                if (!shortSpeech.isNullOrBlank()) {
                    recordHistory(usedTools, shortSpeech)
                    return AgentReply(
                        ok = true,
                        speech = shortSpeech,
                        usedTools = usedTools,
                        transportLabel = transport,
                        fastLocalSpeech = shortSpeech.length <= 52,
                    )
                }
            }

            // Strip heavy WAV inlineData before Round 2 so Bluetooth never re-uploads audio
            if (stripAudioAfterRound0 && round == 0 && userTurnIndex >= 0 && userTurnIndex < contents.length()) {
                contents.put(
                    userTurnIndex,
                    JSONObject().apply {
                        put("role", "user")
                        put(
                            "parts",
                            JSONArray().put(
                                JSONObject().put(
                                    "text",
                                    "(先生的语音指令已解析并执行工具，请直接根据下方工具结果以贾维斯口吻简洁如实汇报。)"
                                )
                            ),
                        )
                    }
                )
            }
        }

        return AgentReply(false, "先生，处理链路略复杂已先行中止，请再试一次。", usedTools, lastError, transport)
    }

    private fun buildShortCircuitSpeech(executedPairs: List<Pair<String, JSONObject>>): String? {
        if (executedPairs.isEmpty()) return null
        val parts = ArrayList<String>(executedPairs.size)
        for ((fnName, out) in executedPairs) {
            val s = formatDeterministicToolSpeech(fnName, out) ?: return null
            if (s.isNotBlank()) parts.add(s)
        }
        return if (parts.isEmpty()) null else parts.joinToString(" ")
    }

    private fun formatDeterministicToolSpeech(fnName: String, out: JSONObject): String? {
        return when (fnName) {
            "control_watch_display_and_media" -> {
                val s = out.optString("speech").trim()
                if (s.isNotBlank()) {
                    s
                } else if (out.has("flashlight")) {
                    if (out.optBoolean("flashlight")) "已为您打开屏幕手电筒，轻触屏幕可关闭。" else "好的先生，已关闭手电筒。"
                } else if (out.has("brightness_percent")) {
                    "好的先生，屏幕亮度已调至百分之${out.optInt("brightness_percent")}。"
                } else if (out.optBoolean("ok")) {
                    "好的先生，已执行手表显示或媒体控制。"
                } else {
                    out.optString("error").ifBlank { "先生，手表控制未能完成。" }
                }
            }
            "control_watch_audio" -> {
                val s = out.optString("speech").trim()
                if (s.isNotBlank()) {
                    s
                } else if (out.optBoolean("ok")) {
                    "好的先生，已调节手表音频设置。"
                } else {
                    out.optString("need_permission").ifBlank {
                        out.optString("error").ifBlank { "先生，音频设置未能完成。" }
                    }
                }
            }
            "set_watch_timer", "set_watch_alarm" -> {
                val s = out.optString("speech").trim()
                if (s.isNotBlank()) s else if (out.optBoolean("ok")) "好的先生，提醒已设置。" else "先生，未能设置提醒。"
            }
            "add_watch_memo" -> {
                if (out.optBoolean("ok")) {
                    "好的先生，已记入手表本地备忘，当前未同步共有${out.optInt("unsynced_count")}条。"
                } else {
                    out.optString("error").ifBlank { "先生，备忘记录失败。" }
                }
            }
            "delete_watch_memo" -> {
                val removed = out.optInt("removed_count")
                val rem = out.optInt("remaining")
                if (removed > 0) "好的先生，已删除${removed}条备忘，本地还剩${rem}条。" else "先生，本地没有找到匹配的备忘录。"
            }
            "sync_memos_to_pc" -> {
                if (out.optBoolean("ok")) {
                    val cnt = out.optInt("synced_count")
                    if (cnt == 0) {
                        "先生，本地没有待同步的新备忘录。"
                    } else {
                        val t = out.optString("target_title").ifBlank { "电脑窗口" }
                        "好的先生，已将${cnt}条本地备忘同步给『${t}』。"
                    }
                } else {
                    out.optString("message").ifBlank { "先生，当前未能连上电脑总管，备忘录已保留在本地。" }
                }
            }
            "dispatch_pc_instruction", "create_pc_session", "reply_notification" -> {
                val msg = out.optString("message").trim()
                if (out.optBoolean("ok")) {
                    msg.ifBlank { "好的先生，指令已执行。" }
                } else {
                    "先生，未能完成操作：${msg.ifBlank { out.optString("error").ifBlank { "未知原因" } }}"
                }
            }
            "make_phone_call" -> {
                val s = out.optString("speech").trim()
                if (s.isNotBlank()) s else null
            }
            "get_watch_status" -> {
                val bat = out.optInt("battery_percent", -1)
                val chg = if (out.optBoolean("charging")) "，充电中" else ""
                val memos = out.optInt("total_memos", 0)
                val dutyWs = out.optBoolean("pc_duty_realtime")
                val pcOnline = out.optBoolean("pc_bridge_online")
                val pc = when {
                    dutyWs -> "在线（实时推送）"
                    pcOnline -> "在线（按需直连）"
                    else -> "离线"
                }
                val notif = if (out.optBoolean("notification_access_enabled")) "已开启" else "未开启"
                val batPart = if (bat >= 0) "电量百分之${bat}${chg}" else "电量未知"
                "先生，手表当前${batPart}，本地备忘${memos}条，电脑总管${pc}，通知读取权限${notif}。"
            }
            else -> null
        }
    }

    /**
     * Summarize a PC Antigravity session's text output cleanly via Gemini (zero PC audio/GPU).
     */
    fun summarizeTextWithGemini(
        ctx: Context,
        title: String,
        rawText: String,
        session: VertexNetSession,
    ): String {
        val clipped = rawText.trim().take(2600)
        if (clipped.isBlank()) return "先生，『$title』目前暂无可播报的文字输出。"
        val token = VertexAuthClient.getAccessToken(ctx, session.client).getOrNull()
            ?: return "为您汇报『$title』：${clipped.take(180)}"
        val projectId = VertexAuthClient.getProjectId(ctx)
        if (projectId.isBlank()) return "为您汇报『$title』：${clipped.take(180)}"

        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put(
                            "parts",
                            JSONArray().put(
                                JSONObject().put(
                                    "text",
                                    "请扮演手表管家贾维斯，把电脑窗口『$title』的最新工作输出精炼成 2 到 4 句自然口语汇报给先生（不要念代码、文件路径或 Markdown 符号）：\n\n$clipped"
                                )
                            )
                        )
                    }
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.3)
                    put("maxOutputTokens", 280)
                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                },
            )
        }
        val res = callVertexWithFallback(ctx, session.client, token, projectId, body)
        if (res.isFailure) return "为您汇报『$title』：${clipped.take(180)}"
        val parts = res.getOrThrow()
            .optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val t = parts.optJSONObject(i)?.optString("text").orEmpty()
            if (t.isNotBlank()) sb.append(t)
        }
        return cleanSpokenText(sb.toString()).ifBlank { "『$title』已处理完成。" }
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

        var effectiveBody = body
        val primaryUrl = buildEndpointUrl(projectId, primaryLoc, model)
        var res = postVertex(httpClient, primaryUrl, token, effectiveBody)

        val errText = res.exceptionOrNull()?.message.orEmpty()
        if (res.isFailure && errText.contains("400") && errText.contains("thinkingConfig", ignoreCase = true)) {
            val stripped = JSONObject(body.toString())
            stripped.optJSONObject("generationConfig")?.remove("thinkingConfig")
            effectiveBody = stripped
            res = postVertex(httpClient, primaryUrl, token, effectiveBody)
        }

        val afterErr = res.exceptionOrNull()?.message.orEmpty()
        if (res.isFailure && afterErr.contains("404") && fallbackLoc.isNotBlank() && fallbackLoc != primaryLoc) {
            val fbUrl = buildEndpointUrl(projectId, fallbackLoc, model)
            res = postVertex(httpClient, fbUrl, token, effectiveBody)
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
            // === 1. PC Antigravity Commander Tools ===
            "list_pc_sessions" -> {
                val fleetRes = CommanderClient.fetchFleet(ctx)
                if (fleetRes == null) {
                    JSONObject().put("ok", false).put("error", "当前未能连上家里电脑总管，仅可执行手表与手机端操作")
                } else {
                    val arr = JSONArray()
                    fleetRes.second.forEach { s ->
                        arr.put(
                            JSONObject()
                                .put("index", s.index)
                                .put("title", s.title)
                                .put("workspace", s.workspace)
                                .put("run_state", s.runState)
                                .put("step_count", s.stepCount)
                        )
                    }
                    JSONObject()
                        .put("ok", true)
                        .put("running_count", fleetRes.first)
                        .put("total_count", fleetRes.second.size)
                        .put("sessions", arr)
                }
            }

            "get_pc_session_report" -> {
                val hint = args.optString("target_hint").trim()
                val cid = if (hint.isNotBlank()) "" else focusedConvId
                val rep = CommanderClient.fetchSessionReportText(ctx, convId = cid, targetHint = hint)
                if (rep == null) {
                    JSONObject().put("ok", false).put("error", "当前未能连上家里电脑总管")
                } else if (!rep.ok) {
                    JSONObject().put("ok", false).put("error", rep.summaryText.ifBlank { "未找到指定窗口" })
                } else {
                    JSONObject()
                        .put("ok", true)
                        .put("title", rep.title)
                        .put("run_state", rep.runState)
                        .put("summary_text", rep.summaryText)
                        .put("raw_excerpt", rep.rawText.take(1500))
                }
            }

            "dispatch_pc_instruction" -> {
                val hint = args.optString("target_hint").trim()
                val inst = args.optString("instruction").trim()
                if (inst.isBlank()) {
                    JSONObject().put("ok", false).put("error", "指令内容为空")
                } else {
                    val cid = if (hint.isNotBlank()) "" else focusedConvId
                    val (ok, msg) = CommanderClient.dispatchInstruction(ctx, inst, convId = cid, targetHint = hint)
                    JSONObject().put("ok", ok).put("message", msg)
                }
            }

            "create_pc_session" -> {
                val prompt = args.optString("prompt").trim()
                if (prompt.isBlank()) {
                    JSONObject().put("ok", false).put("error", "新窗口任务内容为空")
                } else {
                    val (ok, msg) = CommanderClient.createNewSession(ctx, prompt)
                    JSONObject().put("ok", ok).put("message", msg)
                }
            }

            // === 2. Watch Local Memos ===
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

            // === 3. Watch Hardware & Controls ===
            "set_watch_timer" -> {
                val seconds = args.optInt("seconds", 60)
                val label = args.optString("label")
                WatchSystemTools.setWatchTimer(ctx, seconds, label)
            }

            "set_watch_alarm" -> {
                val hour = args.optInt("hour", 8)
                val minute = args.optInt("minute", 0)
                val label = args.optString("label")
                WatchSystemTools.setWatchAlarm(ctx, hour, minute, label)
            }

            "control_watch_audio" -> {
                val action = args.optString("action")
                val level = args.optInt("level_percent", -1)
                WatchSystemTools.controlAudio(ctx, action, level)
            }

            "control_watch_display_and_media" -> {
                val action = args.optString("action")
                val value = args.optString("value")
                WatchSystemTools.controlDisplayAndMedia(ctx, action, value)
            }

            "get_watch_status" -> {
                val batIntent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
                val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
                val dutyWs = WatchDutyService.isWsConnected
                val pcReachable = dutyWs || CommanderClient.checkHealth(ctx)
                JSONObject()
                    .put("time", nowStr)
                    .put("battery_percent", pct)
                    .put("charging", charging)
                    .put("unsynced_memos", WatchMemoStore.countUnsynced(ctx))
                    .put("total_memos", WatchMemoStore.listAll(ctx).size)
                    .put("pc_bridge_online", pcReachable)
                    .put("pc_duty_realtime", dutyWs)
                    .put("notification_access_enabled", JarvisNotificationListener.isEnabled(ctx))
                    .put("contacts_permission", ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED)
                    .put("recent_wechat_count", JarvisNotificationListener.getRecent("wechat", 10).size)
            }

            // === 4. Phone Contacts, Calling & Mirrored Notifications ===
            "search_contacts" -> {
                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                    JSONObject().put("ok", false).put("need_permission", "手表尚未获得通讯录权限")
                } else {
                    val q = args.optString("name_query")
                    val list = WatchSystemTools.searchContacts(ctx, q)
                    val arr = JSONArray()
                    list.forEach { arr.put(JSONObject().put("name", it.name).put("number", it.number)) }
                    JSONObject().put("ok", true).put("count", list.size).put("contacts", arr)
                }
            }

            "make_phone_call" -> {
                val q = args.optString("query")
                WatchSystemTools.makePhoneCall(ctx, q)
            }

            "get_recent_notifications" -> {
                if (!JarvisNotificationListener.isEnabled(ctx)) {
                    JSONObject().put("ok", false).put("need_permission", "尚未开启通知读取权限，可对手表说打开通知权限设置")
                } else {
                    val filter = args.optString("filter", "all")
                    val limit = args.optInt("limit", 5)
                    val list = JarvisNotificationListener.getRecent(filter, limit)
                    val arr = JSONArray()
                    list.forEach { rec ->
                        arr.put(
                            JSONObject()
                                .put("category", rec.category)
                                .put("app", rec.appLabel)
                                .put("sender", rec.sender)
                                .put("text", rec.text)
                                .put("time", JarvisNotificationListener.formatTime(rec.timestampMs))
                                .put("can_reply", rec.replyAction != null)
                        )
                    }
                    JSONObject().put("ok", true).put("count", list.size).put("notifications", arr)
                }
            }

            "reply_notification" -> {
                val sender = args.optString("sender_hint")
                val reply = args.optString("reply_text")
                val (ok, msg) = JarvisNotificationListener.replyToSender(ctx, sender, reply)
                JSONObject().put("ok", ok).put("message", msg)
            }

            // === 5. Cloud Web Search ===
            "web_search" -> {
                val q = args.optString("query").trim()
                runGoogleSearchTool(ctx, httpClient, token, projectId, q)
            }

            else -> JSONObject().put("error", "unknown_tool:$name")
        }
    }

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
        // PC Commander tools (4)
        decls.put(fnSchema("list_pc_sessions", "查询电脑 Antigravity 当前活跃的会话窗口与运行状态（谁在干活）", JSONObject(), emptyList()))
        decls.put(
            fnSchema(
                "get_pc_session_report",
                "读取电脑某个 Antigravity 窗口的最新工作成果用于口头汇报",
                JSONObject().put("target_hint", propStr("窗口序号如1或第2个窗口，或关键词，空则取当前焦点窗口")),
                emptyList(),
            )
        )
        decls.put(
            fnSchema(
                "dispatch_pc_instruction",
                "向电脑指定或当前 Antigravity 窗口发送下一步指令继续执行",
                JSONObject()
                    .put("instruction", propStr("要执行的下一步具体指令"))
                    .put("target_hint", propStr("窗口序号或标题关键词，无指定则发给当前焦点窗口")),
                listOf("instruction"),
            )
        )
        decls.put(
            fnSchema(
                "create_pc_session",
                "在电脑 Antigravity 新开一个独立对话窗口并开始执行任务",
                JSONObject().put("prompt", propStr("新窗口要执行的任务描述")),
                listOf("prompt"),
            )
        )

        // Watch Local Memos (4)
        decls.put(fnSchema("add_watch_memo", "在手表本地新增一条备忘录（仅本地保存，不会自动同步）", JSONObject().put("content", propStr("备忘内容")), listOf("content")))
        decls.put(fnSchema("list_watch_memos", "查看手表本地保存的全部备忘录", JSONObject(), emptyList()))
        decls.put(fnSchema("delete_watch_memo", "删除手表本地备忘录（传入全部或清空可清空所有条）", JSONObject().put("query", propStr("序号、关键词、最新，或 全部/清空")), listOf("query")))
        decls.put(fnSchema("sync_memos_to_pc", "仅当用户明确语音要求把手表备忘录同步给电脑时调用", JSONObject().put("target_hint", propStr("目标窗口提示或新开窗口，可留空")), emptyList()))

        // Watch Controls (5)
        decls.put(
            fnSchema(
                "set_watch_timer",
                "在手表本地设置倒计时提醒",
                JSONObject()
                    .put("seconds", JSONObject().put("type", "INTEGER").put("description", "倒计时秒数"))
                    .put("label", propStr("提醒事项名称")),
                listOf("seconds"),
            )
        )
        decls.put(
            fnSchema(
                "set_watch_alarm",
                "在手表设置指定时间的闹钟",
                JSONObject()
                    .put("hour", JSONObject().put("type", "INTEGER").put("description", "小时 0-23"))
                    .put("minute", JSONObject().put("type", "INTEGER").put("description", "分钟 0-59"))
                    .put("label", propStr("闹钟备注")),
                listOf("hour", "minute"),
            )
        )
        decls.put(
            fnSchema(
                "control_watch_audio",
                "控制手表音量、静音或勿扰模式",
                JSONObject()
                    .put("action", propStr("volume_up / volume_down / set_volume / mute / unmute / dnd_on / dnd_off"))
                    .put("level_percent", JSONObject().put("type", "INTEGER").put("description", "当 action 为 set_volume 时的百分比 0-100")),
                listOf("action"),
            )
        )
        decls.put(
            fnSchema(
                "control_watch_display_and_media",
                "控制手电筒、屏幕亮度、蓝牙音乐控制或打开手表应用与设置页",
                JSONObject()
                    .put("action", propStr("brightness_up / brightness_down / set_brightness / flashlight_on / flashlight_off / media_play_pause / media_next / media_prev / open_app"))
                    .put("value", propStr("亮度百分比(5-100)，或 open_app 的目标：health / weather / calendar / find_my_phone / wifi / bluetooth / notif_settings / settings")),
                listOf("action"),
            )
        )
        decls.put(fnSchema("get_watch_status", "查询手表时间、电量、本地备忘条数、权限状态及电脑在线状态", JSONObject(), emptyList()))

        // Phone Contacts, Calling & Notifications (4)
        decls.put(fnSchema("search_contacts", "在手表已同步的手机通讯录里按姓名或号码查找电话", JSONObject().put("name_query", propStr("联系人姓名关键词或号码")), listOf("name_query")))
        decls.put(fnSchema("make_phone_call", "按姓名查找联系人或直接用号码通过手机蓝牙拨打电话", JSONObject().put("query", propStr("联系人姓名或电话号码")), listOf("query")))
        decls.put(
            fnSchema(
                "get_recent_notifications",
                "查询手表镜像收到的最新微信消息、未接来电或短信通知并准备播报",
                JSONObject()
                    .put("filter", propStr("all / wechat / phone / sms，默认 wechat 或 all"))
                    .put("limit", JSONObject().put("type", "INTEGER").put("description", "返回条数，默认5")),
                emptyList(),
            )
        )
        decls.put(
            fnSchema(
                "reply_notification",
                "通过官方通知快捷回复通道回复微信或短信",
                JSONObject()
                    .put("sender_hint", propStr("发信人名称关键词，可留空取最新一条"))
                    .put("reply_text", propStr("要发送的回复文字")),
                listOf("reply_text"),
            )
        )

        // Web Search (1)
        decls.put(fnSchema("web_search", "通过 Google 搜索最新天气、新闻、汇率、事实百科等实时信息", JSONObject().put("query", propStr("搜索问题或关键词")), listOf("query")))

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
