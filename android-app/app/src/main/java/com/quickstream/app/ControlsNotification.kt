package com.quickstream.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow

/** Con qué se empezará a emitir: lo comparten la app y la notificación. */
data class StartSelection(
    val source: VideoSource = VideoSource.BACK_CAMERA,
    val micEnabled: Boolean = true
)

/**
 * Notificación con los mandos (frontal, trasera, pantalla, micrófono e iniciar/detener), pensada
 * para manejar la emisión con la pantalla bloqueada. Con la emisión en marcha es la del
 * servicio en primer plano; sin ella, la pone la app mientras está abierta.
 *
 * Los botones van en una vista propia porque Android solo enseña tres acciones normales.
 */
object ControlsNotification {

    const val LIVE_ID = 42
    private const val IDLE_ID = 43
    private const val CHANNEL_ID = "quickstream_live"

    val selection = MutableStateFlow(StartSelection())

    /** true mientras la pantalla de la app exista (aunque no esté a la vista). */
    @Volatile var appOpen = false

    /**
     * Va en la orden "abre la app y empieza a emitir". MainActivity es pública (es la del
     * lanzador): sin esto, otra app podría encender la cámara abriéndola con esa orden.
     */
    val startToken: String = java.util.UUID.randomUUID().toString()

    fun showIdle(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java).notify(IDLE_ID, build(context))
        } catch (e: Exception) { /* sin notificación, la app sigue igual */ }
    }

    fun cancelIdle(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(IDLE_ID)
    }

    fun build(context: Context): Notification {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Transmisión en directo", NotificationManager.IMPORTANCE_LOW).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        val state = BroadcastEngine.stateFlow.value
        val running = state.isRunning
        val source = if (running) state.activeSource else selection.value.source
        val mic = if (running) state.micEnabled else selection.value.micEnabled

        val title = if (running) "QuickStream está en directo" else "QuickStream"
        // El enlace no se enseña: esto se ve con el móvil bloqueado.
        val text = when {
            !running -> "Listo para emitir"
            !state.isLive -> state.statusText
            state.viewerCount == 1 -> "1 persona viendo"
            else -> "${state.viewerCount} personas viendo"
        }

        fun views(layout: Int) = RemoteViews(context.packageName, layout).apply {
            setTextViewText(R.id.ntfText, if (running) "🔴 $text" else text)
            paint(context, R.id.ntfFront, source == VideoSource.FRONT_CAMERA)
            paint(context, R.id.ntfBack, source == VideoSource.BACK_CAMERA)
            paint(context, R.id.ntfScreen, source == VideoSource.SCREEN)
            paint(context, R.id.ntfMic, mic)
            paint(context, R.id.ntfStart, running)
            setTextViewText(R.id.ntfStart, context.getString(
                if (running) R.string.ntf_stop else R.string.ntf_start
            ))
            setOnClickPendingIntent(R.id.ntfFront, sourceIntent(context, VideoSource.FRONT_CAMERA, source, running))
            setOnClickPendingIntent(R.id.ntfBack, sourceIntent(context, VideoSource.BACK_CAMERA, source, running))
            setOnClickPendingIntent(R.id.ntfScreen, screenIntent(context, source, running))
            setOnClickPendingIntent(R.id.ntfMic, receiverIntent(context, ControlsReceiver.ACTION_MIC, null, 12))
            setOnClickPendingIntent(R.id.ntfStart, if (running) stopIntent(context) else startIntent(context, source))
        }
        val compact = views(R.layout.notification_controls_small)
        val full = views(R.layout.notification_controls)

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(compact)
            .setCustomBigContentView(full)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setColor(0xFF6D3FE0.toInt())
            .setContentIntent(openIntent(context))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setGroup(CHANNEL_ID) // grupo propio: que Android no la junte con la otra y esconda los botones
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
    }

    /** Encendido = amarillo, apagado = morado, como en la app. */
    private fun RemoteViews.paint(context: Context, id: Int, on: Boolean) {
        setInt(id, "setBackgroundResource", if (on) R.drawable.bg_ntf_on else R.drawable.bg_ntf_off)
        setTextColor(id, ContextCompat.getColor(context, if (on) R.color.state_on_text else R.color.state_off_text))
    }

    private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun service(context: Context, action: String) =
        Intent(context, BroadcastService::class.java).setAction(action)

    private fun openActivity(context: Context) = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun openIntent(context: Context) =
        PendingIntent.getActivity(context, 0, openActivity(context), FLAGS)

    private fun stopIntent(context: Context) =
        PendingIntent.getService(context, 0, service(context, BroadcastService.ACTION_STOP), FLAGS)

    /**
     * Arranca el servicio directamente: al venir de un toque en la notificación, Android
     * deja abrir cámara y micrófono aunque la app no esté a la vista. Si falta un permiso
     * o hay que pedir el de capturar la pantalla, hace falta abrir la app.
     */
    private fun startIntent(context: Context, source: VideoSource): PendingIntent {
        val granted = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (granted && source != VideoSource.SCREEN) {
            return PendingIntent.getForegroundService(
                context, 10, service(context, BroadcastService.ACTION_START_SAVED), FLAGS
            )
        }
        return PendingIntent.getActivity(
            context, 11, openActivity(context).putExtra(MainActivity.EXTRA_START_TOKEN, startToken), FLAGS
        )
    }

    /** Tocar la cámara que ya está encendida la apaga, como en la app. */
    private fun sourceIntent(context: Context, target: VideoSource, current: VideoSource, running: Boolean): PendingIntent {
        val code = 20 + target.ordinal
        val next = if (target == current) VideoSource.NONE else target
        if (!running) return receiverIntent(context, ControlsReceiver.ACTION_SOURCE, next, code)
        return PendingIntent.getForegroundService(
            context, code,
            service(context, BroadcastService.ACTION_SWITCH_SOURCE).putExtra(BroadcastService.EXTRA_SOURCE, next.name),
            FLAGS
        )
    }

    /**
     * Compartir toda la pantalla. Android obliga a pedir permiso cada vez, y eso solo se
     * puede hacer desde la app: se abre, lo pide y se aparta. Encendida, se apaga sin abrirla.
     */
    private fun screenIntent(context: Context, current: VideoSource, running: Boolean): PendingIntent {
        if (current == VideoSource.SCREEN) return sourceIntent(context, VideoSource.SCREEN, current, running)
        return PendingIntent.getActivity(
            context, 13,
            openActivity(context).putExtra(MainActivity.EXTRA_START_TOKEN, startToken)
                .putExtra(MainActivity.EXTRA_SHARE_SCREEN, true),
            FLAGS
        )
    }

    private fun receiverIntent(context: Context, action: String, source: VideoSource?, code: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, code,
            Intent(context, ControlsReceiver::class.java).setAction(action)
                .putExtra(BroadcastService.EXTRA_SOURCE, source?.name),
            FLAGS
        )
}

/** Botones de la notificación que no necesitan el servicio: micrófono y elegir cámara antes de empezar. */
class ControlsReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_MIC = "com.quickstream.app.action.NTF_MIC"
        const val ACTION_SOURCE = "com.quickstream.app.action.NTF_SOURCE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val running = BroadcastEngine.stateFlow.value.isRunning
        val sel = ControlsNotification.selection
        when (intent.action) {
            ACTION_MIC ->
                if (running) BroadcastEngine.setMicEnabled(!BroadcastEngine.stateFlow.value.micEnabled)
                else sel.value = sel.value.copy(micEnabled = !sel.value.micEnabled)
            ACTION_SOURCE -> if (!running) {
                val name = intent.getStringExtra(BroadcastService.EXTRA_SOURCE)
                VideoSource.values().firstOrNull { it.name == name }?.let { sel.value = sel.value.copy(source = it) }
            }
        }
        // Se quedó puesta de una app ya cerrada por el sistema: se retira.
        if (!ControlsNotification.appOpen && !running) ControlsNotification.cancelIdle(context)
    }
}
