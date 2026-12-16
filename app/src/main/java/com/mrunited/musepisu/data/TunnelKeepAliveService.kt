package com.mrunited.musepisu.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mrunited.musepisu.MainActivity

// Layanan latar belakang anti-DC: selama tunnel SSH hidup, notifikasi
// kecil ini menjaga proses aplikasi tidak dibunuh Android/Xiaomi saat
// user pindah ke aplikasi lain. Berhenti saat user memutus SSH manual
// (dari aplikasi atau tombol Putuskan di notifikasi).
class TunnelKeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            SshTunnel.disconnect()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "SSH terhubung"
        val notification = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIF_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Exception) {
            // Kalau sistem menolak foreground service, tunnel tetap jalan
            // seperti sebelumnya (tanpa penjaga latar belakang).
            stopSelf()
        }
        return START_STICKY
    }

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Tunnel SSH",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Menjaga tunnel SSH tetap terhubung di latar belakang"
                    setShowBadge(false)
                }
            )
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val disconnectIntent = PendingIntent.getService(
            this, 1,
            Intent(this, TunnelKeepAliveService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Musepisu • SSH")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Putuskan", disconnectIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "ssh_tunnel"
        private const val NOTIF_ID = 4201
        private const val EXTRA_TEXT = "extra_text"
        const val ACTION_DISCONNECT = "com.mrunited.musepisu.ACTION_DISCONNECT_SSH"

        fun start(context: Context, text: String) {
            try {
                val intent = Intent(context, TunnelKeepAliveService::class.java)
                    .putExtra(EXTRA_TEXT, text)
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                // Di latar belakang Android 12+ bisa menolak start FGS;
                // tunnel tetap jalan, hanya tanpa penjaga notifikasi.
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, TunnelKeepAliveService::class.java))
            } catch (_: Exception) {}
        }
    }
}
