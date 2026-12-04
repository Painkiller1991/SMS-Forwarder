package com.smsforwarder.app.net

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.smsforwarder.app.SmsForwarderApp
import com.smsforwarder.app.data.AppRole
import com.smsforwarder.app.sms.KeepAliveAlarmReceiver

/**
 * Doze-capable keep-alive for foreground services.
 * Receiver Listen ON uses a short tick so LAN listen survives screen-off / UI swipe;
 * sender uses a rarer safety net.
 */
object KeepAliveScheduler {
    private const val REQ = 7101
    /** Receiver: refresh listen path often enough for peer TCP after OEM sleep. */
    private const val RECEIVER_INTERVAL_MS = 90_000L
    /** Sender: rare safety net if OEM killed the FGS. */
    private const val SENDER_INTERVAL_MS = 15 * 60 * 1000L

    fun schedule(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = pending(context)
        val interval = intervalFor(context)
        val trigger = SystemClock.elapsedRealtime() + interval
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pi)
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(pending(context))
    }

    private fun intervalFor(context: Context): Long {
        val app = context.applicationContext as? SmsForwarderApp ?: return SENDER_INTERVAL_MS
        return when (app.prefs.role) {
            AppRole.RECEIVER -> RECEIVER_INTERVAL_MS
            else -> SENDER_INTERVAL_MS
        }
    }

    private fun pending(context: Context): PendingIntent {
        val intent = Intent(context, KeepAliveAlarmReceiver::class.java)
        return PendingIntent.getBroadcast(
            context,
            REQ,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
