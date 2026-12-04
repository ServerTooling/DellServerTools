package com.lilayam.dellservertools.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.view.KeyEvent
import com.lilayam.dellservertools.MainActivity

/**
 * Keeps speak mode alive with the screen off (a foreground service using the mic and playing speech), and owns a
 * media session so the steering-wheel or headset play/pause button reaches speak mode: it cuts Claude short.
 */
class VoiceService : Service() {
    private var session: MediaSession? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Speak mode", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("Speaking with Claude")
            .setContentText("Play/pause cuts in. Open the app to stop.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (!goForeground(notification)) {
            stopSelf()
            return
        }
        session = MediaSession(this, "claude-speak").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val key = if (Build.VERSION.SDK_INT >= 33) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (key?.action == KeyEvent.ACTION_UP && key.keyCode in BUTTONS) {
                        onMediaButton?.invoke()
                        return true
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }
            })
            setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
                .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                .build())
            isActive = true
        }
    }

    /**
     * Never lets a refused foreground start crash the app: Android 14 throws when the mic type is used without the
     * mic permission (or from the background). Speech still plays without the mic type; with neither, the service
     * stops and speak mode keeps working while the app is open.
     */
    private fun goForeground(notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT < 30) return runCatching { startForeground(ID, notification) }.isSuccess
        val withMic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        return runCatching { startForeground(ID, notification, withMic) }.isSuccess ||
            runCatching { startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) }.isSuccess
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        session?.release()
        session = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "speak-mode"
        private const val ID = 7301
        private val BUTTONS = setOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE)

        /** Speak mode's handler for play/pause; set while it's open. */
        @Volatile
        var onMediaButton: (() -> Unit)? = null

        /** Starts the service, only with the mic permission granted (without it Android 14 refuses the mic type). */
        fun start(context: Context) {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
            runCatching { context.startForegroundService(Intent(context, VoiceService::class.java)) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, VoiceService::class.java))
        }
    }
}
