package com.selfuse.jarviswatch.chime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.selfuse.jarviswatch.Prefs
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean

class HourlyChimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
        ) {
            HourlyChimeScheduler.scheduleNext(context)
            return
        }

        HourlyChimeScheduler.scheduleNext(context)
        if (!Prefs.isChimeEnabled(context)) return

        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (HourlyChimeScheduler.shouldSuppressChime(context, hour)) return

        val resId = HourlyChimeScheduler.rawResIdForHour(context, hour)
        if (resId == 0) return

        val pending = goAsync()
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JarvisWatch:HourlyChime")
        val done = AtomicBoolean(false)
        var mp: MediaPlayer? = null
        val watchdog = Handler(Looper.getMainLooper())

        fun finishOnce() {
            if (!done.compareAndSet(false, true)) return
            watchdog.removeCallbacksAndMessages(null)
            runCatching { mp?.release() }
            mp = null
            runCatching { if (wl?.isHeld == true) wl.release() }
            runCatching { pending.finish() }
        }

        watchdog.postDelayed({ finishOnce() }, 20_000L)

        try {
            wl?.acquire(22_000L)
            val player = MediaPlayer()
            mp = player
            val afd = context.resources.openRawResourceFd(resId)
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            afd.close()
            player.setOnCompletionListener { finishOnce() }
            player.setOnErrorListener { _, _, _ ->
                finishOnce()
                true
            }
            player.prepare()
            player.start()
        } catch (_: Throwable) {
            finishOnce()
        }
    }
}
