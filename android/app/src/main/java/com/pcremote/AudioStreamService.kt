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
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Foreground Service (mediaPlayback) khusus saat "Speaker HP" aktif.
 * Menjaga socket jaringan & CPU tetap hidup di background (MIUI/HyperOS/Doze) serta
 * menyediakan kontrol media cepat (Prev / Play-Pause / Next / Matikan) langsung di notifikasi & lockscreen.
 */
class AudioStreamService : Service() {
    companion object {
        private const val CHANNEL_ID = "pcremote_speaker_hp"
        private const val NOTIF_ID = 45821
        private const val ACTION_STOP = "com.pcremote.ACTION_STOP_SPEAKER"
        private const val ACTION_PREV = "com.pcremote.ACTION_MEDIA_PREV"
        private const val ACTION_PLAY_PAUSE = "com.pcremote.ACTION_MEDIA_PLAYPAUSE"
        private const val ACTION_NEXT = "com.pcremote.ACTION_MEDIA_NEXT"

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

    private var obsJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                obsJob?.cancel()
                obsJob = null
                if (Core.isInitialized()) Core.conn.setPhoneSpeaker(false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PREV -> {
                if (Core.isInitialized()) Core.conn.mediaCmd("prev")
                return START_NOT_STICKY
            }
            ACTION_PLAY_PAUSE -> {
                if (Core.isInitialized()) Core.conn.mediaCmd("playpause")
                return START_NOT_STICKY
            }
            ACTION_NEXT -> {
                if (Core.isInitialized()) Core.conn.mediaCmd("next")
                return START_NOT_STICKY
            }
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

        if (obsJob?.isActive != true && Core.isInitialized()) {
            obsJob = Core.scope.launch {
                combine(Core.conn.media, Core.conn.serverName) { m, pc ->
                    listOf(m.active, m.title, m.artist, m.playing, pc)
                }.distinctUntilChanged().collect {
                    runCatching {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.notify(NOTIF_ID, buildNotification())
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        obsJob?.cancel()
        obsJob = null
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
            description = "Menjaga streaming audio PC ke HP & kontrol media di lockscreen"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun actionPi(action: String, reqCode: Int): PendingIntent {
        val i = Intent(this, AudioStreamService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this, reqCode, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val m = if (Core.isInitialized()) Core.conn.media.value else MediaInfo()
        val pcName = if (Core.isInitialized()) Core.conn.serverName.value.ifBlank { "PC" } else "PC"
        val title = if (m.active && m.title.isNotBlank()) m.title else "Speaker HP aktif"
        val sub = if (m.active && m.title.isNotBlank()) {
            if (m.artist.isNotBlank()) "${m.artist} · $pcName" else pcName
        } else {
            "Memutar audio dari $pcName"
        }

        val prevAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_previous),
            "Sebelumnya",
            actionPi(ACTION_PREV, 2),
        ).build()
        val playPauseAction = Notification.Action.Builder(
            Icon.createWithResource(
                this,
                if (m.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            ),
            if (m.playing) "Jeda" else "Putar",
            actionPi(ACTION_PLAY_PAUSE, 3),
        ).build()
        val nextAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_next),
            "Berikutnya",
            actionPi(ACTION_NEXT, 4),
        ).build()
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_lock_silent_mode_off),
            "Matikan",
            actionPi(ACTION_STOP, 1),
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle(title)
            .setContentText(sub)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openPi)
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .addAction(stopAction)
            .setStyle(Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2))
            .build()
    }
}
