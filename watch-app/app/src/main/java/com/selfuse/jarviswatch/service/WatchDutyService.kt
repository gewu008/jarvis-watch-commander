package com.selfuse.jarviswatch.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.selfuse.jarviswatch.MainActivity
import com.selfuse.jarviswatch.Prefs
import com.selfuse.jarviswatch.net.CommanderClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Calendar
import kotlin.concurrent.thread

class WatchDutyService : Service() {
    companion object {
        const val CHANNEL_ID = "jarvis_duty_channel"
        const val ALERT_CHANNEL_ID = "jarvis_alert_channel"
        const val NOTIF_ID = 7001
        const val ACTION_TASK_ALERT = "com.selfuse.jarviswatch.ACTION_TASK_ALERT"
        const val ACTION_FLEET_UPDATE = "com.selfuse.jarviswatch.ACTION_FLEET_UPDATE"

        @Volatile
        var isWsConnected: Boolean = false
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, WatchDutyService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, WatchDutyService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var ws: WebSocket? = null
    private var destroyed = false
    private var connecting = false
    private var lastNotifText: String = ""
    private val backoffDelaysMs = longArrayOf(10_000L, 30_000L, 60_000L, 180_000L, 300_000L)
    private var backoffStep = 0
    private val reconnectRunnable = Runnable { connectWs() }

    private var netCallbackRegistered = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post {
                if (!destroyed && !isWsConnected && !connecting && Prefs.isHomeDutyEnabled(this@WatchDutyService)) {
                    backoffStep = 0
                    handler.removeCallbacks(reconnectRunnable)
                    handler.postDelayed(reconnectRunnable, 1500L)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.ensureBatteryDefaultsMigrated(this)
        ensureChannels()
        startForeground(NOTIF_ID, buildForegroundNotif("J.A.R.V.I.S. 电脑值守待命中"))
        lastNotifText = "J.A.R.V.I.S. 电脑值守待命中"
        if (!Prefs.isHomeDutyEnabled(this)) {
            stopSelf()
            return
        }
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            netCallbackRegistered = runCatching {
                cm.registerDefaultNetworkCallback(networkCallback)
                true
            }.getOrDefault(false)
        }
        connectWs()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Prefs.isHomeDutyEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        if (netCallbackRegistered) {
            netCallbackRegistered = false
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(networkCallback) }
        }
        ws?.close(1000, "duty stopped")
        ws = null
        isWsConnected = false
        super.onDestroy()
    }

    private fun connectWs() {
        if (destroyed || !Prefs.isHomeDutyEnabled(this) || connecting) return

        val now = Calendar.getInstance()
        val hour = now.get(Calendar.HOUR_OF_DAY)
        if (Prefs.isQuietHoursEnabled(this) && hour in 1..6) {
            ws?.cancel()
            ws = null
            isWsConnected = false
            updateNotif("夜间省电休眠中 (07:00 恢复)")
            val wake = (now.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, 7)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 5)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= now.timeInMillis) add(Calendar.DAY_OF_MONTH, 1)
            }
            val waitMs = (wake.timeInMillis - now.timeInMillis).coerceAtLeast(60_000L)
            handler.removeCallbacks(reconnectRunnable)
            handler.postDelayed(reconnectRunnable, waitMs)
            return
        }

        connecting = true
        thread(start = true, isDaemon = true, name = "JarvisDutyProbe") {
            val reachable = runCatching { CommanderClient.checkHealth(this@WatchDutyService) }.getOrDefault(false)
            handler.post {
                connecting = false
                if (destroyed || !Prefs.isHomeDutyEnabled(this@WatchDutyService)) return@post
                if (!reachable) {
                    scheduleReconnect()
                    return@post
                }
                openSocketOnMain()
            }
        }
    }

    private fun openSocketOnMain() {
        val old = ws
        ws = null
        old?.cancel()

        val socket = CommanderClient.openWebSocket(this, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                handler.post {
                    if (destroyed || webSocket !== ws) return@post
                    isWsConnected = true
                    backoffStep = 0
                    updateNotif("J.A.R.V.I.S. 已直连电脑总管")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handler.post {
                    if (destroyed || webSocket !== ws) return@post
                    try {
                        val obj = JSONObject(text)
                        when (obj.optString("type")) {
                            "task_completed" -> onTaskCompleted(obj)
                            "fleet_update" -> {
                                sendBroadcast(
                                    Intent(ACTION_FLEET_UPDATE)
                                        .setPackage(packageName)
                                        .putExtra("json", obj.optJSONObject("data")?.toString().orEmpty())
                                )
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handler.post {
                    if (destroyed || webSocket !== ws) return@post
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handler.post {
                    if (destroyed || webSocket !== ws) return@post
                    scheduleReconnect()
                }
            }
        })
        ws = socket
    }

    private fun scheduleReconnect() {
        isWsConnected = false
        if (destroyed || !Prefs.isHomeDutyEnabled(this)) return
        updateNotif("J.A.R.V.I.S. 离线等待重连...")
        val delayMs = backoffDelaysMs[backoffStep.coerceAtMost(backoffDelaysMs.lastIndex)]
        if (backoffStep < backoffDelaysMs.lastIndex) {
            backoffStep++
        }
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun onTaskCompleted(obj: JSONObject) {
        vibrateDoublePulse()
        val convId = obj.optString("conv_id")
        val title = obj.optString("title", "窗口任务")
        val promptText = obj.optString("prompt_text", "已完成，需要为您播报详细汇报吗？")
        val audioUrl = obj.optString("audio_url", "")

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_TASK_ALERT
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("conv_id", convId)
            putExtra("title", title)
            putExtra("prompt_text", promptText)
            putExtra("audio_url", audioUrl)
        }
        try {
            startActivity(launchIntent)
        } catch (_: Throwable) {
            val pi = PendingIntent.getActivity(
                this,
                7002,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val n = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("$title · 已完工")
                .setContentText("点击听贾维斯详细汇报")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .build()
            nm.notify(7002, n)
        }
    }

    private fun vibrateDoublePulse() {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vib.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 70, 90, 110), -1))
        } catch (_: Throwable) {
        }
    }

    private fun updateNotif(text: String) {
        if (text == lastNotifText) return
        lastNotifText = text
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildForegroundNotif(text))
    }

    private fun buildForegroundNotif(content: String): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("J.A.R.V.I.S. 总管")
            .setContentText(content)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()
    }

    private fun ensureChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "J.A.R.V.I.S. 后台连接", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL_ID, "窗口完工语音提醒", NotificationManager.IMPORTANCE_HIGH)
        )
    }
}
