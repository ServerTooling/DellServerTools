package com.lilayam.dellservertools.alerts

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lilayam.dellservertools.MainActivity
import com.lilayam.dellservertools.core.JsonFileStore
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.proxmox.RunnerAlertMemory
import com.lilayam.dellservertools.core.proxmox.RunnerAlerts
import com.lilayam.dellservertools.core.proxmox.RunnerCheck
import com.lilayam.dellservertools.core.proxmox.RunnerFailures
import com.lilayam.dellservertools.core.proxmox.RunnerWatch
import com.lilayam.dellservertools.core.proxmox.RunnersClient
import java.io.File

/**
 * The runner-failure notification: one per Proxmox host when a runner or its service newly fails (what counts, and
 * the once-per-failure memory, is the shared [RunnerAlerts]). Hosts are only polled once the Runners screen has read
 * their status, so a host without pve-runners is never asked. A tap opens the host, where Runners shows the details.
 */
class RunnerFailureNotifier(private val context: Context, private val store: JsonFileStore = defaultStore(context)) {
    private val nm = NotificationManagerCompat.from(context)

    fun ensureChannel() {
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, "Runner failures", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "A GitHub runner or the runners service on a Proxmox host failed." })
    }

    fun allowed(): Boolean = nm.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    // An unreadable file reads as nothing watched: at worst an alert is repeated, so no need to refuse like reminders do.
    fun watch() = synchronized(LOCK) { RunnerWatch.fromJson(runCatching { store.read() }.getOrNull()) }

    /** The Runners screen read this host's status: from now on the background check looks at it. */
    fun startWatching(profileId: String) = synchronized(LOCK) {
        val w = watch()
        if (!w.watching(profileId)) store.write(w.watch(profileId).toJson().toString())
    }

    fun stopWatching(profileId: String) = synchronized(LOCK) {
        store.write(watch().forget(profileId).toJson().toString())
    }

    /** One host's check: alerts for failures not alerted before, and remembers them. */
    fun process(profile: ServerProfile, check: RunnerCheck) = synchronized(LOCK) {
        val w = watch()
        val d = RunnerAlerts.decide(w.memory(profile.id), check)
        val summary = RunnerAlerts.summary(d.notify)
        // Notifications are off: leave the failure unalerted, so it is announced once the user allows them.
        if (summary != null && !allowed()) return@synchronized
        if (d.memory != w.memory(profile.id)) store.write(w.with(profile.id, d.memory).toJson().toString())
        val (title, text) = summary ?: return@synchronized
        ensureChannel()
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(text.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setSilent(com.lilayam.dellservertools.voice.SpeakModeActive.on)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, profile.id.hashCode(),
                Intent(context, MainActivity::class.java).putExtra(NeedsYouNotifier.EXTRA_PROFILE, profile.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        try {
            nm.notify(TAG, profile.id.hashCode(), n)
        } catch (_: SecurityException) {
            // Permission taken away since allowed(): a background check must not crash.
        }
    }

    companion object {
        const val CHANNEL = "runner_failures"
        const val TAG = "runner-failure"
        private val LOCK = Any()

        fun defaultStore(context: Context) = JsonFileStore(File(context.applicationContext.filesDir, "runner-alerts.json"))

        /** One host's background check with a ready client. */
        fun check(client: RunnersClient, profile: ServerProfile, notifier: RunnerFailureNotifier) =
            notifier.process(profile, RunnerFailures.check(client))
    }
}
