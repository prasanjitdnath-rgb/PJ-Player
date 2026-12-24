package com.pj.player

import android.app.*
import android.content.Intent
import android.os.IBinder

/** Keeps the process alive while a video's sound plays with the screen off or another app open. */
class BackgroundPlayService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("bg", "Background play", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, VideoPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        startForeground(41, Notification.Builder(this, "bg").setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(intent?.getStringExtra("title") ?: "Playing")
            .setContentText("Playing in background. Tap to return.")
            .setContentIntent(open).build())
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) { stopSelf() }
}
