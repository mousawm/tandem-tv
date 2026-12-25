package app.tandem.tv

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Keeps the torrent engine running while another app's player is in front. */
class KeepAlive : Service() {
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val b = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("play", "Playing in another app", NotificationManager.IMPORTANCE_LOW)); Notification.Builder(this, "play")
        } else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setSmallIcon(R.drawable.ic_mark).setContentTitle("Streaming to your player").setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(1, n)
        return START_NOT_STICKY
    }
    companion object {
        fun start(c: Context) { runCatching { val i = Intent(c, KeepAlive::class.java); if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i) } }
        fun stop(c: Context) { c.stopService(Intent(c, KeepAlive::class.java)) }
    }
}
