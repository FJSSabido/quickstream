package com.quickstream.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executors

/**
 * Sube un episodio a Spreaker en segundo plano, con su progreso en una notificación:
 * aunque se salga de la app o se bloquee la pantalla, la subida sigue.
 */
class PodcastPublishService : Service() {

    companion object {
        private const val TAG = "PodcastPublish"
        private const val CHANNEL_ID = "quickstream_podcast_publicar"
        private const val NOTIF_PROGRESS = 47
        private const val NOTIF_DONE = 48
        private const val EXTRA_ID = "id"

        /** Episodios subiéndose ahora mismo y cuánto llevan (0..1). */
        val uploading = MutableStateFlow<Map<String, Float>>(emptyMap())

        fun start(ctx: Context, episodeId: String) {
            if (uploading.value.containsKey(episodeId)) return
            uploading.value = uploading.value + (episodeId to 0f)
            val i = Intent(ctx, PodcastPublishService::class.java).putExtra(EXTRA_ID, episodeId)
            androidx.core.content.ContextCompat.startForegroundService(ctx, i)
        }

        fun fileName(e: Episode) =
            e.title.replace('/', '-').replace(':', '.').replace(Regex("[\\\\*?\"<>|]"), " ")
                .trim().take(80).ifEmpty { e.id } + ".m4a"
    }

    private val worker = Executors.newSingleThreadExecutor()
    private var pending = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        val id = intent?.getStringExtra(EXTRA_ID)
        val e = id?.let { PodcastStore.load(this, it) }
        val first = progressNotification(e?.title ?: "Episodio", 0f)
        ServiceCompat.startForeground(
            this, NOTIF_PROGRESS, first,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        if (e == null) {
            id?.let { uploading.value = uploading.value - it }
            if (pending == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        pending++
        worker.execute { publish(e) ; finishOne() }
        return START_NOT_STICKY
    }

    private fun finishOne() {
        android.os.Handler(mainLooper).post {
            pending--
            if (pending <= 0) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun publish(e: Episode) {
        val nm = getSystemService(NotificationManager::class.java)
        var lastPct = -1
        try {
            val show = SpreakerClient.show(this) ?: throw IllegalStateException("No hay programa de Spreaker elegido")
            val r = SpreakerClient.publish(
                this, show.id, e.audio, fileName(e), e.title, e.description
            ) { p ->
                uploading.value = uploading.value + (e.id to p)
                val pct = (p * 100).toInt()
                if (pct != lastPct) {
                    lastPct = pct
                    try { nm.notify(NOTIF_PROGRESS, progressNotification(e.title, p)) } catch (_: SecurityException) {}
                }
            }
            // Puede que lo hayan editado mientras subía: se guarda sobre lo último.
            val now = PodcastStore.load(this, e.id) ?: e
            PodcastStore.update(this, now.copy(publishedAt = System.currentTimeMillis(), publishedUrl = r.url))
            done(e, "Publicado en «${show.title}»",
                if (SpreakerClient.spotifyUrl(this) == null)
                    "La primera vez, Spotify revisa tu programa: puede tardar hasta 2 días. Después, cada episodio sale en unas horas."
                else "Aparecerá en Spotify en unas horas.")
        } catch (x: SpreakerClient.AuthException) {
            Log.w(TAG, "Spreaker sin permiso", x)
            done(e, "No se pudo publicar «${e.title}»", "Vuelve a conectar tu cuenta de Spreaker y toca otra vez «Publicar en Spotify».")
        } catch (x: SpreakerClient.RateLimitException) {
            Log.w(TAG, "Spreaker pide esperar", x)
            done(e, "No se pudo publicar «${e.title}»",
                "Spreaker ha recibido demasiadas peticiones seguidas y ha pausado la conexión un rato. " +
                    "Espera unos minutos y toca otra vez «Publicar en Spotify».")
        } catch (x: SpreakerClient.TooLargeException) {
            Log.w(TAG, "Archivo demasiado grande para Spreaker", x)
            done(e, "«${e.title}» es demasiado largo para Spreaker", tooLargeHint())
        } catch (x: Exception) {
            Log.w(TAG, "No se pudo publicar ${e.id}", x)
            // Si el archivo pasa del tamaño habitual, lo más probable es que Spreaker haya
            // cortado la subida por eso y no por la conexión.
            if (SpreakerClient.mayBeTooLarge(e.audio))
                done(e, "No se pudo publicar «${e.title}»", "Seguramente es demasiado largo para Spreaker. " + tooLargeHint())
            else
                done(e, "No se pudo publicar «${e.title}»", "Revisa la conexión a internet y vuelve a intentarlo. (${x.message})")
        } finally {
            uploading.value = uploading.value - e.id
        }
    }

    private fun tooLargeHint() =
        "Spreaker suele aceptar hasta ${SpreakerClient.MAX_UPLOAD_BYTES / (1024 * 1024)} MB (unas 5 horas). " +
            "Recórtalo o divídelo en dos episodios y vuelve a publicarlo."

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        // Canales de la antigua guía para subir a mano con Spotify for Creators.
        nm.deleteNotificationChannel("quickstream_podcast_subida")
        nm.deleteNotificationChannel("quickstream_podcast_upload")
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Publicar episodios", NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    private fun openEpisodes(): PendingIntent = PendingIntent.getActivity(
        this, 60, Intent(this, PodcastActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun progressNotification(title: String, p: Float) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_sys_upload)
        .setColor(0xFF6D3FE0.toInt())
        .setContentTitle("Publicando «$title»")
        .setContentText("${(p * 100).toInt()} %")
        .setProgress(100, (p * 100).toInt(), false)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        // Sin esto Android la retrasa 10 s, y una subida corta acababa sin que se viera.
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(openEpisodes())
        .build()

    private fun done(e: Episode, title: String, text: String) {
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setColor(0xFF6D3FE0.toInt())
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openEpisodes())
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_DONE + e.id.hashCode().and(0xFFF), n)
        } catch (_: SecurityException) { /* sin permiso de notificaciones */ }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}
