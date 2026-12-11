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
import com.lilayam.dellservertools.core.claude.AlertRef
import com.lilayam.dellservertools.core.claude.AlertRouting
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
 * A tap opens the session: through its folder's Remote Control link in the Claude app, else (resolved when tapped, see
 * [AlertRouting]) its in-app chat or build, else this app's Control Deck. The app never answers for the user.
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
     * One PC's background poll: posts its new waits and finished sessions, takes down answered alerts.
     *
     * The background worker and the Control Deck each make their own notifier, so every read-modify-write of the
     * stored memory and batch holds the one process-wide [LOCK]: neither can overwrite what the other just recorded.
     */
    fun process(profile: ServerProfile, host: String, sessions: List<LiveSession>, folders: List<ClaudeFolder>) = synchronized(LOCK) {
        val d = SessionAlerts.decide(memory(profile.id), sessions)
        saveMemory(profile.id, d.memory)
        d.clear.forEach { nm.cancel(SessionAlerts.key(profile.id, it), ID_NEEDS_YOU) }
        d.notify.forEach { post(profile, host, it, SessionAlerts.link(it, folders)) }
        updateFinished { batch ->
            if (d.finished.isEmpty()) batch
            else batch.add(d.finished.map { FinishedItem(profile.id, host, it.sessionId, it.name, nowSeconds(), it.folder, it.run) })
        }
    }

    /**
     * The PC's Control Deck had [shown] on screen (see [SessionAlerts.seenOnDeck]): those waits count as seen and their
     * notifications go, and the PC's part of the "Finished" batch is read. Merged into what the background poll
     * recorded, never replacing it.
     */
    fun seen(profileId: String, shown: List<LiveSession>) = synchronized(LOCK) {
        saveMemory(profileId, memory(profileId).seen(shown))
        shown.filter { it.needsYou }.forEach { nm.cancel(SessionAlerts.key(profileId, it.sessionId), ID_NEEDS_YOU) }
        updateFinished { it.without(profileId) }
    }

    /** [sessionId]'s alert was opened straight into its session: it is read, the rest of the batch stays. */
    fun opened(profileId: String, sessionId: String) = synchronized(LOCK) {
        updateFinished { it.without(profileId, sessionId) }
    }

    private fun saveMemory(profileId: String, m: AlertMemory) {
        // commit, not apply: a worker process killed right after must not lose what was already alerted.
        prefs.edit().putString(memoryKey(profileId), m.toJson().toString()).commit()
    }

    private fun updateFinished(change: (FinishedBatch) -> FinishedBatch) {
        val before = finished()
        val batch = change(before.prune(nowSeconds()))
        if (batch != before) {
            prefs.edit().putString(KEY_FINISHED, batch.toJson().toString()).commit()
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
            .setSilent(com.lilayam.dellservertools.voice.SpeakModeActive.on)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openIntent(key, profile.id, link, AlertRef(s.sessionId, s.folder, s.run), s.sessionId))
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
            .setSilent(com.lilayam.dellservertools.voice.SpeakModeActive.on)
            .setAutoCancel(true)
            .setNumber(batch.items.size)
            .setContentIntent(openIntent(TAG_FINISHED, batch.items.last().hostId, null, batch.single?.ref, null))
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

    /**
     * [ref] says which session a tap should open (the deck then finds it, see [AlertRouting]); without it the tap opens
     * the PC's Control Deck. Extras don't make PendingIntents distinct, so each session's alert has its own data URI
     * ([sessionId]), and the one "Finished" notification a fixed one, renewed with every change of its batch.
     */
    private fun openIntent(key: String, profileId: String, link: String?, ref: AlertRef?, sessionId: String?): PendingIntent {
        val intent = if (link != null) {
            Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(context, MainActivity::class.java).putExtra(EXTRA_PROFILE, profileId)
                .setData(Uri.Builder().scheme("dellservertools").authority("claude-alert").appendPath(profileId)
                    .appendPath(sessionId ?: "finished").build())
                .apply {
                    if (ref != null) {
                        putExtra(EXTRA_SESSION, ref.sessionId)
                        ref.folder?.let { putExtra(EXTRA_FOLDER, it) }
                        ref.run?.let { putExtra(EXTRA_RUN, it) }
                    }
                }
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        // The "Finished" one is re-posted with a changing batch under one key: cancel the old PendingIntent so no extras of
        // an earlier batch (a session it no longer is about) survive in it.
        val flag = if (sessionId == null) PendingIntent.FLAG_CANCEL_CURRENT else PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getActivity(context, key.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or flag)
    }

    companion object {
        const val CHANNEL_NEEDS_YOU = "claude_needs_you"
        const val CHANNEL_FINISHED = "claude_finished"
        /** On the app's launch intent: open this Linux PC's Control Deck. */
        const val EXTRA_PROFILE = "com.lilayam.dellservertools.CLAUDE_PROFILE"
        /** With [EXTRA_PROFILE]: the session to open (its conversation id), with [EXTRA_FOLDER] and, for a build, [EXTRA_RUN]. */
        const val EXTRA_SESSION = "com.lilayam.dellservertools.CLAUDE_SESSION"
        const val EXTRA_FOLDER = "com.lilayam.dellservertools.CLAUDE_FOLDER"
        const val EXTRA_RUN = "com.lilayam.dellservertools.CLAUDE_RUN"
        const val TAG_FINISHED = "claude-finished"
        const val ID_NEEDS_YOU = 1
        const val ID_FINISHED = 2
        private const val PREFS = "claude_alerts"
        /** Serializes every notifier instance's read-modify-write of [PREFS] (the worker's and the deck's). */
        private val LOCK = Any()
        private const val KEY_FINISHED = "finished"
        private fun memoryKey(profileId: String) = "memory:$profileId"

        /** The session an alert tap carries, or null when it carries none (it opens the PC's Control Deck). */
        fun refOf(intent: Intent): AlertRef? = intent.getStringExtra(EXTRA_SESSION)?.takeIf { it.isNotEmpty() }?.let {
            AlertRef(it, intent.getStringExtra(EXTRA_FOLDER), intent.getStringExtra(EXTRA_RUN))
        }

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
            notifier.process(profile, info.hostname.ifBlank { profile.displayName }, sessions, folders)
        }
    }
}
