package com.selfuse.jarviswatch.agent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.selfuse.jarviswatch.net.CommanderClient
import com.selfuse.jarviswatch.service.WatchDutyService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class FastRouteResult(
    val handled: Boolean,
    val speech: String = "",
    val topHint: String = "本地极速执行",
    val useCloudTts: Boolean = false,
)

/**
 * Zero-cloud deterministic fast router for Watch controls, settings, local status,
 * quick notifications, and quick PC fleet checks. Falls through immediately to
 * Vertex AI on ambiguous, conversational, or long (>28 char) instructions.
 */
object LocalFastRouter {
    private val rxTrailPunct = Regex("[。？！，、,.?!\\s]+$")
    private val rxFlashOn = Regex("(打开|开启|开).*手电筒")
    private val rxFlashOff = Regex("(关闭|关掉|关).*手电筒")
    private val rxVolUp = Regex("(大声|调大音量|音量加|音量调大|声音大)")
    private val rxVolDown = Regex("(小声|调小音量|音量减|音量调小|声音小)")
    private val rxUnmute = Regex("取消静音|恢复声音|打开声音")
    private val rxMute = Regex("静音")
    private val rxDndOn = Regex("(开启|打开).*勿扰")
    private val rxDndOff = Regex("(关闭|关掉).*勿扰")
    private val rxBrightUp = Regex("(调亮|亮一点|提高亮度)")
    private val rxBrightDown = Regex("(调暗|暗一点|降低亮度)")
    private val rxBrightSet = Regex("亮度.*?(\\d{1,3})")
    private val rxMediaToggle = Regex("(暂停|播放).*音乐|暂停播放|继续播放")
    private val rxMediaNext = Regex("下一首|切歌")
    private val rxMediaPrev = Regex("上一首")
    private val rxNotifSettings = Regex("(打开|进入).*通知.*(权限|设置|读取)")
    private val rxWifiSettings = Regex("(打开|进入).*(wifi|无线网).*设置")
    private val rxBtSettings = Regex("(打开|进入).*蓝牙.*设置")
    private val rxWatchSettings = Regex("(打开|进入).*(手表)?设置")
    private val rxFindPhone = Regex("找手机|查找手机|找一下手机")
    private val rxOpenHealth = Regex("(打开|查看).*(三星)?健康")
    private val rxOpenWeather = Regex("(打开).*(手表)?天气")
    private val rxOpenCalendar = Regex("(打开).*日历")
    private val rxTime = Regex("(几点了|现在几点|现在时间)")
    private val rxBatteryStatus = Regex("(电量|还有多少电|手表状态)")
    private val rxTimer = Regex("倒计时.*?(\\d+)\\s*(分钟|分|秒)")
    private val rxListMemos = Regex("(查看|有哪些|念一下).*备忘")
    private val rxClearMemos = Regex("(清空|删除全部|全删).*备忘")
    private val rxWechatRead = Regex("(谁发微信|最新微信|念一下微信|有没有微信)")
    private val rxMissedCalls = Regex("(未接来电|谁打电话|有没有来电)")
    private val rxQuickFleet = Regex("(谁在干活|哪些窗口在干活|看看电脑窗口|电脑窗口状态)")

