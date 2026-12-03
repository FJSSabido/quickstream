package com.quickstream.app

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
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Mantiene viva la grabación del podcast con la pantalla apagada o bloqueada, y pone
 * la notificación con Pausar / Seguir y Terminar.
 */
class PodcastService : Service() {

    companion object {
        const val ACTION_START = "com.quickstream.app.podcast.START"
        const val ACTION_PAUSE = "com.quickstream.app.podcast.PAUSE"
        const val ACTION_RESUME = "com.quickstream.app.podcast.RESUME"
        const val ACTION_FINISH = "com.quickstream.app.podcast.FINISH"
        private const val CHANNEL_ID = "quickstream_podcast"
        private const val NOTIF_ID = 44
        private const val DONE_ID = 45

        fun send(context: Context, action: String) {
            val i = Intent(context, PodcastService::class.java).setAction(action)
            if (action == ACTION_START) androidx.core.content.ContextCompat.startForegroundService(context, i)
            else context.startService(i)
        }

        private val recovering = mutableSetOf<String>()

        /** Grabaciones que se quedaron a medias por un cierre inesperado. */
        fun recoverOrphans(context: Context) {
            val ctx = context.applicationContext
            val busy = PodcastRecorder.state.value.status != PodcastStatus.IDLE
            val orphans = synchronized(recovering) {
                PodcastStore.orphanWavs(ctx, if (busy) PodcastRecorder.currentId else null)
                    .filter { recovering.add(it) }
            }
            if (orphans.isEmpty()) return
            Thread({
                val saved = orphans.mapNotNull { id ->
                    try { PodcastRecorder.convert(ctx, id) } finally { synchronized(recovering) { recovering.remove(id) } }
                }
                if (saved.isNotEmpty()) android.os.Handler(android.os.Looper.getMainLooper()).post {
                    Toast.makeText(ctx, "Se ha recuperado una grabación que quedó a medias", Toast.LENGTH_LONG).show()
                }
            }, "podcast-recover").start()
        }
    }

    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForegroundMic()
                if (PodcastRecorder.state.value.status == PodcastStatus.IDLE && !PodcastRecorder.start(this)) {
                    stopSelf(); return START_NOT_STICKY
                }
                observe()
            }
            ACTION_PAUSE -> PodcastRecorder.pause()
            ACTION_RESUME -> PodcastRecorder.resume()
            ACTION_FINISH -> PodcastRecorder.finish { ep -> onSaved(ep) }
            else -> if (PodcastRecorder.state.value.status == PodcastStatus.IDLE) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startForegroundMic() {
        ServiceCompat.startForeground(
            this, NOTIF_ID, build(PodcastRecorder.state.value),
            if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        )
    }

    private fun observe() {
        if (job != null) return
        job = CoroutineScope(Dispatchers.Main).launch {
            PodcastRecorder.state.collect { s ->
                if (s.status != PodcastStatus.IDLE) {
                    getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build(s))
                }
            }
        }
    }

    private fun onSaved(ep: Episode?) {
        job?.cancel(); job = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        val nm = getSystemService(NotificationManager::class.java)
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setColor(0xFF6D3FE0.toInt())
            .setContentTitle(if (ep != null) "Episodio guardado" else "No se guardó el episodio")
            .setContentText(ep?.let { "${it.title} · ${formatDuration(it.durationMs)}" }
                ?: "La grabación era demasiado corta o no se pudo preparar")
            .setContentIntent(episodesIntent())
            .setAutoCancel(true)
            .build()
        nm.notify(DONE_ID, n)
        stopSelf()
    }

    override fun onDestroy() {
        job?.cancel()
        super.onDestroy()
    }

    private fun episodesIntent() = PendingIntent.getActivity(
        this, 30, Intent(this, PodcastActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun action(action: String, code: Int) = PendingIntent.getService(
        this, code, Intent(this, PodcastService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun build(s: PodcastState): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Grabar podcast", NotificationManager.IMPORTANCE_LOW).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setColor(0xFF6D3FE0.toInt())
            .setContentIntent(PendingIntent.getActivity(
                this, 31, Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            ))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setGroup(CHANNEL_ID) // grupo propio: que Android no la junte con la otra y esconda los botones
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle().setShowActionsInCompactView(0, 1))
        when (s.status) {
            PodcastStatus.RECORDING -> b
                .setContentTitle("🎙️ Grabando podcast")
                // El cronómetro corre solo: no hace falta tocar la notificación cada segundo.
                .setWhen(System.currentTimeMillis() - s.elapsedMs)
                .setUsesChronometer(true).setShowWhen(true)
                .addAction(android.R.drawable.ic_media_pause, "Pausar", action(ACTION_PAUSE, 32))
                .addAction(android.R.drawable.ic_menu_save, "Terminar", action(ACTION_FINISH, 33))
            PodcastStatus.PAUSED -> b
                .setContentTitle("⏸ Podcast en pausa")
                .setContentText(formatDuration(s.elapsedMs) + " grabado")
                .setShowWhen(false)
                .addAction(android.R.drawable.ic_media_play, "Seguir", action(ACTION_RESUME, 34))
                .addAction(android.R.drawable.ic_menu_save, "Terminar", action(ACTION_FINISH, 33))
            else -> b
                .setContentTitle("Preparando el episodio…")
                .setContentText(formatDuration(s.elapsedMs))
                .setShowWhen(false)
                .setStyle(null)
                .setProgress(100, (s.progress * 100).toInt(), s.progress == 0f)
        }
        return b.build()
    }
}

fun formatDuration(ms: Long): String {
    val t = ms / 1000
    val h = t / 3600
    return if (h > 0) "%d:%02d:%02d".format(h, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
}
