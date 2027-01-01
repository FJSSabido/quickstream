package com.quickstream.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.util.concurrent.CopyOnWriteArraySet

class QuickStreamApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ExternalMic.watch(this)
        Safety.init(this)
        SystemBars.watch(this)
    }
}

/**
 * El micro conectado por USB-C (DJI, Rode, una tarjeta de sonido…). Muchos móviles siguen
 * grabando con el suyo aunque haya uno conectado, así que se elige a mano: todo lo que abre el
 * micro (emisión, llamadas, podcast y audios) se apunta aquí con [follow] y cambia en el momento
 * al conectarlo y al quitarlo.
 */
object ExternalMic {
    private const val TAG = "ExternalMic"
    private val followers = CopyOnWriteArraySet<(AudioDeviceInfo?) -> Unit>()

    /** Null: el micro que elija Android (el del móvil, o el de unos auriculares). */
    @Volatile var current: AudioDeviceInfo? = null
        private set

    fun watch(context: Context) {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        fun update() {
            val mic = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { isUsb(it.type) }.maxByOrNull { it.id } // el último que se ha conectado
            val before = current
            if (mic?.id == before?.id) return
            current = mic
            Log.i(TAG, if (mic == null) "Micro del móvil" else
                "Micro externo: ${mic.productName} (tipo ${mic.type}, canales ${mic.channelCounts.toList()}, Hz ${mic.sampleRates.toList()})")
            followers.forEach { tell(it, mic) }
            if (followers.isNotEmpty() || onScreen()) {
                val text = if (mic == null) "🎙️ Micro externo desconectado: se usa el del móvil"
                    else "🎙️ Micro externo conectado: ${mic.productName}"
                Toast.makeText(context, text, Toast.LENGTH_LONG).show()
            }
        }
        update()
        // Android avisa también, nada más registrarse, de lo que ya estaba conectado.
        manager.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = update()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = update()
        }, Handler(Looper.getMainLooper()))
    }

    /** Llama a [use] ahora, con el micro que toca, y cada vez que cambie. */
    fun follow(use: (AudioDeviceInfo?) -> Unit) {
        followers += use
        tell(use, current)
    }

    fun unfollow(use: (AudioDeviceInfo?) -> Unit) { followers -= use }

    private fun tell(use: (AudioDeviceInfo?) -> Unit, mic: AudioDeviceInfo?) {
        try { use(mic) } catch (e: Exception) { Log.w(TAG, "No se pudo cambiar de micro", e) }
    }

    private fun isUsb(type: Int) = type == AudioDeviceInfo.TYPE_USB_DEVICE ||
        type == AudioDeviceInfo.TYPE_USB_HEADSET || type == AudioDeviceInfo.TYPE_USB_ACCESSORY

    private fun onScreen() = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }
        .importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
}
