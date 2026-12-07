package com.lilayam.dellservertools.reminders

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lilayam.dellservertools.MainActivity
import com.lilayam.dellservertools.core.reminders.Reminder
import com.lilayam.dellservertools.core.reminders.ReminderTimes
import java.time.ZoneId

/** The "Reminders" notification: a tap opens the reminders list, "Done" marks it done without opening the app. */
open class ReminderNotifier(private val context: Context, private val zone: () -> ZoneId = { ZoneId.systemDefault() }) {
    private val nm = NotificationManagerCompat.from(context)

    fun ensureChannel() {
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH)
                .apply { description = "Reminders you set in this app. They work without a network." })
    }

    /** Android 13+ asks for the notification permission; before that only the app's notification switch counts. */
    open fun allowed(): Boolean = nm.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    /** Posts [r]; [late] says it came after its time (the phone was off, or an alarm was inexact). */
    fun post(r: Reminder, late: Boolean = false, now: Long = System.currentTimeMillis()) {
        if (!allowed()) return
        ensureChannel()
        val whenText = ReminderTimes.describe(r.dueAt, now, zone())
        val body = listOf(if (late) "Was due $whenText" else null, r.note.takeIf { it.isNotBlank() }).filterNotNull().joinToString("\n")
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(r.title)
            .apply { if (body.isNotEmpty()) setContentText(body.lineSequence().first()).setStyle(NotificationCompat.BigTextStyle().bigText(body)) }
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setWhen(r.dueAt).setShowWhen(true)
            .setContentIntent(PendingIntent.getActivity(context, r.id.hashCode(),
                Intent(context, MainActivity::class.java).putExtra(EXTRA_OPEN, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(0, "Done", PendingIntent.getBroadcast(context, r.id.hashCode(),
                Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.ACTION_DONE)
                    .setData(Uri.parse("reminder://${r.id}")).putExtra(ReminderReceiver.EXTRA_ID, r.id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        try {
            nm.notify(TAG, r.id.hashCode(), n)
        } catch (_: SecurityException) {
            // The permission was taken away since allowed(): an alarm must not crash.
        }
    }

    fun cancel(id: String) = nm.cancel(TAG, id.hashCode())

    companion object {
        const val CHANNEL = "reminders"
        const val TAG = "reminder"

        /** On the app's launch intent: open the Reminders screen. */
        const val EXTRA_OPEN = "com.lilayam.dellservertools.OPEN_REMINDERS"
    }
}
