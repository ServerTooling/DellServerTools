package com.lilayam.dellservertools.reminders

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.lilayam.dellservertools.core.reminders.AlarmBackend

/**
 * One AlarmManager alarm per reminder. Exact (and allowed while the phone dozes) when the system lets the app,
 * otherwise inexact: the user can switch exact alarms off in settings at any time, and a permission taken away
 * between the check and the call falls back to an inexact alarm instead of crashing.
 */
class AndroidAlarmBackend(private val context: Context) : AlarmBackend {
    private val alarms = context.getSystemService(AlarmManager::class.java)

    override fun canScheduleExact(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()

    override fun schedule(id: String, atMillis: Long, exact: Boolean) {
        val pi = intent(id, create = true) ?: return
        if (exact) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
                return
            } catch (_: SecurityException) {
                // Exact alarms were switched off just now.
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
    }

    override fun cancel(id: String) {
        intent(id, create = false)?.let { alarms.cancel(it); it.cancel() }
    }

    private fun intent(id: String, create: Boolean): PendingIntent? = PendingIntent.getBroadcast(
        context, id.hashCode(),
        Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.ACTION_FIRE)
            // The data makes each reminder's intent distinct, whatever the request codes do.
            .setData(Uri.parse("reminder://$id")).putExtra(ReminderReceiver.EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or (if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE),
    )
}
