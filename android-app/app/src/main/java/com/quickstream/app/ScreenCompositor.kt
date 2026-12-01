package com.quickstream.app

import android.content.Context
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.CapturerObserver
import org.webrtc.EglBase
import org.webrtc.GlRectDrawer
import org.webrtc.GlShader
import org.webrtc.GlTextureFrameBuffer
import org.webrtc.GlUtil
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoFrameDrawer
import kotlin.math.roundToInt

private const val TAG = "ScreenCompositor"

/** Cámara que se superpone a la pantalla, en un círculo arriba a la derecha. */
enum class OverlayCamera { NONE, FRONT, BACK }

/**
 * Mezcla la captura de pantalla con la cámara en un círculo arriba a la derecha
 * (como hacen los streamers con la webcam encima del juego) y entrega el
 * resultado como una sola imagen a WebRTC, igual que si fuera una cámara más.
 *
 * Cómo funciona:
 *  - La pantalla llega por su propio SurfaceTextureHelper. Sin cámara encima se
 *    copia tal cual a la salida; con cámara se guarda en un lienzo (textura) para
 *    poder repintarlo cuando cambia solo la cámara (la pantalla no manda imagen
 *    nueva si no se mueve nada, y el círculo se quedaría congelado).
 *  - Cada fotograma de la cámara se recorta en cuadrado en otro lienzo pequeño.
 *  - La mezcla se pinta en la superficie de un tercer SurfaceTextureHelper, que es
 *    quien entrega los fotogramas a WebRTC con todo su ciclo de vida resuelto.
 *
 * La cámara encima se puede poner, cambiar o quitar en pleno directo sin tocar la
 * captura de pantalla (Android no deja reutilizar el permiso de pantalla: pararla
 * obligaría a pedirlo otra vez).
 */
