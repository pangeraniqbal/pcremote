package com.pcremote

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
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Foreground Service adaptif (mediaPlayback | microphone) untuk "Phone Speaker" & "Wireless Mic".
 * Menjaga socket & tangkapan suara tetap hidup saat layar HP mati / pindah aplikasi (Android 14–16 / HyperOS)
 * serta hanya meminta tipe MICROPHONE saat izin RECORD_AUDIO sudah diberikan & Mic aktif.
 */
class AudioStreamService : Service() {
    companion object {
        private const val CHANNEL_ID = "pcremote_speaker_hp"
        private const val NOTIF_ID = 45821
        private const val ACTION_STOP_SPEAKER = "com.pcremote.ACTION_STOP_SPEAKER"
        private const val ACTION_STOP_MIC = "com.pcremote.ACTION_STOP_MIC"
        private const val ACTION_TOGGLE_MIC_MUTE = "com.pcremote.ACTION_TOGGLE_MIC_MUTE"
        private const val ACTION_PREV = "com.pcremote.ACTION_MEDIA_PREV"
        private const val ACTION_PLAY_PAUSE = "com.pcremote.ACTION_MEDIA_PLAYPAUSE"
        private const val ACTION_NEXT = "com.pcremote.ACTION_MEDIA_NEXT"

        fun sync(ctx: Context) {
            val spk = Core.isInitialized() && Core.conn.audioStream.value
            val mic = Core.isInitialized() && Core.conn.phoneMicActive.value
            if (spk || mic) start(ctx) else stop(ctx)
        }

        fun start(ctx: Context) {
            runCatching {
                val app = ctx.applicationContext
                app.startForegroundService(Intent(app, AudioStreamService::class.java))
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
            ACTION_STOP_SPEAKER -> {
                if (Core.isInitialized()) Core.conn.setPhoneSpeaker(false)
                if (!Core.isInitialized() || !Core.conn.phoneMicActive.value) {
                    stopServiceClean()
                    return START_NOT_STICKY
                }
            }
            ACTION_STOP_MIC -> {
                if (Core.isInitialized()) Core.conn.setPhoneMic(false)
                if (!Core.isInitialized() || !Core.conn.audioStream.value) {
                    stopServiceClean()
                    return START_NOT_STICKY
                }
            }
            ACTION_TOGGLE_MIC_MUTE -> {
                if (Core.isInitialized()) Core.conn.setPhoneMicMuted(!Core.conn.phoneMicMuted.value)
                refreshNotification()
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

        val spkOn = Core.isInitialized() && Core.conn.audioStream.value
        val micOn = Core.isInitialized() && Core.conn.phoneMicActive.value
        if (!spkOn && !micOn) {
            stopServiceClean()
            return START_NOT_STICKY
        }

        ensureChannel()
        val notif = buildNotification()
        val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                var fgsTypes = 0
                if (spkOn) fgsTypes = fgsTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                if (micOn && hasMicPerm) fgsTypes = fgsTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (fgsTypes == 0) fgsTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                startForeground(NOTIF_ID, notif, fgsTypes)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
                combine(
                    Core.conn.media,
                    Core.conn.serverName,
                    Core.conn.audioStream,
                    Core.conn.phoneMicActive,
                    Core.conn.phoneMicMuted,
                ) { m, pc, spk, mic, muted ->
                    listOf(m.active, m.title, m.artist, m.playing, pc, spk, mic, muted)
                }.distinctUntilChanged().collect {
                    refreshNotification()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun stopServiceClean() {
        obsJob?.cancel()
        obsJob = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun refreshNotification() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
        }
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
            "Phone Audio & Mic",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps Phone Speaker and Wireless Mic streaming active in background"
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
        val spkOn = Core.isInitialized() && Core.conn.audioStream.value
        val micOn = Core.isInitialized() && Core.conn.phoneMicActive.value
        val micMuted = Core.isInitialized() && Core.conn.phoneMicMuted.value
        val pcName = if (Core.isInitialized()) Core.conn.serverName.value.ifBlank { "PC" } else "PC"

        // Mode Mic-only: notifikasi bersih khusus Wireless Mic
        if (micOn && !spkOn) {
            val title = if (micMuted) "Wireless Mic Muted" else "Wireless Mic Live"
            val sub = "Streaming voice to $pcName"
            val muteAct = Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_btn_speak_now),
                if (micMuted) "Unmute" else "Mute",
                actionPi(ACTION_TOGGLE_MIC_MUTE, 5),
            ).build()
            val stopAct = Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_lock_silent_mode_off),
                "Stop Mic",
                actionPi(ACTION_STOP_MIC, 6),
            ).build()
            return Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_alldeck)
                .setContentTitle(title)
                .setContentText(sub)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(openPi)
                .addAction(muteAct)
                .addAction(stopAct)
                .build()
        }

        // Mode Speaker (atau Speaker + Mic bersamaan)
        val m = if (Core.isInitialized()) Core.conn.media.value else MediaInfo()
        val title = when {
            m.active && m.title.isNotBlank() -> m.title
            micOn -> if (micMuted) "Speaker & Mic (Muted)" else "Speaker & Wireless Mic"
            else -> "Phone Speaker Active"
        }
        val sub = when {
            micOn && m.active && m.title.isNotBlank() -> "Mic ${if (micMuted) "Muted" else "Live"} · ${m.artist.ifBlank { pcName }}"
            m.active && m.title.isNotBlank() -> if (m.artist.isNotBlank()) "${m.artist} · $pcName" else pcName
            micOn -> "Audio & Mic active with $pcName"
            else -> "Playing audio from $pcName"
        }

        val prevAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_previous),
            "Previous",
            actionPi(ACTION_PREV, 2),
        ).build()
        val playPauseAction = Notification.Action.Builder(
            Icon.createWithResource(
                this,
                if (m.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            ),
            if (m.playing) "Pause" else "Play",
            actionPi(ACTION_PLAY_PAUSE, 3),
        ).build()
        val nextAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_next),
            "Next",
            actionPi(ACTION_NEXT, 4),
        ).build()
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_lock_silent_mode_off),
            "Stop",
            actionPi(ACTION_STOP_SPEAKER, 1),
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_alldeck)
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
