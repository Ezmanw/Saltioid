package dev.saltioid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager

/** Keeps Linux running while the app is out of sight. */
class EngineService : Service() {
    private var awake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == OFF) {
            Engine.stop(applicationContext)
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("linux", "Linux is running", NotificationManager.IMPORTANCE_LOW))
        fun open(cls: Class<*>, n: Int) =
            PendingIntent.getActivity(this, n, Intent(this, cls), PendingIntent.FLAG_IMMUTABLE)
        val off = PendingIntent.getService(this, 3, Intent(this, EngineService::class.java).setAction(OFF), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "linux")
            .setSmallIcon(R.drawable.icon_one).setContentTitle("${Engine.state.value.busyWith?.let { id -> App.systems.list.value.find { it.id == id }?.name } ?: "Linux"} is running").setOngoing(true)
            .setContentIntent(open(MainActivity::class.java, 1))
            .addAction(Notification.Action.Builder(null, "Desktop", open(DesktopActivity::class.java, 2)).build())
            .addAction(Notification.Action.Builder(null, "Shut down", off).build())
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (awake == null) {
            awake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "saltioid:linux").apply { acquire() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        awake?.release()
        awake = null
        super.onDestroy()
    }

    companion object {
        private const val OFF = "off"
        fun start(c: Context) { c.startForegroundService(Intent(c, EngineService::class.java)) }
        fun stop(c: Context) { c.stopService(Intent(c, EngineService::class.java)) }
    }
}
