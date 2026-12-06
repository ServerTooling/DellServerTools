package com.lilayam.dellservertools.reminders

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Alarms and the notification's Done button ([ACTION_FIRE], [ACTION_DONE]), and everything that makes alarms stale and
 * so schedules them all again: a reboot, an app update, a clock or time zone change, and exact alarms being allowed or
 * taken away.
 */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val service = ReminderService.get(context)
        when (intent.action) {
            ACTION_FIRE -> intent.getStringExtra(EXTRA_ID)?.let(service::fire)
            ACTION_DONE -> intent.getStringExtra(EXTRA_ID)?.let(service::markDone)
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED, AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> service.resync()
        }
    }

    companion object {
        const val ACTION_FIRE = "com.lilayam.dellservertools.REMINDER_FIRE"
        const val ACTION_DONE = "com.lilayam.dellservertools.REMINDER_DONE"
        const val EXTRA_ID = "reminder_id"
    }
}
