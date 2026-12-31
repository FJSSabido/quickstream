package com.quickstream.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.util.Log
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * Captura de pantalla equivalente a ScreenCapturerAndroid de WebRTC, pero que al
 * girar el móvil REDIMENSIONA la pantalla virtual en vez de crear otra.
 *
 * Desde Android 14, cada permiso de captura (MediaProjection) solo deja crear UNA
 * pantalla virtual. La versión de WebRTC la destruía y creaba de nuevo al cambiar
 * de tamaño: en Android 14+ eso falla, así que al girar el móvil la emisión seguía
 * con el marco vertical y la imagen apaisada encogida dentro. [VirtualDisplay.resize]
 * cambia el tamaño de la misma pantalla virtual, que sí está permitido.
 */
class ResizableScreenCapturer(
    private val permissionData: Intent,
    private val projectionCallback: MediaProjection.Callback
) : VideoCapturer, VideoSink {

    companion object {
        private const val TAG = "ScreenCapturer"
        private const val DPI = 400
        private const val FLAGS = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
    }

    private var helper: SurfaceTextureHelper? = null
    private var observer: CapturerObserver? = null
    private var manager: MediaProjectionManager? = null
    /** El permiso en uso; también sirve para copiar el sonido del móvil (ver DeviceAudio). */
    var projection: MediaProjection? = null
        private set
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var disposed = false

    @Synchronized
    override fun initialize(helper: SurfaceTextureHelper, context: Context, observer: CapturerObserver) {
        check(!disposed) { "Captura ya liberada" }
        this.helper = helper
        this.observer = observer
        manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    @Synchronized
    override fun startCapture(width: Int, height: Int, framerate: Int) {
        check(!disposed) { "Captura ya liberada" }
        val h = helper ?: throw IllegalStateException("Sin inicializar")
        this.width = width
        this.height = height
        val p = manager!!.getMediaProjection(Activity.RESULT_OK, permissionData)
            ?: throw IllegalStateException("No se pudo usar el permiso de captura de pantalla")
        projection = p
        // Android 14+ exige registrar el aviso de parada ANTES de crear la pantalla virtual.
        p.registerCallback(projectionCallback, h.handler)
        h.setTextureSize(width, height)
        val s = Surface(h.surfaceTexture)
        surface = s
        display = p.createVirtualDisplay("QuickStream_Pantalla", width, height, DPI, FLAGS, s, null, null)
        observer?.onCapturerStarted(true)
        h.startListening(this)
    }

    /** Cambia el tamaño (al girar el móvil) sin crear otra pantalla virtual. */
    @Synchronized
    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        if (disposed) return
        val h = helper ?: return
        val d = display ?: return
        this.width = width
        this.height = height
        h.setTextureSize(width, height)
        d.resize(width, height, DPI)
        Log.i(TAG, "Pantalla girada: captura a ${width}x$height")
    }

    @Synchronized
    override fun stopCapture() {
        val h = helper ?: return
        val p = projection
        val d = display
        projection = null
        display = null
        // Como en WebRTC: se para en el hilo de la captura, esperando a que termine.
        org.webrtc.ThreadUtils.invokeAtFrontUninterruptibly(h.handler, Runnable {
            h.stopListening()
            observer?.onCapturerStopped()
            d?.release()
            surface?.release()
            surface = null
            p?.unregisterCallback(projectionCallback)
            p?.stop()
        })
    }

    @Synchronized
    override fun dispose() {
        disposed = true
    }

    override fun isScreencast(): Boolean = true

    override fun onFrame(frame: VideoFrame) {
        observer?.onFrameCaptured(frame)
    }
}
