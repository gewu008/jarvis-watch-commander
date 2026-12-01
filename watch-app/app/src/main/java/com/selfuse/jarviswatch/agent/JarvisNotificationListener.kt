package com.selfuse.jarviswatch.agent

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.selfuse.jarviswatch.Prefs
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class NotifRecord(
    val id: String,
    val packageName: String,
    val category: String, // "wechat" | "phone" | "sms" | "other"
    val appLabel: String,
    val sender: String,
    val text: String,
    val timestampMs: Long,
    val replyAction: Notification.Action?,
)

/**
 * RAM-only notification ring buffer (max 30 entries, never persisted to disk).
 * For incoming WeChat/call alerts, broadcasts Option-B sender-only announcement
 * ("先生，XX发来一条微信。") without reading message bodies aloud automatically.
 */
class JarvisNotificationListener : NotificationListenerService() {

    companion object {
        const val ACTION_INCOMING_ANNOUNCE = "com.selfuse.jarviswatch.ACTION_INCOMING_ANNOUNCE"
        private const val MAX_RECORDS = 30
        private const val ANNOUNCE_COOLDOWN_MS = 15_000L

        private val buffer = ArrayDeque<NotifRecord>(MAX_RECORDS + 4)
        private val lastAnnounceBySender = HashMap<String, Long>()

        fun isEnabled(ctx: Context): Boolean {
            val enabled = runCatching {
                Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")
            }.getOrNull().orEmpty()
            val flat = ComponentName(ctx, JarvisNotificationListener::class.java).flattenToString()
            return enabled.contains(flat) || enabled.contains(JarvisNotificationListener::class.java.name)
        }

        fun getRecent(filter: String = "all", limit: Int = 8): List<NotifRecord> {
            val f = filter.trim().lowercase(Locale.getDefault())
            synchronized(buffer) {
                val filtered = buffer.asIterable().reversed().filter { rec ->
                    when {
                        f.isBlank() || f == "all" || f == "全部" -> true
                        f.contains("wechat") || f.contains("微信") -> rec.category == "wechat"
                        f.contains("phone") || f.contains("call") || f.contains("电话") || f.contains("来电") -> rec.category == "phone"
                        f.contains("sms") || f.contains("短信") -> rec.category == "sms"
                        else -> rec.sender.contains(f, ignoreCase = true) || rec.appLabel.contains(f, ignoreCase = true)
                    }
                }
                return filtered.take(limit.coerceIn(1, 20))
            }
        }

        fun replyToSender(ctx: Context, senderHint: String, replyText: String): Pair<Boolean, String> {
            val text = replyText.trim()
            if (text.isBlank()) return false to "回复内容为空"
            val hint = senderHint.trim().lowercase(Locale.getDefault())

            val target: NotifRecord? = synchronized(buffer) {
                val candidates = buffer.asIterable().reversed().filter { it.replyAction != null }
                if (hint.isBlank()) {
                    candidates.firstOrNull { it.category == "wechat" } ?: candidates.firstOrNull()
                } else {
                    candidates.firstOrNull {
                        it.sender.lowercase(Locale.getDefault()).contains(hint) ||
                            it.text.lowercase(Locale.getDefault()).contains(hint)
                    }
                }
            }

            if (target == null || target.replyAction == null) {
                return false to if (hint.isBlank()) {
                    "最近没有支持快捷回复的微信或短信通知"
                } else {
                    "没有找到来自『$senderHint』的可回复通知"
                }
            }

            val action = target.replyAction
            val inputs = action.remoteInputs
            if (inputs.isNullOrEmpty()) {
                return false to "该通知不支持后台快捷回复"
            }

            return try {
                val fill = Intent()
                val bundle = Bundle()
                for (ri in inputs) {
                    bundle.putCharSequence(ri.resultKey, text)
                }
                RemoteInput.addResultsToIntent(inputs, fill, bundle)
                action.actionIntent.send(ctx, 0, fill)
                true to "已回复给${target.sender}"
            } catch (t: Throwable) {
                false to "发送回复失败: ${t.message ?: "unknown"}"
            }
        }

        fun formatTime(tsMs: Long): String =
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(tsMs))
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName.orEmpty()
        if (pkg.isBlank() || pkg == packageName) return
        val notif = sbn.notification ?: return
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (sbn.isOngoing) return

