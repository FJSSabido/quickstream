package com.quickstream.app

import android.os.Handler
import android.os.HandlerThread
import livekit.org.webrtc.VideoFrame
import livekit.org.webrtc.VideoProcessor
import livekit.org.webrtc.VideoSink
import java.util.concurrent.CopyOnWriteArraySet

/**
 * La cámara en una llamada, con la imagen retenida lo mismo que tarda la voz.
 *
 * En modo llamada, el micro del móvil entrega la voz bastante después de decirla (limpia el eco
 * y el ruido por el camino) y la cámara es casi inmediata: sin esto, los demás veían moverse los
 * labios antes de oír. Se retiene aquí, en quien envía, para que llegue a la vez a todos: a la
 * app, a los invitados del navegador y a quien mira el directo.
 *
 * Tu propio recuadro ([addPreview]) recibe la imagen sin esperar.
 */
class CallCamera : VideoProcessor {
    companion object {
        /** Medido de extremo a extremo con destellos y pitidos a la vez. */
        const val VOICE_DELAY_MS = 340L
        private val handler by lazy { Handler(HandlerThread("camara-llamada").apply { start() }.looper) }
        /** Si el móvil no da abasto, mejor perder imágenes que quedarse sin memoria. */
        private const val MAX_HELD = 24
    }

    private val lock = Any()
    private var sink: VideoSink? = null
    private var held = 0
    private val previews = CopyOnWriteArraySet<VideoSink>()

    fun addPreview(s: VideoSink) { previews += s }
    fun removePreview(s: VideoSink) { previews -= s }

    override fun setSink(s: VideoSink?) = synchronized(lock) { sink = s }
    override fun onCapturerStarted(success: Boolean) {}
    override fun onCapturerStopped() {}

    override fun onFrameCaptured(frame: VideoFrame) {
        previews.forEach { it.onFrame(frame) }
        synchronized(lock) { if (sink == null || held >= MAX_HELD) return; held++ }
        // La cámara reutiliza su textura en cada imagen: para guardarla hay que copiarla.
        val copy = try { frame.buffer.toI420() } catch (e: Exception) { null }
        if (copy == null) { synchronized(lock) { held-- }; return }
        val rotation = frame.rotation
        // Con la hora corrida también: si no, quien recibe desharía la espera al casarla con la voz.
        val time = frame.timestampNs + VOICE_DELAY_MS * 1_000_000
        handler.postDelayed({
            val late = VideoFrame(copy, rotation, time)
            synchronized(lock) { held--; sink?.onFrame(late) }
            late.release()
        }, VOICE_DELAY_MS)
    }
}
