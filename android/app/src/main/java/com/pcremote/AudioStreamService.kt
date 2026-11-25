package com.pcremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder

/**
 * Foreground Service (mediaPlayback) khusus saat "Speaker HP" aktif.
 * Mencegah Android 12-15 (MIUI/HyperOS/OneUI/Doze) membekukan socket jaringan atau CPU
 * saat layar HP mati atau pengguna berpindah ke aplikasi lain.
 */
class AudioStreamService : Service() {
    companion object {
        private const val CHANNEL_ID = "pcremote_speaker_hp"
        private const val NOTIF_ID = 45821
        private const val ACTION_STOP = "com.pcremote.ACTION_STOP_SPEAKER"

        fun start(ctx: Context) {
            runCatching {
                val app = ctx.applicationContext
                val i = Intent(app, AudioStreamService::class.java)
                app.startForegroundService(i)
            }
        }

        fun stop(ctx: Context) {
            runCatching {
                val app = ctx.applicationContext
                app.stopService(Intent(app, AudioStreamService::class.java))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (Core.isInitialized()) {
                Core.conn.setPhoneSpeaker(false)
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannel()
        val notif = buildNotification()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }.onFailure {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Speaker HP",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Menjaga streaming audio PC ke HP tetap aktif di latar belakang"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, AudioStreamService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pcName = if (Core.isInitialized()) Core.conn.serverName.value.ifBlank { "PC" } else "PC"
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle("Speaker HP aktif")
            .setContentText("Memutar audio dari $pcName")
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(
                Notification.Action.Builder(null as Icon?, "Matikan", stopPi).build()
            )
            .build()
    }
}