class ScreenCompositor(
    private val context: Context,
    private val rootEgl: EglBase.Context,
    private val output: CapturerObserver
) {
    companion object {
        private const val FPS = 30
        private const val MIN_FRAME_NS = 1_000_000_000L / FPS - 4_000_000L
        /** Diámetro del círculo respecto al lado corto de la imagen. */
        private const val CIRCLE_FRACTION = 0.46f
        private const val MARGIN_FRACTION = 0.035f
        private const val CAM_SIZE = 480 // lado del recorte cuadrado de la cámara

        private const val VS = """
            attribute vec4 in_pos;
            attribute vec4 in_tc;
            varying vec2 tc;
            void main() { gl_Position = in_pos; tc = in_tc.xy; }
        """
        // Círculo con borde suave (antialias) y un aro blanco fino.
        private const val FS = """
            precision mediump float;
            varying vec2 tc;
            uniform sampler2D tex;
            uniform float edge;
            uniform float ring;
            void main() {
                float d = distance(tc, vec2(0.5));
                float alpha = 1.0 - smoothstep(0.5 - edge, 0.5, d);
                float border = smoothstep(0.5 - ring - edge, 0.5 - ring, d);
                vec3 color = mix(texture2D(tex, tc).rgb, vec3(1.0), border);
                gl_FragColor = vec4(color, alpha);
            }
        """
    }

    private val thread = HandlerThread("ScreenCompositor").apply { start() }
    private val handler = Handler(thread.looper)

    // Todo lo de GL vive en el hilo de [handler].
    private var egl: EglBase? = null
    private var outHelper: SurfaceTextureHelper? = null
    private var outSurface: Surface? = null
    private var drawer: GlRectDrawer? = null
    private var frameDrawer: VideoFrameDrawer? = null
    private var circleShader: GlShader? = null
    private var screenFbo: GlTextureFrameBuffer? = null
    private var camFbo: GlTextureFrameBuffer? = null
    private val identity = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }

    private var width = 0
    private var height = 0
    private var hasScreen = false
    private var hasCam = false
    private var lastOutNs = 0L
    private var composePending = false
    private var released = false

    // Entrada de pantalla: se le da a ScreenCapturerAndroid como su "observer".
    val screenHelper: SurfaceTextureHelper = SurfaceTextureHelper.create("ScreenInput", rootEgl)

    val screenObserver = object : CapturerObserver {
        override fun onCapturerStarted(success: Boolean) = output.onCapturerStarted(success)
        override fun onCapturerStopped() = output.onCapturerStopped()
        override fun onFrameCaptured(frame: VideoFrame) {
            frame.retain()
            if (!handler.post { try { onScreenFrame(frame) } finally { frame.release() } }) frame.release()
        }
    }

    // --- Cámara encima ---
    @Volatile var overlay = OverlayCamera.NONE
        private set
    private var camCapturer: VideoCapturer? = null
    private var camHelper: SurfaceTextureHelper? = null
    @Volatile private var camBusy = false

    private val camObserver = object : CapturerObserver {
        override fun onCapturerStarted(success: Boolean) {
            if (!success) Log.w(TAG, "La cámara de la burbuja no arrancó")
        }
        override fun onCapturerStopped() {}
        // Primero pasa por el corrector de giro (igual que la cámara normal): así la
        // cara sale derecha aunque el móvil esté girado y la pantalla siga en vertical.
        override fun onFrameCaptured(frame: VideoFrame) {
            val fixer = camFixer
            if (fixer != null) fixer.onFrameCaptured(frame) else onCamFrameCaptured(frame)
        }
    }

    /** Corrige el giro de la cámara del círculo según cómo está girado el móvil de verdad. */
    @Volatile private var camFixer: CameraOrientationFixer? = null

    private val camSink = org.webrtc.VideoSink { frame -> onCamFrameCaptured(frame) }

    private fun onCamFrameCaptured(frame: VideoFrame) {
        if (camBusy) return
        camBusy = true
        frame.retain()
        val ok = handler.post {
            try { onCamFrame(frame) } finally { frame.release(); camBusy = false }
        }
        if (!ok) { frame.release(); camBusy = false }
    }

    private val camEvents = object : CameraVideoCapturer.CameraEventsHandler {
        override fun onCameraError(errorDescription: String?) { Log.w(TAG, "Error de cámara: $errorDescription") }
        override fun onCameraDisconnected() { Log.w(TAG, "Cámara desconectada") }
        override fun onCameraFreezed(errorDescription: String?) { Log.w(TAG, "Cámara congelada: $errorDescription") }
        override fun onCameraOpening(cameraName: String?) {}
        override fun onFirstFrameAvailable() {}
        override fun onCameraClosed() {}
    }

    /** Prepara la salida con el tamaño de la pantalla. */
    fun start(w: Int, h: Int) {
        runSync {
            val e = EglBase.create(rootEgl, EglBase.CONFIG_PLAIN)
            egl = e
            val helper = SurfaceTextureHelper.create("ScreenOutput", rootEgl)
            outHelper = helper
            helper.startListening { frame -> output.onFrameCaptured(frame) }
            drawer = GlRectDrawer()
            frameDrawer = VideoFrameDrawer()
            resizeInternal(w, h)
        }
    }

    /** La pantalla ha girado: la salida pasa a tener el tamaño nuevo. */
    fun resize(w: Int, h: Int) = runSync { resizeInternal(w, h) }

    private fun resizeInternal(w: Int, h: Int) {
        val e = egl ?: return
        val helper = outHelper ?: return
        if (w == width && h == height && outSurface != null) return
        width = w
        height = h
        helper.setTextureSize(w, h)
        if (e.hasSurface()) e.releaseSurface()
        outSurface?.release()
        val s = Surface(helper.surfaceTexture)
        outSurface = s
        e.createSurface(s)
        e.makeCurrent()
        screenFbo?.release()
        screenFbo = null
        hasScreen = false
    }

    /** Pone, cambia o quita la cámara del círculo. Se puede llamar en pleno directo. */
    fun setOverlay(camera: OverlayCamera) {
        if (camera == overlay) return
        stopCamera()
        overlay = camera
        if (camera == OverlayCamera.NONE) {
            handler.post { hasCam = false; composeNow(System.nanoTime()) }
            return
        }
        try {
            val enumerator = Camera2Enumerator(context)
            val name = enumerator.deviceNames.firstOrNull {
                if (camera == OverlayCamera.FRONT) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it)
            } ?: throw IllegalStateException("No hay cámara ${if (camera == OverlayCamera.FRONT) "frontal" else "trasera"}")
            val helper = SurfaceTextureHelper.create("PipCamera", rootEgl)
            val fixer = CameraOrientationFixer(context, enumerator.isFrontFacing(name))
            fixer.setSink(camSink)
            fixer.start()
            camFixer = fixer
            val cap = enumerator.createCapturer(name, camEvents)
            cap.initialize(helper, context, camObserver)
            cap.startCapture(640, 480, FPS)
            camHelper = helper
            camCapturer = cap
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo abrir la cámara de la burbuja", e)
            stopCamera()
            overlay = OverlayCamera.NONE
            throw e
        }
    }

    private fun stopCamera() {
        val cap = camCapturer
        camCapturer = null
        camFixer?.stop()
        camFixer = null
        try { cap?.stopCapture() } catch (e: Exception) { }
        cap?.dispose()
        camHelper?.dispose()
        camHelper = null
        camBusy = false
    }

    fun release() {
        stopCamera()
        overlay = OverlayCamera.NONE
        runSync {
            released = true
            outHelper?.stopListening()
            try { frameDrawer?.release() } catch (e: Exception) { }
            try { drawer?.release() } catch (e: Exception) { }
            try { circleShader?.release() } catch (e: Exception) { }
            try { screenFbo?.release() } catch (e: Exception) { }
            try { camFbo?.release() } catch (e: Exception) { }
            try { egl?.release() } catch (e: Exception) { }
            outSurface?.release()
            frameDrawer = null; drawer = null; circleShader = null; screenFbo = null; camFbo = null
            egl = null; outSurface = null
        }
        outHelper?.dispose()
        outHelper = null
        screenHelper.dispose()
        thread.quitSafely()
    }

    // ------------------------------------------------------------- Dibujo

    private fun onScreenFrame(frame: VideoFrame) {
        if (released || egl == null) return
        val fd = frameDrawer ?: return
        val d = drawer ?: return
        // La pantalla se guarda SIEMPRE en su lienzo, haya burbuja o no: si la
        // pantalla está quieta no manda imagen nueva, y al poner la cámara (o con
        // cada fotograma de la cámara) hace falta la última para pintar debajo.
        val fbo = screenFbo ?: GlTextureFrameBuffer(GLES20.GL_RGBA).also {
            it.setSize(width, height); screenFbo = it
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo.frameBufferId)
        drawFitted(fd, d, frame)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        hasScreen = true
        requestCompose()
    }

    /** Pinta el fotograma de pantalla ocupando la salida (mismo tamaño salvo al girar). */
    private fun drawFitted(fd: VideoFrameDrawer, d: GlRectDrawer, frame: VideoFrame) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val fw = frame.rotatedWidth.toFloat()
        val fh = frame.rotatedHeight.toFloat()
        if (fw <= 0 || fh <= 0) return
        val scale = minOf(width / fw, height / fh)
        val vw = (fw * scale).roundToInt()
        val vh = (fh * scale).roundToInt()
        fd.drawFrame(frame, d, null, (width - vw) / 2, (height - vh) / 2, vw, vh)
    }

    private fun onCamFrame(frame: VideoFrame) {
        if (released || egl == null || overlay == OverlayCamera.NONE) return
        val fd = frameDrawer ?: return
        val d = drawer ?: return
        val fbo = camFbo ?: GlTextureFrameBuffer(GLES20.GL_RGBA).also {
            it.setSize(CAM_SIZE, CAM_SIZE); camFbo = it
        }
        // Recorte cuadrado del centro de la imagen (ya girada), sin deformar.
        val fw = frame.rotatedWidth.toFloat()
        val fh = frame.rotatedHeight.toFloat()
        if (fw <= 0 || fh <= 0) return
        val scale = CAM_SIZE / minOf(fw, fh)
        val vw = (fw * scale).roundToInt()
        val vh = (fh * scale).roundToInt()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo.frameBufferId)
        GLES20.glViewport(0, 0, CAM_SIZE, CAM_SIZE)
        fd.drawFrame(frame, d, null, (CAM_SIZE - vw) / 2, (CAM_SIZE - vh) / 2, vw, vh)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        hasCam = true
        requestCompose()
    }

    /** Mezcla como mucho a 30 fps, venga el cambio de la pantalla o de la cámara. */
    private fun requestCompose() {
        if (composePending) return
        val wait = (MIN_FRAME_NS - (System.nanoTime() - lastOutNs)) / 1_000_000L
        if (wait <= 0) {
            composeNow(System.nanoTime())
        } else {
            composePending = true
            handler.postDelayed({ composePending = false; composeNow(System.nanoTime()) }, wait)
        }
    }

    private fun composeNow(ts: Long) {
        if (released || egl == null) return
        val d = drawer ?: return
        val screen = screenFbo
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (hasScreen && screen != null) {
            d.drawRgb(screen.textureId, identity, width, height, 0, 0, width, height)
        } else if (overlay == OverlayCamera.NONE) {
            return // sin lienzo de pantalla y sin burbuja: se espera al siguiente fotograma de pantalla
        }
        val cam = camFbo
        if (overlay != OverlayCamera.NONE && hasCam && cam != null) drawCircle(cam.textureId)
        swap(ts)
    }

    private fun drawCircle(texture: Int) {
        val shader = circleShader ?: GlShader(VS, FS).also { circleShader = it }
        val short = minOf(width, height)
        val size = (short * CIRCLE_FRACTION).roundToInt()
        val margin = (short * MARGIN_FRACTION).roundToInt()
        // Arriba a la derecha (en GL el origen está abajo a la izquierda).
        val x = width - margin - size
        val y = height - margin - size
        GLES20.glViewport(x, y, size, size)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ZERO, GLES20.GL_ONE)
        shader.useProgram()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glUniform1i(shader.getUniformLocation("tex"), 0)
        GLES20.glUniform1f(shader.getUniformLocation("edge"), 1.5f / size)
        GLES20.glUniform1f(shader.getUniformLocation("ring"), maxOf(2f, size * 0.018f) / size)
        shader.setVertexAttribArray("in_pos", 2, QUAD)
        shader.setVertexAttribArray("in_tc", 2, QUAD_TC)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glViewport(0, 0, width, height)
    }

    private fun swap(ts: Long) {
        val e = egl ?: return
        try {
            e.swapBuffers(ts)
            lastOutNs = System.nanoTime()
        } catch (ex: Exception) {
            Log.w(TAG, "No se pudo entregar la imagen mezclada", ex)
        }
    }

    private fun runSync(block: () -> Unit) {
        if (Thread.currentThread() === thread) { block(); return }
        val latch = java.util.concurrent.CountDownLatch(1)
        var error: Throwable? = null
        if (!handler.post { try { block() } catch (t: Throwable) { error = t } finally { latch.countDown() } }) return
        latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        error?.let { throw it }
    }

    private val QUAD = GlUtil.createFloatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val QUAD_TC = GlUtil.createFloatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
}
