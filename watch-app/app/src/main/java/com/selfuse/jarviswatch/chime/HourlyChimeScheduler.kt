package com.selfuse.jarviswatch.chime

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import com.selfuse.jarviswatch.Prefs
import java.util.Calendar

object HourlyChimeScheduler {
    const val ACTION_CHIME = "com.selfuse.jarviswatch.ACTION_HOURLY_CHIME"

    fun scheduleNext(ctx: Context) {
        if (!Prefs.isChimeEnabled(ctx)) return
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(ctx, HourlyChimeReceiver::class.java).setAction(ACTION_CHIME)
        val pi = PendingIntent.getBroadcast(
            ctx,
            1001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cal = Calendar.getInstance().apply {
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.HOUR_OF_DAY, 1)
            if (Prefs.isQuietHoursEnabled(ctx) && get(Calendar.HOUR_OF_DAY) in 1..6) {
                set(Calendar.HOUR_OF_DAY, 7)
            }
        }
        val triggerAt = cal.timeInMillis
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(ctx, HourlyChimeReceiver::class.java).setAction(ACTION_CHIME)
        val pi = PendingIntent.getBroadcast(
            ctx,
            1001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        am.cancel(pi)
    }

    fun shouldSuppressChime(ctx: Context, hour: Int): Boolean {
        if (Prefs.isQuietHoursEnabled(ctx) && hour in 1..6) return true
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (nm != null && nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) {
            return true
        }
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audio != null && (audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION)) {
            return true
        }
        // Check Wear OS theater / bedtime modes if exposed
        return try {
            val cr = ctx.contentResolver
            val theater = Settings.Global.getInt(cr, "theater_mode_on", 0) == 1
            val bedtime = Settings.Global.getInt(cr, "bedtime_mode", 0) == 1
            theater || bedtime
        } catch (_: Throwable) {
            false
        }
    }

    fun rawResIdForHour(ctx: Context, hour: Int): Int {
        val name = String.format("chime_%02d", ((hour % 24) + 24) % 24)
        return ctx.resources.getIdentifier(name, "raw", ctx.packageName)
    }
}