        val category = classifyPackage(pkg)
        if (category == "other") return

        val extras = notif.extras ?: Bundle.EMPTY
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val body = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
        if (title.isBlank() && body.isBlank()) return

        val sender = extractSender(title, body, category)
        val appLabel = when (category) {
            "wechat" -> "微信"
            "phone" -> "电话"
            "sms" -> "短信"
            else -> pkg
        }
        val replyAction = findReplyAction(notif)
        val nowMs = System.currentTimeMillis()
        val recKey = "$pkg|$sender|$body"

        val shouldAnnounce: Boolean
        synchronized(buffer) {
            val dup = buffer.lastOrNull()?.let { prev ->
                (nowMs - prev.timestampMs) < ANNOUNCE_COOLDOWN_MS &&
                    "${prev.packageName}|${prev.sender}|${prev.text}" == recKey
            } ?: false
            if (dup) return

            buffer.addLast(
                NotifRecord(
                    id = "${sbn.key}|$nowMs",
                    packageName = pkg,
                    category = category,
                    appLabel = appLabel,
                    sender = sender,
                    text = body.ifBlank { title },
                    timestampMs = nowMs,
                    replyAction = replyAction,
                )
            )
            while (buffer.size > MAX_RECORDS) {
                buffer.removeFirst()
            }

            val lastAnn = lastAnnounceBySender["$category|$sender"] ?: 0L
            shouldAnnounce = (category == "wechat" || category == "phone") &&
                (nowMs - lastAnn) >= ANNOUNCE_COOLDOWN_MS
            if (shouldAnnounce) {
                lastAnnounceBySender["$category|$sender"] = nowMs
            }
        }

        if (shouldAnnounce && shouldSpeakIncomingAlert()) {
            // Option B: broadcast ONLY sender & category (NEVER message body)
            sendBroadcast(
                Intent(ACTION_INCOMING_ANNOUNCE)
                    .setPackage(packageName)
                    .putExtra("sender", sender)
                    .putExtra("category", category)
            )
        }
    }

    private fun shouldSpeakIncomingAlert(): Boolean {
        if (!Prefs.isWechatAnnounceEnabled(this)) return false
        if (Prefs.isQuietHoursEnabled(this)) {
            val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            if (h in 1..6) return false
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (nm != null && nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) {
            return false
        }
        val theater = runCatching {
            Settings.Global.getInt(contentResolver, "theater_mode_on", 0)
        }.getOrDefault(0)
        return theater == 0
    }

    private fun classifyPackage(pkg: String): String {
        val p = pkg.lowercase(Locale.getDefault())
        return when {
            p == "com.tencent.mm" -> "wechat"
            p.contains("dialer") || p.contains("telecom") || p.contains("incallui") || p.contains("phone") -> "phone"
            p.contains("mms") || p.contains("messaging") -> "sms"
            else -> "other"
        }
    }

    private fun extractSender(title: String, body: String, category: String): String {
        var s = title.ifBlank {
            if (category == "wechat") "微信联系人" else "未知来电"
        }
        // Handle group/count prefix like "张三 (2条消息)" -> "张三"
        s = s.replace(Regex("\\s*[（(]\\d+条.*?[)）]$"), "").trim()
        if (category == "wechat" && body.contains(": ") && s.contains("微信")) {
            val prefix = body.substringBefore(": ").trim()
            if (prefix.length in 1..18) s = prefix
        }
        return s.ifBlank { "联系人" }.take(20)
    }

    private fun findReplyAction(notif: Notification): Notification.Action? {
        val actions = notif.actions ?: return null
        for (a in actions) {
            val inputs = a.remoteInputs
            if (!inputs.isNullOrEmpty()) {
                return a
            }
        }
        return null
    }
}