    fun tryHandle(ctx: Context, rawText: String): FastRouteResult {
        val clean = rawText.trim().replace(rxTrailPunct, "")
        if (clean.isBlank() || clean.length > 28) {
            return FastRouteResult(false)
        }
        val lower = clean.lowercase(Locale.getDefault())

        // Guard against leading negations or complex delegation / messaging / calling commands
        if (clean.startsWith("不要") || clean.startsWith("别") || clean.startsWith("不用")) {
            return FastRouteResult(false)
        }
        if (clean.contains("告诉") || clean.contains("回复") || clean.contains("同步") ||
            clean.contains("拨打") || clean.contains("让窗口") || clean.contains("给窗口") ||
            (clean.contains("打电话") && !rxMissedCalls.containsMatchIn(clean))
        ) {
            return FastRouteResult(false)
        }

        // 1. Flashlight
        if (rxFlashOff.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "flashlight_off", "")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 手电筒")
        }
        if (rxFlashOn.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "flashlight_on", "")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 手电筒")
        }

        // 2. Audio & DND
        if (rxUnmute.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlAudio(ctx, "unmute")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 音量")
        }
        if (rxMute.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlAudio(ctx, "mute")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 静音")
        }
        if (rxVolUp.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlAudio(ctx, "volume_up")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 音量")
        }
        if (rxVolDown.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlAudio(ctx, "volume_down")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 音量")
        }
        if (rxDndOn.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlAudio(ctx, "dnd_on")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 勿扰")
        }
        if (rxDndOff.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlAudio(ctx, "dnd_off")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 勿扰")
        }

        // 3. Brightness
        rxBrightSet.find(clean)?.let { m ->
            val pct = m.groupValues[1]
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "set_brightness", pct)
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 亮度")
        }
        if (rxBrightUp.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "brightness_up", "")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 亮度")
        }
        if (rxBrightDown.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "brightness_down", "")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 亮度")
        }

        // 4. Bluetooth Media Controls
        if (rxMediaToggle.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "media_play_pause", "")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 音乐")
        }
        if (rxMediaNext.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "media_next", "")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 切歌")
        }
        if (rxMediaPrev.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "media_prev", "")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 切歌")
        }

        // 5. Watch Settings & Apps (specific targets before generic "settings")
        if (rxNotifSettings.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "open_app", "notif_settings")
            return FastRouteResult(true, out.optString("speech"), "本地跳转 · 通知设置")
        }
        if (rxWifiSettings.containsMatchIn(lower)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "open_app", "wifi")
            return FastRouteResult(true, out.optString("speech"), "本地跳转 · Wi-Fi")
        }
        if (rxBtSettings.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "open_app", "bluetooth")
            return FastRouteResult(true, out.optString("speech"), "本地跳转 · 蓝牙")
        }
        if (rxFindPhone.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "open_app", "find_my_phone")
            return FastRouteResult(true, out.optString("speech"), "本地跳转 · 找手机")
        }
        if (rxOpenHealth.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "open_app", "health")
            return FastRouteResult(true, out.optString("speech"), "本地跳转 · 健康")
        }
        if (rxOpenWeather.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "open_app", "weather")
            return FastRouteResult(true, out.optString("speech"), "本地跳转 · 天气")
        }
        if (rxOpenCalendar.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "open_app", "calendar")
            return FastRouteResult(true, out.optString("speech"), "本地跳转 · 日历")
        }
        if (rxWatchSettings.containsMatchIn(clean)) {
            val out = WatchSystemTools.controlDisplayAndMedia(ctx, "open_app", "settings")
            return FastRouteResult(true, out.optString("speech"), "本地跳转 · 系统设置")
        }

        // 6. Quick Time & Battery Status
        if (rxTime.containsMatchIn(clean)) {
            val nowStr = SimpleDateFormat("HH点mm分", Locale.getDefault()).format(Date())
            return FastRouteResult(true, "先生，现在是${nowStr}。", "本地极速 · 时间")
        }
        if (rxBatteryStatus.containsMatchIn(clean)) {
            val batIntent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val dutyWs = WatchDutyService.isWsConnected
            val pcReachable = dutyWs || CommanderClient.checkHealth(ctx)
            val pcOnline = when {
                dutyWs -> "在线（实时推送中）"
                pcReachable -> "在线（按需直连）"
                else -> "未连上"
            }
            val notifState = if (JarvisNotificationListener.isEnabled(ctx)) "已开启" else "未开启"
            val batText = if (pct >= 0) "电量百分之${pct}${if (charging) "，正在充电" else ""}" else "电量读取中"
            val memoCount = WatchMemoStore.listAll(ctx).size
            return FastRouteResult(
                true,
                "先生，手表当前${batText}，本地备忘${memoCount}条，电脑总管${pcOnline}，通知监听${notifState}。",
                "本地极速 · 手表状态",
            )
        }

        // 7. Quick Timer
        rxTimer.find(clean)?.let { m ->
            val num = m.groupValues[1].toIntOrNull() ?: return FastRouteResult(false)
            val unit = m.groupValues[2]
            val sec = if (unit.startsWith("分")) num * 60 else num
            val out = WatchSystemTools.setWatchTimer(ctx, sec, "贾维斯倒计时")
            return FastRouteResult(true, out.optString("speech"), "本地控制 · 倒计时")
        }

        // 8. Quick Local Memos
        if (rxClearMemos.containsMatchIn(clean)) {
            val removed = WatchMemoStore.deleteByQuery(ctx, "全部")
            val msg = if (removed > 0) "好的先生，已清空手表本地全部${removed}条备忘录。" else "先生，手表本地目前没有备忘录。"
            return FastRouteResult(true, msg, "本地备忘 · 已清空")
        }
        if (rxListMemos.containsMatchIn(clean)) {
            val all = WatchMemoStore.listAll(ctx)
            if (all.isEmpty()) {
                return FastRouteResult(true, "先生，手表本地目前没有保存备忘录。", "本地备忘")
            }
            val summary = all.take(4).mapIndexed { i, m -> "${i + 1}、${m.content}" }.joinToString("；")
            val tail = if (all.size > 4) "；等共${all.size}条。" else "。"
            return FastRouteResult(true, "先生，手表本地共有${all.size}条备忘：$summary$tail", "本地备忘 · 播报", useCloudTts = all.size > 1)
        }

        // 9. Quick WeChat & Missed Call Notifications (RAM-only)
        if (rxWechatRead.containsMatchIn(clean)) {
            if (!JarvisNotificationListener.isEnabled(ctx)) {
                return FastRouteResult(
                    true,
                    "先生，手表尚未获得通知读取权限，暂无法读取微信内容；请开启通知权限，或在电脑连一次ADB授权。",
                    "微信提醒 · 未授权",
                )
            }
            val list = JarvisNotificationListener.getRecent("wechat", 3)
            if (list.isEmpty()) {
                return FastRouteResult(true, "先生，手表暂未收到新的微信消息通知。", "微信提醒")
            }
            val lines = list.joinToString("；") { rec ->
                val t = JarvisNotificationListener.formatTime(rec.timestampMs)
                val body = rec.text.ifBlank { "一条消息" }
                "${t} ${rec.sender}说：${body}"
            }
            return FastRouteResult(true, "先生，最近微信消息：$lines。", "微信消息播报", useCloudTts = true)
        }
        if (rxMissedCalls.containsMatchIn(clean)) {
            if (!JarvisNotificationListener.isEnabled(ctx)) {
                return FastRouteResult(
                    true,
                    "先生，手表尚未获得通知读取权限，暂无法读取未接来电记录。",
                    "来电提醒 · 未授权",
                )
            }
            val list = JarvisNotificationListener.getRecent("phone", 3)
            if (list.isEmpty()) {
                return FastRouteResult(true, "先生，最近没有未接来电提醒。", "来电提醒")
            }
            val lines = list.joinToString("；") { rec ->
                val t = JarvisNotificationListener.formatTime(rec.timestampMs)
                "${t} ${rec.sender}：${rec.text.ifBlank { "未接来电" }}"
            }
            return FastRouteResult(true, "先生，最近的来电通知：$lines。", "来电通知播报", useCloudTts = true)
        }

        // 10. Quick PC Fleet Status (1 thin LAN/Bluetooth JSON call, zero Vertex)
        if (rxQuickFleet.containsMatchIn(clean)) {
            val fleetRes = CommanderClient.fetchFleet(ctx)
                ?: return FastRouteResult(true, "先生，当前未能连上家里电脑总管，请确认电脑 Sidecar 是否运行。", "电脑总管 · 离线")
            val (runningCount, sessions) = fleetRes
            if (sessions.isEmpty()) {
                return FastRouteResult(true, "先生，电脑总管已在线，但当前没有活跃的对话窗口。", "电脑总管 · 空闲")
            }
            val runningNames = sessions.filter { it.runState == "running" }.take(3).joinToString("、") { it.title }
            val msg = if (runningCount > 0) {
                "先生，电脑共有${sessions.size}个窗口，其中${runningCount}个正在运行：${runningNames}。"
            } else {
                val topTitles = sessions.take(3).joinToString("、") { it.title }
                "先生，电脑共有${sessions.size}个窗口，目前均已完成待命，包括：${topTitles}。"
            }
            return FastRouteResult(true, msg, "电脑总管 · 极速查询", useCloudTts = true)
        }

        return FastRouteResult(false)
    }
}
