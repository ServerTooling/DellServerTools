package com.lilayam.dellservertools.alerts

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
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.AlertMemory
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.FinishedBatch
import com.lilayam.dellservertools.core.claude.FinishedItem
import com.lilayam.dellservertools.core.claude.LiveSession
import com.lilayam.dellservertools.core.claude.SessionAlerts
import org.json.JSONArray
import org.json.JSONObject

/**
 * Posts the Claude alerts: "Needs you" (high priority, one notification per waiting session, taken down once it is
 * answered) and "Finished" (low priority, one batched notification). What to post comes from the shared
 * [SessionAlerts]; this only remembers it between polls and talks to Android.
 *
 * A tap opens the session through its folder's Remote Control link in the Claude app (or this app's Control Deck when
 * there is none). The app never answers for the user.
 */
class NeedsYouNotifier(
    private val context: Context,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val nm = NotificationManagerCompat.from(context)

    fun ensureChannels() {
        val m = context.getSystemService(NotificationManager::class.java) ?: return
        m.createNotificationChannel(NotificationChannel(CHANNEL_NEEDS_YOU, "Needs you", NotificationManager.IMPORTANCE_HIGH)
            .apply { description = "A Claude session on a Linux PC waits for your answer." })
        m.createNotificationChannel(NotificationChannel(CHANNEL_FINISHED, "Finished", NotificationManager.IMPORTANCE_LOW)
            .apply { description = "Claude sessions that finished their work, in one quiet notification." })
    }

    /**
     * One PC's poll. [foreground]: its Control Deck is on screen, so the user already sees what needs them: nothing is
     * posted for it, what it shows counts as seen, and its part of the "Finished" batch is cleared.
     */
    @Synchronized
    fun process(profile: ServerProfile, host: String, sessions: List<LiveSession>, folders: List<ClaudeFolder>, foreground: Boolean) {
        val d = SessionAlerts.decide(memory(profile.id), sessions)
        prefs.edit().putString(memoryKey(profile.id), d.memory.toJson().toString()).apply()
        d.clear.forEach { nm.cancel(SessionAlerts.key(profile.id, it), ID_NEEDS_YOU) }

        val before = finished()
        var batch = before.prune(nowSeconds())
        if (foreground) {
            batch = batch.without(profile.id)
        } else {
            d.notify.forEach { post(profile, host, it, SessionAlerts.link(it, folders)) }
            if (d.finished.isNotEmpty()) {
                batch = batch.add(d.finished.map { FinishedItem(profile.id, host, it.sessionId, it.name, nowSeconds()) })
            }
        }
        if (batch != before) {
            prefs.edit().putString(KEY_FINISHED, batch.toJson().toString()).apply()
            if (batch.isEmpty) nm.cancel(TAG_FINISHED, ID_FINISHED) else postFinished(batch)
        }
    }

    fun memory(profileId: String): AlertMemory =
        AlertMemory.fromJson(prefs.getString(memoryKey(profileId), null)?.let { runCatching { JSONObject(it) }.getOrNull() })

    fun finished(): FinishedBatch =
        FinishedBatch.fromJson(prefs.getString(KEY_FINISHED, null)?.let { runCatching { JSONArray(it) }.getOrNull() })

    /** Android 13+ asks for the notification permission; before that only the app's notification switch counts. */
    fun allowed(): Boolean = nm.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    private fun post(profile: ServerProfile, host: String, s: LiveSession, link: String?) {
        if (!allowed()) return
        ensureChannels()
        val key = SessionAlerts.key(profile.id, s.sessionId)
        val n = NotificationCompat.Builder(context, CHANNEL_NEEDS_YOU)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(SessionAlerts.title(s))
            .setContentText(SessionAlerts.text(s, host).lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(SessionAlerts.text(s, host)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openIntent(key, profile.id, link))
            .apply { s.waitingSince?.let { setWhen((it * 1000).toLong()).setShowWhen(true) } }
            .build()
        notify(key, ID_NEEDS_YOU, n)
    }

    private fun postFinished(batch: FinishedBatch) {
        if (!allowed()) return
        ensureChannels()
        val n = NotificationCompat.Builder(context, CHANNEL_FINISHED)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(batch.title)
            .setContentText(batch.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(batch.text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setNumber(batch.items.size)
            .setContentIntent(openIntent(TAG_FINISHED, batch.items.last().hostId, null))
            .build()
        notify(TAG_FINISHED, ID_FINISHED, n)
    }

    private fun notify(tag: String, id: Int, n: android.app.Notification) {
        // allowed() was checked; a permission taken away in between must not crash a background poll.
        try {
            nm.notify(tag, id, n)
        } catch (_: SecurityException) {
        }
    }

    private fun openIntent(key: String, profileId: String, link: String?): PendingIntent {
        val intent = if (link != null) {
            Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(context, MainActivity::class.java).putExtra(EXTRA_PROFILE, profileId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(context, key.hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val CHANNEL_NEEDS_YOU = "claude_needs_you"
        const val CHANNEL_FINISHED = "claude_finished"
        /** On the app's launch intent: open this Linux PC's Control Deck. */
        const val EXTRA_PROFILE = "com.lilayam.dellservertools.CLAUDE_PROFILE"
        const val TAG_FINISHED = "claude-finished"
        const val ID_NEEDS_YOU = 1
        const val ID_FINISHED = 2
        private const val PREFS = "claude_alerts"
        private const val KEY_FINISHED = "finished"
        private fun memoryKey(profileId: String) = "memory:$profileId"

        /**
         * One background poll of one PC: only an agent that advertises `session_state` is asked. The folders are read
         * only when something needs you, for the Remote Control link a tap opens.
         */
        fun poll(client: ClaudeHostClient, profile: ServerProfile, notifier: NeedsYouNotifier) {
            val info = client.info()
            if (!info.hasSessionState) return
            val sessions = client.sessionsState()
            val folders = if (sessions.any { it.needsYou }) runCatching { client.folders().folders }.getOrDefault(emptyList())
            else emptyList()
            notifier.process(profile, info.hostname.ifBlank { profile.displayName }, sessions, folders, foreground = false)
        }
    }
}
