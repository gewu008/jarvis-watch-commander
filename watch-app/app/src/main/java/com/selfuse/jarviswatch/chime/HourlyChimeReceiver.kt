package com.selfuse.jarviswatch.chime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.PowerManager
import com.selfuse.jarviswatch.Prefs
import java.util.Calendar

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
        try {
            wl?.acquire(25_000L)
            val afd = context.resources.openRawResourceFd(resId)
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
                prepare()
                setOnCompletionListener { player ->
                    try { player.release() } catch (_: Throwable) {}
                    try { if (wl?.isHeld == true) wl.release() } catch (_: Throwable) {}
                    pending.finish()
                }
                setOnErrorListener { player, _, _ ->
                    try { player.release() } catch (_: Throwable) {}
                    try { if (wl?.isHeld == true) wl.release() } catch (_: Throwable) {}
                    pending.finish()
                    true
                }
                start()
            }
            if (!mp.isPlaying) {
                mp.start()
            }
        } catch (_: Throwable) {
            try { if (wl?.isHeld == true) wl.release() } catch (_: Throwable) {}
            pending.finish()
        }
    }
}
