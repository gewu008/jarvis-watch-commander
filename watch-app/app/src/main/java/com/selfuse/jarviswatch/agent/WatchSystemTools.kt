package com.selfuse.jarviswatch.agent

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

data class ContactMatch(
    val name: String,
    val number: String,
)

object WatchSystemTools {
    const val ACTION_FLASHLIGHT = "com.selfuse.jarviswatch.ACTION_FLASHLIGHT"

    fun launchActivitySafe(ctx: Context, intent: Intent): Pair<Boolean, String> {
        val pm = ctx.packageManager
        val resolved = runCatching { intent.resolveActivity(pm) }.getOrNull()
            ?: return false to "activity_not_found"
        val launchIntent = Intent(intent).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (component == null) {
                // Keep implicit action resolution intact; resolved non-null guarantees target exists
            }
        }
        val _unused = resolved
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching {
                ctx.startActivity(launchIntent)
                true to ""
            }.getOrElse { err ->
                false to (err.message ?: err.javaClass.simpleName)
            }
        }

        val okRef = AtomicBoolean(false)
        val errRef = AtomicReference("")
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                ctx.startActivity(launchIntent)
                okRef.set(true)
            } catch (t: Throwable) {
                errRef.set(t.message ?: t.javaClass.simpleName)
            } finally {
                latch.countDown()
            }
        }
        val finished = runCatching { latch.await(900L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) {
            return false to "main_thread_timeout"
        }
        return okRef.get() to errRef.get()
    }

    private fun launchWithFallbacks(ctx: Context, candidates: List<Pair<String, Intent>>): Triple<Boolean, Boolean, String> {
        for (i in candidates.indices) {
            val (label, intent) = candidates[i]
            val (ok, _) = launchActivitySafe(ctx, intent)
            if (ok) {
                return Triple(true, i == 0, label)
            }
        }
        return Triple(false, false, "")
    }

    fun setWatchTimer(ctx: Context, seconds: Int, label: String): JSONObject {
        val sec = seconds.coerceIn(5, 86400)
        val msg = label.trim().ifBlank { "贾维斯倒计时" }
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, sec)
            putExtra(AlarmClock.EXTRA_MESSAGE, msg)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }
        val (ok, err) = launchActivitySafe(ctx, intent)
        val durLabel = if (sec >= 60 && sec % 60 == 0) "${sec / 60}分钟" else "${sec}秒"
        val speech = if (ok) {
            "好的先生，已为您开启${durLabel}的${msg}倒计时。"
        } else {
            "先生，手表未能拉起系统倒计时页面（$err）。"
        }
        return JSONObject()
            .put("ok", ok)
            .put("seconds", sec)
            .put("label", msg)
            .put("error", err)
            .put("speech", speech)
    }

    fun setWatchAlarm(ctx: Context, hour: Int, minute: Int, label: String): JSONObject {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        val msg = label.trim().ifBlank { "贾维斯闹钟" }
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, h)
            putExtra(AlarmClock.EXTRA_MINUTES, m)
            putExtra(AlarmClock.EXTRA_MESSAGE, msg)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }
        val (ok, err) = launchActivitySafe(ctx, intent)
        val timeStr = String.format(Locale.getDefault(), "%02d:%02d", h, m)
        val speech = if (ok) {
            "好的先生，已设好${timeStr}的闹钟。"
        } else {
            "先生，手表未能设置${timeStr}的闹钟（$err）。"
        }
        return JSONObject()
            .put("ok", ok)
            .put("time", timeStr)
            .put("label", msg)
            .put("error", err)
            .put("speech", speech)
    }

    fun controlAudio(ctx: Context, action: String, levelPercent: Int = -1): JSONObject {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return JSONObject().put("ok", false).put("error", "音频服务不可用").put("speech", "先生，音频服务当前不可用。")
        val act = action.trim().lowercase(Locale.getDefault())

        return when (act) {
            "volume_up" -> {
                val res = runCatching {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
                    am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_RAISE, 0)
                }
                if (res.isFailure) {
                    val msg = "先生，调节系统音量受到权限限制，请在手表开启勿扰管理权限。"
                    JSONObject().put("ok", false).put("need_permission", msg).put("speech", msg)
                } else {
                    JSONObject().put("ok", true).put("action", "volume_up").put("speech", "好的先生，已调高音量。")
                }
            }
            "volume_down" -> {
                val res = runCatching {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
                    am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_LOWER, 0)
                }
                if (res.isFailure) {
                    val msg = "先生，调节系统音量受到权限限制，请在手表开启勿扰管理权限。"
                    JSONObject().put("ok", false).put("need_permission", msg).put("speech", msg)
                } else {
                    JSONObject().put("ok", true).put("action", "volume_down").put("speech", "好的先生，已调低音量。")
                }
            }
            "set_volume" -> {
                val pct = levelPercent.coerceIn(0, 100)
                val res = runCatching {
                    for (stream in intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_RING)) {
                        val max = am.getStreamMaxVolume(stream)
                        val target = ((pct / 100f) * max).roundToInt().coerceIn(0, max)
                        am.setStreamVolume(stream, target, 0)
                    }
                }
                if (res.isFailure) {
                    val msg = "先生，设置音量触发了系统安全限制，请先授予勿扰控制权限。"
                    JSONObject().put("ok", false).put("need_permission", msg).put("speech", msg)
                } else {
                    JSONObject().put("ok", true).put("action", "set_volume").put("percent", pct).put("speech", "好的先生，音量已设到百分之${pct}。")
                }
            }
            "mute" -> {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (nm != null && !nm.isNotificationPolicyAccessGranted) {
                    runCatching { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0) }
                    val msg = "先生，媒体已静音；若要同时将系统响铃切换为震动，请授予勿扰权限。"
                    JSONObject().put("ok", true).put("action", "mute_media_only").put("speech", msg)
                } else {
                    val res = runCatching {
                        am.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                    }
                    if (res.isFailure) {
                        val msg = "先生，静音操作受系统权限限制。"
                        JSONObject().put("ok", false).put("need_permission", msg).put("speech", msg)
                    } else {
                        JSONObject().put("ok", true).put("action", "mute").put("speech", "好的先生，手表已调为静音震动。")
                    }
                }
            }
            "unmute" -> {
                val res = runCatching {
                    am.ringerMode = AudioManager.RINGER_MODE_NORMAL
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                }
                if (res.isFailure) {
                    val msg = "先生，恢复响铃触发了系统安全限制，请先授予勿扰控制权限。"
                    JSONObject().put("ok", false).put("need_permission", msg).put("speech", msg)
                } else {
                    JSONObject().put("ok", true).put("action", "unmute").put("speech", "好的先生，已恢复响铃声音。")
                }
            }
            "dnd_on", "dnd_off" -> {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (nm == null) {
                    JSONObject().put("ok", false).put("error", "通知服务不可用").put("speech", "先生，通知服务当前不可用。")
                } else if (!nm.isNotificationPolicyAccessGranted) {
                    val (opened, exact, openedLabel) = launchWithFallbacks(
                        ctx,
                        listOf(
                            "勿扰访问权限页" to Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
                            "贾维斯应用详情页" to Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")),
                            "手表系统设置主页" to Intent(Settings.ACTION_SETTINGS),
                        ),
                    )
                    val note = when {
                        opened && exact -> "先生，请先在打开的页面授予贾维斯勿扰控制权限。"
                        opened -> "先生，手表系统未开放勿扰权限直达页，已为您打开${openedLabel}。"
                        else -> "先生，调节勿扰模式需要授权，但未能拉起系统设置页面。"
                    }
                    JSONObject()
                        .put("ok", false)
                        .put("need_permission", note)
                        .put("opened_fallback", opened)
                        .put("opened_label", openedLabel)
                        .put("speech", note)
                } else {
                    val filter = if (act == "dnd_on") {
                        NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    } else {
                        NotificationManager.INTERRUPTION_FILTER_ALL
                    }
                    nm.setInterruptionFilter(filter)
                    val speech = if (act == "dnd_on") "好的先生，已开启手表勿扰模式。" else "好的先生，已关闭勿扰模式。"
                    JSONObject().put("ok", true).put("action", act).put("speech", speech)
                }
            }
            else -> JSONObject().put("ok", false).put("error", "不支持的音频操作: $action").put("speech", "先生，暂不支持该音量操作。")
        }
    }

    fun controlDisplayAndMedia(ctx: Context, action: String, value: String = ""): JSONObject {
        val act = action.trim().lowercase(Locale.getDefault())
        return when (act) {
            "flashlight_on", "flashlight_off" -> {
                val on = act == "flashlight_on"
                ctx.sendBroadcast(
                    Intent(ACTION_FLASHLIGHT)
                        .setPackage(ctx.packageName)
                        .putExtra("on", on)
                )
                val speech = if (on) "已为您打开屏幕手电筒，轻触屏幕可关闭。" else "好的先生，已关闭手电筒。"
                JSONObject().put("ok", true).put("flashlight", on).put("speech", speech)
            }
            "brightness_up", "brightness_down", "set_brightness" -> {
                if (!Settings.System.canWrite(ctx)) {
                    val (opened, exact, openedLabel) = launchWithFallbacks(
                        ctx,
                        listOf(
                            "修改系统设置权限页" to Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}")),
                            "贾维斯应用详情页" to Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")),
                            "手表系统设置主页" to Intent(Settings.ACTION_SETTINGS),
                        ),
                    )
                    val note = when {
                        opened && exact -> "先生，请先在打开的界面允许贾维斯修改系统亮度设置。"
                        opened -> "先生，手表未开放亮度授权直达页，已为您打开${openedLabel}。"
                        else -> "先生，调整系统亮度需要修改系统设置权限，但手表未能打开设置页。"
                    }
                    return JSONObject()
                        .put("ok", false)
                        .put("need_permission", note)
                        .put("opened_fallback", opened)
                        .put("opened_label", openedLabel)
                        .put("speech", note)
                }
                val cur = runCatching {
                    Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
                }.getOrDefault(128)
                val next = when (act) {
                    "brightness_up" -> (cur + 55).coerceAtMost(255)
                    "brightness_down" -> (cur - 55).coerceAtLeast(25)
                    else -> {
                        val pct = value.toIntOrNull()?.coerceIn(5, 100) ?: 50
                        ((pct / 100f) * 255f).roundToInt().coerceIn(20, 255)
                    }
                }
                Settings.System.putInt(
                    ctx.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                )
                Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, next)
                val pct = ((next / 255f) * 100).roundToInt()
                JSONObject()
                    .put("ok", true)
                    .put("brightness_percent", pct)
                    .put("speech", "好的先生，屏幕亮度已调至百分之${pct}。")
            }
            "media_play_pause" -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, act, "已切换音乐播放与暂停。")
            "media_next" -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT, act, "好的先生，已切到下一首。")
            "media_prev" -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS, act, "好的先生，已切回上一首。")
            "open_app" -> openWatchAppOrSettings(ctx, value)
            else -> JSONObject().put("ok", false).put("error", "不支持的设备控制: $action").put("speech", "先生，暂不支持该显示或媒体控制。")
        }
    }

    private fun dispatchMediaKey(ctx: Context, keyCode: Int, label: String, speech: String): JSONObject {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return JSONObject().put("ok", false).put("error", "音频服务不可用").put("speech", "先生，音频服务当前不可用。")
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        return JSONObject().put("ok", true).put("media", label).put("speech", speech)
    }

    fun openWatchAppOrSettings(ctx: Context, target: String): JSONObject {
        val t = target.trim().lowercase(Locale.getDefault())
        val pm = ctx.packageManager

        fun pkgIntent(pkg: String): Intent? = pm.getLaunchIntentForPackage(pkg)

        val candidates: List<Pair<String, Intent>> = when {
            t.contains("notif") || t.contains("通知") -> listOf(
                "通知读取权限设置" to Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                "贾维斯通知设置页" to Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName),
                "贾维斯应用详情页" to Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")),
                "手表系统设置主页" to Intent(Settings.ACTION_SETTINGS),
            )
            t.contains("write") || t.contains("修改系统") -> listOf(
                "修改系统设置权限页" to Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}")),
                "贾维斯应用详情页" to Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")),
                "手表系统设置主页" to Intent(Settings.ACTION_SETTINGS),
            )
            t.contains("wifi") || t.contains("无线") -> listOf(
                "手表无线网设置" to Intent(Settings.ACTION_WIFI_SETTINGS),
                "手表系统设置主页" to Intent(Settings.ACTION_SETTINGS),
            )
            t.contains("bluetooth") || t.contains("蓝牙") -> listOf(
                "手表蓝牙设置" to Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                "手表系统设置主页" to Intent(Settings.ACTION_SETTINGS),
            )
            t.contains("setting") || t.contains("设置") -> listOf(
                "手表系统设置" to Intent(Settings.ACTION_SETTINGS),
            )
            t.contains("find") || t.contains("找手机") || t.contains("查找手机") -> buildList {
                pkgIntent("com.samsung.android.watch.findmyphone")?.let { add("查找我的手机" to it) }
                pkgIntent("com.google.android.wearable.app")?.let { add("Wear OS 助手" to it) }
            }
            t.contains("health") || t.contains("健康") || t.contains("步数") -> buildList {
                pkgIntent("com.sec.android.app.shealth")?.let { add("三星健康" to it) }
                pkgIntent("com.samsung.android.wear.shealth")?.let { add("三星健康" to it) }
            }
            t.contains("weather") || t.contains("天气") -> buildList {
                pkgIntent("com.samsung.android.watch.weather")?.let { add("手表天气" to it) }
                pkgIntent("com.sec.android.daemonapp")?.let { add("手表天气" to it) }
            }
            t.contains("calendar") || t.contains("日历") -> buildList {
                pkgIntent("com.samsung.android.calendar")?.let { add("手表日历" to it) }
                pkgIntent("com.samsung.android.watch.calendar")?.let { add("手表日历" to it) }
            }
            else -> emptyList()
        }

        if (candidates.isEmpty()) {
            val err = "手表未找到或无法打开『$target』"
            val speech = "先生，手表上未能打开${target}，系统没有提供对应的入口。"
            return JSONObject()
                .put("ok", false)
                .put("exact", false)
                .put("opened_label", "")
                .put("error", err)
                .put("speech", speech)
        }

        val (launched, exact, openedLabel) = launchWithFallbacks(ctx, candidates)
        if (!launched) {
            val err = "手表未找到或无法打开『$target』"
            val speech = "先生，手表上未能打开${target}，系统没有提供对应的入口。"
            return JSONObject()
                .put("ok", false)
                .put("exact", false)
                .put("opened_label", "")
                .put("error", err)
                .put("speech", speech)
        }

        if (exact) {
            val speech = "好的先生，已为您打开${openedLabel}。"
            return JSONObject()
                .put("ok", true)
                .put("exact", true)
                .put("opened_label", openedLabel)
                .put("speech", speech)
        }

        val isNotifTarget = t.contains("notif") || t.contains("通知")
        val fallbackNote = "三星手表系统未开放该直达页面，已为您打开${openedLabel}"
        val speech = if (isNotifTarget) {
            "先生，手表系统未开放通知读取直达页，已为您打开${openedLabel}；若列表里没有通知读取开关，可在电脑连一次ADB永久授权。"
        } else {
            "先生，手表系统未开放该直达页，已为您打开${openedLabel}。"
        }
        return JSONObject()
            .put("ok", true)
            .put("exact", false)
            .put("opened_label", openedLabel)
            .put("fallback_note", fallbackNote)
            .put("speech", speech)
    }

    fun searchContacts(ctx: Context, nameQuery: String): List<ContactMatch> {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        val q = nameQuery.trim().lowercase(Locale.getDefault())
        val out = ArrayList<ContactMatch>(5)
        val seen = HashSet<String>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        runCatching {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
            )?.use { c ->
                val nameIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (c.moveToNext() && out.size < 6) {
                    val name = if (nameIdx >= 0) c.getString(nameIdx)?.trim().orEmpty() else ""
                    val num = if (numIdx >= 0) c.getString(numIdx)?.trim().orEmpty() else ""
                    if (name.isBlank() || num.isBlank()) continue
                    if (q.isNotBlank() && !name.lowercase(Locale.getDefault()).contains(q) && !num.contains(q)) {
                        continue
                    }
                    val key = "$name|${num.replace(Regex("[\\s-]"), "")}"
                    if (seen.add(key)) {
                        out.add(ContactMatch(name, num))
                    }
                }
            }
        }
        return out
    }

    fun makePhoneCall(ctx: Context, query: String): JSONObject {
        val raw = query.trim()
        if (raw.isBlank()) {
            return JSONObject().put("ok", false).put("error", "未提供联系人或号码").put("speech", "先生，请告诉我联系人的姓名或电话号码。")
        }

        val digitsOnly = raw.replace(Regex("[\\s-]"), "")
        val chosenNumber: String
        val chosenName: String

        if (digitsOnly.matches(Regex("^\\+?\\d{3,15}$"))) {
            chosenNumber = digitsOnly
            chosenName = raw
        } else {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                val msg = "手表尚未获得通讯录读取权限，请在手表弹窗中点击允许"
                return JSONObject().put("ok", false).put("need_permission", msg).put("speech", "先生，${msg}。")
            }
            val matches = searchContacts(ctx, raw)
            if (matches.isEmpty()) {
                val msg = "通讯录里没有找到名为『$raw』的联系人"
                return JSONObject().put("ok", false).put("error", msg).put("speech", "先生，${msg}。")
            }
            val exact = matches.filter { it.name.equals(raw, ignoreCase = true) }
            val distinctNames = matches.map { it.name }.distinct()
            if (exact.size == 1) {
                chosenNumber = exact[0].number
                chosenName = exact[0].name
            } else if (distinctNames.size > 1) {
                val arr = JSONArray()
                val namesList = ArrayList<String>()
                matches.take(4).forEach {
                    arr.put(JSONObject().put("name", it.name).put("number", it.number))
                    if (!namesList.contains(it.name)) namesList.add(it.name)
                }
                return JSONObject()
                    .put("ok", false)
                    .put("need_disambiguation", true)
                    .put("candidates", arr)
                    .put("speech", "先生，通讯录里找到多个匹配联系人：${namesList.joinToString("、")}，请问要拨给哪一位？")
            } else {
                chosenNumber = matches[0].number
                chosenName = matches[0].name
            }
        }

        val hasCallPerm = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val dialable = chosenNumber.replace(Regex("[^+0-9*#]"), "")
        if (dialable.isBlank()) {
            return JSONObject().put("ok", false).put("error", "号码格式无效").put("speech", "先生，『${chosenName}』的电话号码格式无效。")
        }
        val intent = Intent(action, Uri.fromParts("tel", dialable, null))
        val (launched, err) = launchActivitySafe(ctx, intent)
        val speech = when {
            !launched -> "先生，未能调起电话应用呼叫${chosenName}（$err）。"
            hasCallPerm -> "好的先生，正在为您呼叫${chosenName}。"
            else -> "好的先生，已为您在拨号盘填入${chosenName}的号码，请轻触拨出。"
        }

        return JSONObject()
            .put("ok", launched)
            .put("name", chosenName)
            .put("number", chosenNumber)
            .put("mode", if (hasCallPerm) "direct_call" else "dialer_confirm")
            .put("error", err)
            .put("speech", speech)
    }
}
