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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Un invitado comparte su pantalla: Android exige un servicio a la vista para capturarla, y sin
 * él se quedaría sin micro al pasar a la app que quiere enseñar. Quien emite no lo necesita: ya
 * tiene [BroadcastService].
 */
class CallScreenService : Service() {
    companion object {
        private const val CHANNEL = "quickstream_pantalla_llamada"
        private const val NOTIF_ID = 4713
        private const val ACTION_STOP = "com.quickstream.app.action.CALL_SCREEN_STOP"
        private const val EXTRA_DATA = "data"

        /** [data]: el permiso que acaba de dar la persona. Vale para una sola vez. */
        fun start(context: Context, data: Intent) = ContextCompat.startForegroundService(
            context, Intent(context, CallScreenService::class.java).putExtra(EXTRA_DATA, data))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { GuestCall.stopScreen(); if (!started) stopSelf(); return START_NOT_STICKY }
        try {
            if (Build.VERSION.SDK_INT >= 30) startForeground(NOTIF_ID, notification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(NOTIF_ID, notification())
        } catch (e: Exception) {
            Log.w("CallScreenService", "No se puede compartir la pantalla", e)
            GuestCall.notice("Android no deja compartir la pantalla ahora mismo")
            stopSelf()
            return START_NOT_STICKY
        }
        @Suppress("DEPRECATION") val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        GuestCall.startScreen(data) { ok -> if (!ok) stopSelf() }
        if (!started) {
            started = true
            scope.launch {
                var seen = false
                GuestCall.state.collect { s ->
                    if (s.screen) seen = true
                    if ((seen && !s.screen) || GuestCall.currentRoom == null) stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Compartir pantalla en una llamada", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 41, Intent(this, CallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 42, Intent(this, CallScreenService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setColor(0xFF6D3FE0.toInt())
            .setContentTitle("🖥️ Estás compartiendo tu pantalla")
            .setContentText("Toca para volver a la llamada")
            .setContentIntent(open)
            .addAction(0, "Dejar de compartir", stop)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        if (started) GuestCall.stopScreen()
        super.onDestroy()
    }
}
