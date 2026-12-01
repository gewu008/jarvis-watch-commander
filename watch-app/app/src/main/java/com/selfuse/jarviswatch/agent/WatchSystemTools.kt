package com.selfuse.jarviswatch.agent

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

data class ContactMatch(
    val name: String,
    val number: String,
)

object WatchSystemTools {
    const val ACTION_FLASHLIGHT = "com.selfuse.jarviswatch.ACTION_FLASHLIGHT"

    fun setWatchAlarm(ctx: Context, hour: Int, minute: Int, label: String): JSONObject {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        val msg = label.trim().ifBlank { "贾维斯闹钟" }
        val ok = runCatching {
            val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, h)
                putExtra(AlarmClock.EXTRA_MINUTES, m)
                putExtra(AlarmClock.EXTRA_MESSAGE, msg)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(i)
            true
        }.getOrDefault(false)
        return JSONObject()
            .put("ok", ok)
            .put("time", String.format(Locale.getDefault(), "%02d:%02d", h, m))
            .put("label", msg)
    }

    fun controlAudio(ctx: Context, action: String, levelPercent: Int = -1): JSONObject {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return JSONObject().put("ok", false).put("error", "音频服务不可用")
        val act = action.trim().lowercase(Locale.getDefault())

        return when (act) {
            "volume_up" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
                am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_RAISE, 0)
                JSONObject().put("ok", true).put("action", "volume_up")
            }
            "volume_down" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
                am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_LOWER, 0)
                JSONObject().put("ok", true).put("action", "volume_down")
            }
            "set_volume" -> {
                val pct = levelPercent.coerceIn(0, 100)
                for (stream in intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_RING)) {
                    val max = am.getStreamMaxVolume(stream)
                    val target = ((pct / 100f) * max).roundToInt().coerceIn(0, max)
                    am.setStreamVolume(stream, target, 0)
                }
                JSONObject().put("ok", true).put("action", "set_volume").put("percent", pct)
            }
            "mute" -> {
                am.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                JSONObject().put("ok", true).put("action", "mute")
            }
            "unmute" -> {
                am.ringerMode = AudioManager.RINGER_MODE_NORMAL
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                JSONObject().put("ok", true).put("action", "unmute")
            }
            "dnd_on", "dnd_off" -> {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (nm == null) {
                    JSONObject().put("ok", false).put("error", "通知服务不可用")
                } else if (!nm.isNotificationPolicyAccessGranted) {
                    runCatching {
                        ctx.startActivity(
                            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                    JSONObject().put("ok", false).put("need_permission", "请在手表设置里授予贾维斯勿扰控制权限")
                } else {
                    val filter = if (act == "dnd_on") {
                        NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    } else {
                        NotificationManager.INTERRUPTION_FILTER_ALL
                    }
                    nm.setInterruptionFilter(filter)
                    JSONObject().put("ok", true).put("action", act)
                }
            }
            else -> JSONObject().put("ok", false).put("error", "不支持的音频操作: $action")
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
                JSONObject().put("ok", true).put("flashlight", on)
            }
            "brightness_up", "brightness_down", "set_brightness" -> {
                if (!Settings.System.canWrite(ctx)) {
                    runCatching {
                        val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                            data = Uri.parse("package:${ctx.packageName}")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        ctx.startActivity(intent)
                    }
                    return JSONObject().put("ok", false).put("need_permission", "请在打开的界面允许贾维斯修改系统亮度设置")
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
                JSONObject().put("ok", true).put("brightness_percent", ((next / 255f) * 100).roundToInt())
            }
            "media_play_pause" -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, act)
            "media_next" -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT, act)
            "media_prev" -> dispatchMediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS, act)
            "open_app" -> openWatchAppOrSettings(ctx, value)
            else -> JSONObject().put("ok", false).put("error", "不支持的设备控制: $action")
        }
    }

    private fun dispatchMediaKey(ctx: Context, keyCode: Int, label: String): JSONObject {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return JSONObject().put("ok", false).put("error", "音频服务不可用")
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        return JSONObject().put("ok", true).put("media", label)
    }

    private fun openWatchAppOrSettings(ctx: Context, target: String): JSONObject {
        val t = target.trim().lowercase(Locale.getDefault())
        val pm = ctx.packageManager
        val intent: Intent? = when {
            t.contains("wifi") -> Intent(Settings.ACTION_WIFI_SETTINGS)
            t.contains("bluetooth") || t.contains("蓝牙") -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            t.contains("notif") || t.contains("通知") -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            t.contains("setting") || t.contains("设置") -> Intent(Settings.ACTION_SETTINGS)
            t.contains("find") || t.contains("找手机") || t.contains("查找手机") -> {
                pm.getLaunchIntentForPackage("com.samsung.android.watch.findmyphone")
                    ?: pm.getLaunchIntentForPackage("com.google.android.wearable.app")
                    ?: Intent(Settings.ACTION_SETTINGS)
            }
            t.contains("health") || t.contains("健康") || t.contains("步数") -> {
                pm.getLaunchIntentForPackage("com.sec.android.app.shealth")
                    ?: pm.getLaunchIntentForPackage("com.samsung.android.wear.shealth")
            }
            t.contains("weather") || t.contains("天气") -> {
                pm.getLaunchIntentForPackage("com.samsung.android.watch.weather")
                    ?: pm.getLaunchIntentForPackage("com.sec.android.daemonapp")
            }
            t.contains("calendar") || t.contains("日历") -> {
                pm.getLaunchIntentForPackage("com.samsung.android.calendar")
                    ?: pm.getLaunchIntentForPackage("com.samsung.android.watch.calendar")
            }
            else -> null
        }

        if (intent == null) {
            return JSONObject().put("ok", false).put("error", "手表上未找到对应应用: $target")
        }
        val ok = runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        return JSONObject().put("ok", ok).put("opened", target)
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
        if (raw.isBlank()) return JSONObject().put("ok", false).put("error", "未提供联系人或号码")

        val digitsOnly = raw.replace(Regex("[\\s-]"), "")
        val chosenNumber: String
        val chosenName: String

        if (digitsOnly.matches(Regex("^\\+?\\d{3,15}$"))) {
            chosenNumber = digitsOnly
            chosenName = raw
        } else {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                return JSONObject().put("ok", false).put("need_permission", "手表尚未获得通讯录读取权限，请在手表弹窗中点击允许")
            }
            val matches = searchContacts(ctx, raw)
            if (matches.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "通讯录里没有找到名为『$raw』的联系人")
            }
            val exact = matches.filter { it.name.equals(raw, ignoreCase = true) }
            val distinctNames = matches.map { it.name }.distinct()
            if (exact.size == 1) {
                chosenNumber = exact[0].number
                chosenName = exact[0].name
            } else if (distinctNames.size > 1) {
                val arr = JSONArray()
                matches.take(4).forEach {
                    arr.put(JSONObject().put("name", it.name).put("number", it.number))
                }
                return JSONObject()
                    .put("ok", false)
                    .put("need_disambiguation", true)
                    .put("candidates", arr)
            } else {
                chosenNumber = matches[0].number
                chosenName = matches[0].name
            }
        }

        val hasCallPerm = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val launched = runCatching {
            val intent = Intent(action, Uri.parse("tel:${Uri.encode(chosenNumber)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)

        return JSONObject()
            .put("ok", launched)
            .put("name", chosenName)
            .put("number", chosenNumber)
            .put("mode", if (hasCallPerm) "direct_call" else "dialer_confirm")
    }
}
