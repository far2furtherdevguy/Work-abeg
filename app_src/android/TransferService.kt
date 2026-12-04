package com.touchshare.touchshare

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/** Keeps the process alive (and the radios awake) while files are moving, even if the screen locks. */
class TransferService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val chId = "touchshare_transfer"
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(
                    NotificationChannel(chId, "File transfer", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, chId) else Notification.Builder(this)
            val n = b.setContentTitle("TouchShare")
                .setContentText("Transferring files - keep the phones close")
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .build()
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(4711, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                } else {
                    startForeground(4711, n)
                }
            } catch (e: Exception) {
                startForeground(4711, n)
            }
            try {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                val w = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TouchShare:transfer")
                w.setReferenceCounted(false)
                w.acquire(30 * 60 * 1000L)
                wake = w
            } catch (_: Exception) {}
        } catch (e: Exception) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { wake?.release() } catch (_: Exception) {}
        wake = null
        super.onDestroy()
    }
}
