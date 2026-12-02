package com.quickstream.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import org.webrtc.EglBase
import org.webrtc.GlRectDrawer
import org.webrtc.GlTextureFrameBuffer
import org.webrtc.VideoFrame
import org.webrtc.VideoFrameDrawer
import org.webrtc.VideoSink
import kotlin.math.roundToInt

private const val TAG = "RestreamEncoder"

/**
 * Comprime UNA vez lo que se está emitiendo (H.264 + AAC) para mandarlo a YouTube,
 * Twitch… por RTMP. No abre la cámara ni el micrófono por su cuenta (ya los tiene
 * WebRTC): recibe los mismos fotogramas que ven los espectadores (es un VideoSink
 * más de la pista de vídeo) y las muestras del micrófono que capta WebRTC.
 *
 * - Vídeo: cada fotograma se pinta (con su giro ya aplicado) en un lienzo fijo de
 *   1280x720, encajado sin deformar, y un reloj a 30 fps lo manda al codificador
 *   por hardware. Si se emite sin imagen, se manda la misma pantalla de «Emisión solo
 *   con sonido» que ven los espectadores del enlace ([AudioOnlyScreen]).
 * - Audio: AAC estéreo. Si el micrófono está apagado o no llegan muestras, se manda
 *   silencio: YouTube y Twitch cortan el directo si les falta una de las dos pistas.
 */
class RestreamEncoder(
    private val sharedEglContext: EglBase.Context,
    private val output: Output
) : VideoSink {

    interface Output {
        fun onStreamInfo(info: RtmpPublisher.StreamInfo)
        /** El codificador de vídeo se ha reiniciado: hay cabecera H.264 nueva. */
        fun onVideoConfig(avcConfig: ByteArray)
        fun onVideo(timestampMs: Int, data: ByteArray, keyFrame: Boolean)
        fun onAudio(timestampMs: Int, data: ByteArray)
    }

    companion object {
        const val FPS = 30
        /** Bitrate de partida; baja solo si la red no da abasto (ver [setVideoBitrate]). */
        const val VIDEO_BITRATE = 3_000_000
        const val AUDIO_BITRATE = 128_000
        const val SAMPLE_RATE = 48000
        // Lienzo SIEMPRE horizontal, 720p (lo que usan YouTube y Twitch en sus
        // reproductores): con el móvil apaisado la imagen lo llena entero; en vertical
        // se ve con franjas a los lados, igual que en OBS. Si el lienzo siguiera al
        // móvil, al girarlo la imagen quedaría diminuta dentro del marco anterior
        // (las plataformas no admiten cambiar de resolución a mitad de directo).
        const val WIDTH = 1280
        const val HEIGHT = 720
        private const val FRAME_PERIOD_NS = 1_000_000_000L / FPS
    }

    /** Micrófono apagado en la app: se manda silencio en su lugar. */
    @Volatile var micMuted = false

    /** false = se emite sin imagen: se manda la pantalla de «solo sonido». */
    @Volatile var hasVideo = true

    private val startNs = System.nanoTime()
    @Volatile private var running = false

    // --- Vídeo ---
    // Cada fotograma de la cámara se pinta en un lienzo propio (una textura) y un
    // reloj a 30 fps exactos manda ese lienzo al codificador. Así el vídeo sale
    // siempre a ritmo constante, como en OBS: aunque la cámara dé un tirón, se esté
    // cambiando de fuente o no haya imagen, la plataforma recibe 30 fotogramas por
    // segundo con marcas de tiempo regulares, sin saltos ni parones.
    private val videoThread = HandlerThread("RestreamVideo", android.os.Process.THREAD_PRIORITY_DISPLAY)
    private lateinit var videoHandler: Handler
    private var videoCodec: MediaCodec? = null
    private var egl: EglBase? = null
    private var canvas: GlTextureFrameBuffer? = null
    private var glDrawer: GlRectDrawer? = null
    private var audioOnly: AudioOnlyScreen? = null
    private var frameDrawer: VideoFrameDrawer? = null
    private val identity = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
    @Volatile private var drawPending = false
    @Volatile private var lastFrameNs = 0L
    private var canvasBlack = true
    private var videoDrainThread: Thread? = null
    @Volatile private var avcConfig: ByteArray? = null
    private var lastKeyRequestMs = 0L
    private var nextTickNs = 0L
    @Volatile private var currentBitrate = VIDEO_BITRATE

    // Vigilancia: algunos codificadores por hardware se quedan "atascados" tras
    // muchos cambios (no devuelven nada aunque se les siga dando imagen). Si pasan
    // 3 s sin salida, se reinicia el codificador sin cortar la conexión.
    @Volatile private var lastOutputNs = 0L
    private var framesIn = 0
    @Volatile private var framesOut = 0
    private var camFrames = 0
    private var lastStatsNs = 0L
    private var restarts = 0

    // --- Audio ---
    private val audioLock = Any()
    private var audioCodec: MediaCodec? = null
    private var aacConfig: ByteArray? = null
    private var lastAudioPtsUs = -1L
    @Volatile private var lastRealAudioMs = 0L
    private var silenceThread: Thread? = null
    private var infoSent = false

    fun start() {
        running = true
        videoThread.start()
        videoHandler = Handler(videoThread.looper)
        videoHandler.post {
            try {
                setupGl()
                startVideoCodec()
                nextTickNs = System.nanoTime()
                lastStatsNs = nextTickNs
                videoHandler.post(ticker)
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo preparar el vídeo", e)
            }
        }
        synchronized(audioLock) { configureAudio() }
        silenceThread = Thread({ silenceLoop() }, "RestreamSilence").apply { start() }
    }

    fun stop() {
        if (!running) return
        running = false
        silenceThread?.interrupt()
        silenceThread = null
        val done = java.util.concurrent.CountDownLatch(1)
        videoHandler.post {
            videoHandler.removeCallbacksAndMessages(null)
            stopVideoCodec()
            try { frameDrawer?.release() } catch (e: Exception) { }
            try { audioOnly?.release() } catch (e: Exception) { }
            try { glDrawer?.release() } catch (e: Exception) { }
            try { canvas?.release() } catch (e: Exception) { }
            try { egl?.release() } catch (e: Exception) { }
            audioOnly = null; frameDrawer = null; glDrawer = null; canvas = null; egl = null
            done.countDown()
        }
        done.await(2, java.util.concurrent.TimeUnit.SECONDS)
        videoThread.quitSafely()
        synchronized(audioLock) {
            try { audioCodec?.stop() } catch (e: Exception) { }
            try { audioCodec?.release() } catch (e: Exception) { }
            audioCodec = null
        }
    }

    /** Pide un fotograma clave (para que quien se acaba de conectar empiece a ver ya). */
    fun requestKeyFrame() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyRequestMs < 1000) return
        lastKeyRequestMs = now
        try {
            videoCodec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: Exception) { /* el siguiente llegará solo en 2 s como mucho */ }
    }

    val videoBitrate: Int get() = currentBitrate

    /** Cambia el bitrate de vídeo en caliente (control de congestión, ver Restreamer). */
    fun setVideoBitrate(bps: Int) {
        if (bps == currentBitrate) return
        currentBitrate = bps
        try {
            videoCodec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
        } catch (e: Exception) { }
    }

    // ---------------------------------------------------------------- Vídeo

    override fun onFrame(frame: VideoFrame) {
        // Si el hilo de vídeo aún está con el fotograma anterior, este se salta: la
        // cámara no debe esperar nunca por el reenvío.
        if (!running || drawPending || !hasVideo) return
        drawPending = true
        frame.retain()
        val posted = videoHandler.post {
            try {
                drawToCanvas(frame)
            } finally {
                frame.release()
                drawPending = false
            }
        }
        if (!posted) { frame.release(); drawPending = false }
    }

    private fun setupGl() {
        val e = EglBase.create(sharedEglContext, EglBase.CONFIG_RECORDABLE)
        egl = e
        // Superficie provisional para poder preparar el lienzo antes del codificador.
        e.createPbufferSurface(1, 1)
        e.makeCurrent()
        canvas = GlTextureFrameBuffer(GLES20.GL_RGBA).also { it.setSize(WIDTH, HEIGHT) }
        glDrawer = GlRectDrawer()
        frameDrawer = VideoFrameDrawer()
        clearCanvas()
    }

    private fun clearCanvas() {
        val c = canvas ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, c.frameBufferId)
        GLES20.glViewport(0, 0, WIDTH, HEIGHT)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        canvasBlack = true
    }

    /** Pinta la pantalla de «solo sonido» en el lienzo. */
    private fun drawAudioOnly(now: Long) {
        val c = canvas ?: return
        val gl = glDrawer ?: return
        try {
            val screen = audioOnly ?: AudioOnlyScreen(WIDTH, HEIGHT).also { audioOnly = it }
            screen.update(micMuted, (now - startNs) / 1_000_000L)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, c.frameBufferId)
            screen.draw(gl)
            // Al volver la imagen, esta pantalla aguanta hasta el primer fotograma.
            lastFrameNs = now
            canvasBlack = false
        } catch (ex: Exception) {
            Log.w(TAG, "No se pudo pintar la pantalla de solo sonido", ex)
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }
    }

    /** Pinta el fotograma (girado y encajado sin deformar) en el lienzo. */
    private fun drawToCanvas(frame: VideoFrame) {
        val c = canvas ?: return
        val drawer = frameDrawer ?: return
        val gl = glDrawer ?: return
        if (!hasVideo) return // se apagó la imagen mientras este esperaba su turno
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, c.frameBufferId)
            GLES20.glViewport(0, 0, WIDTH, HEIGHT)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            val fw = frame.rotatedWidth.toFloat()
            val fh = frame.rotatedHeight.toFloat()
            if (fw > 0 && fh > 0) {
                val scale = minOf(WIDTH / fw, HEIGHT / fh)
                val vw = (fw * scale).roundToInt()
                val vh = (fh * scale).roundToInt()
                drawer.drawFrame(frame, gl, null, (WIDTH - vw) / 2, (HEIGHT - vh) / 2, vw, vh)
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            lastFrameNs = System.nanoTime()
            canvasBlack = false
            camFrames++
        } catch (ex: Exception) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            Log.w(TAG, "No se pudo pintar un fotograma", ex)
        }
    }

    /** Reloj a 30 fps: manda el lienzo al codificador. */
    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            val now = System.nanoTime()
            // Imagen apagada: pantalla de «solo sonido». Si está encendida pero no llega
            // desde hace más de 1 s (cambiando de cámara), el lienzo pasa a negro en vez
            // de quedarse con la última imagen congelada.
            if (!hasVideo) drawAudioOnly(now)
            else if (!canvasBlack && now - lastFrameNs > 1_000_000_000L) clearCanvas()
            sendCanvas(now)
            watchdog(now)
            // Siguiente tic a intervalos exactos; si el hilo se ha retrasado mucho, se
            // recoloca en vez de mandar una ráfaga de fotogramas para recuperar.
            nextTickNs += FRAME_PERIOD_NS
            if (nextTickNs < now) nextTickNs = now + FRAME_PERIOD_NS
            val delayMs = maxOf(0L, (nextTickNs - System.nanoTime()) / 1_000_000L)
            videoHandler.postDelayed(this, delayMs)
        }
    }

    private fun sendCanvas(ptsNs: Long) {
        val e = egl ?: return
        val c = canvas ?: return
        val gl = glDrawer ?: return
        if (videoCodec == null || !e.hasSurface()) return
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            gl.drawRgb(c.textureId, identity, WIDTH, HEIGHT, 0, 0, WIDTH, HEIGHT)
            e.swapBuffers(ptsNs)
            framesIn++
        } catch (ex: Exception) {
            Log.w(TAG, "No se pudo enviar el fotograma al codificador", ex)
        }
    }

    private fun watchdog(now: Long) {
        if (now - lastStatsNs >= 10_000_000_000L) {
            Log.i(TAG, "Vídeo: cámara=$camFrames entradas=$framesIn salidas=$framesOut " +
                "bitrate=${currentBitrate / 1000} kbps reinicios=$restarts (últimos 10 s)")
            camFrames = 0; framesIn = 0; framesOut = 0
            lastStatsNs = now
        }
        if (videoCodec != null && now - lastOutputNs > 3_000_000_000L) {
            restarts++
            Log.w(TAG, "El codificador de vídeo no responde: se reinicia (vez $restarts)")
            stopVideoCodec()
            try {
                startVideoCodec()
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo reiniciar el codificador", e)
            }
            lastOutputNs = System.nanoTime() // da 3 s más antes de volver a intentarlo
        }
    }

    private fun startVideoCodec() {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        fun baseFormat(realtime: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, currentBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            // Fotograma clave cada 2 s: lo que piden YouTube y Twitch.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (realtime) {
                // Prioridad de tiempo real: el codificador no acumula fotogramas para
                // comprimir mejor (eso añade retardo).
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            try {
                val caps = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).encoderCapabilities
                if (caps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                }
            } catch (e: Exception) { }
        }
        // De más a menos exigente: perfil High (más nitidez con los mismos bits) con
        // baja latencia; sin perfil; y lo básico. Se queda con la primera que acepte.
        val attempts = mutableListOf<MediaFormat>()
        if (Build.VERSION.SDK_INT >= 29) attempts.add(baseFormat(true).apply {
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
        })
        attempts.add(baseFormat(true))
        attempts.add(baseFormat(false))
        var configured = false
        for (f in attempts) {
            try {
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                configured = true
                break
            } catch (e: Exception) {
                codec.reset()
            }
        }
        if (!configured) {
            codec.release()
            throw IllegalStateException("El codificador de vídeo no acepta ninguna configuración")
        }
        val surface = codec.createInputSurface()
        codec.start()
        val e = egl ?: throw IllegalStateException("Sin contexto gráfico")
        e.releaseSurface()
        e.createSurface(surface)
        e.makeCurrent()
        videoCodec = codec
        lastOutputNs = System.nanoTime()
        Log.i(TAG, "Vídeo para retransmitir: ${WIDTH}x$HEIGHT a $FPS fps, ${currentBitrate / 1000} kbps")
        videoDrainThread = Thread({ drainVideo(codec) }, "RestreamVideoOut").apply { start() }
    }

    /** Solo desde el hilo de vídeo. */
    private fun stopVideoCodec() {
        val codec = videoCodec ?: return
        videoCodec = null // el hilo que vacía la salida termina al ver que ya no es el actual
        try { egl?.releaseSurface() } catch (e: Exception) { }
        try {
            egl?.createPbufferSurface(1, 1)
            egl?.makeCurrent()
        } catch (e: Exception) { }
        videoDrainThread?.join(500)
        videoDrainThread = null
        try { codec.stop() } catch (e: Exception) { }
        try { codec.release() } catch (e: Exception) { }
    }

    private fun drainVideo(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running && videoCodec === codec) {
            val index = try { codec.dequeueOutputBuffer(info, 20_000) } catch (e: Exception) { break }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // Algunos móviles dan el SPS/PPS solo aquí y no como paquete aparte.
                val f = codec.outputFormat
                val sps = f.getByteBuffer("csd-0")?.let { b -> ByteArray(b.remaining()).also { b.get(it) } }
                val pps = f.getByteBuffer("csd-1")?.let { b -> ByteArray(b.remaining()).also { b.get(it) } }
                val s = sps?.let { RtmpPublisher.splitNals(it).firstOrNull() }
                val p = pps?.let { RtmpPublisher.splitNals(it).firstOrNull() }
                if (s != null && p != null) newAvcConfig(RtmpPublisher.avcConfig(s, p))
                continue
            }
            if (index < 0) continue
            try {
                val buf = codec.getOutputBuffer(index) ?: continue
                val data = ByteArray(info.size)
                buf.position(info.offset)
                buf.get(data, 0, info.size)
                lastOutputNs = System.nanoTime()
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    val nals = RtmpPublisher.splitNals(data)
                    val sps = nals.firstOrNull { (it[0].toInt() and 0x1F) == 7 }
                    val pps = nals.firstOrNull { (it[0].toInt() and 0x1F) == 8 }
                    if (sps != null && pps != null) newAvcConfig(RtmpPublisher.avcConfig(sps, pps))
                } else if (info.size > 0) {
                    framesOut++
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    output.onVideo(toMs(info.presentationTimeUs), data, key)
                }
            } finally {
                try { codec.releaseOutputBuffer(index, false) } catch (e: Exception) { }
            }
        }
    }

    @Synchronized
    private fun newAvcConfig(config: ByteArray) {
        val old = avcConfig
        if (old != null && old.contentEquals(config)) return
        avcConfig = config
        if (infoSent) output.onVideoConfig(config) else maybeSendInfo()
    }

    // ---------------------------------------------------------------- Audio

    private fun configureAudio() {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        audioCodec = codec
    }

    /**
     * Muestras del micrófono tal como las capta WebRTC (PCM 16 bits). Se llama desde
     * el hilo de audio de WebRTC cada 10 ms.
     */
    fun onMicSamples(data: ByteArray, sampleRate: Int, channels: Int) {
        if (!running || sampleRate != SAMPLE_RATE) return
        lastRealAudioMs = SystemClock.elapsedRealtime()
        val pcm = if (micMuted) ByteArray(data.size) else data
        val captureNs = System.nanoTime() - samplesToNs(data.size / 2 / channels)
        encodeAudio(if (channels == 1) monoToStereo(pcm) else pcm, captureNs)
    }

    /** Mientras no lleguen muestras reales, se manda silencio al mismo ritmo. */
    private fun silenceLoop() {
        val chunkSamples = SAMPLE_RATE / 50 // 20 ms
        val silence = ByteArray(chunkSamples * 2 * 2)
        var next = System.nanoTime()
        try {
            while (running) {
                next += 20_000_000L
                val sleep = (next - System.nanoTime()) / 1_000_000L
                if (sleep > 0) Thread.sleep(sleep)
                if (SystemClock.elapsedRealtime() - lastRealAudioMs > 300) {
                    encodeAudio(silence, System.nanoTime() - samplesToNs(chunkSamples))
                } else {
                    next = System.nanoTime()
                }
            }
        } catch (e: InterruptedException) { /* fin */ }
    }

    private fun samplesToNs(samples: Int) = samples * 1_000_000_000L / SAMPLE_RATE

    private fun monoToStereo(mono: ByteArray): ByteArray {
        val out = ByteArray(mono.size * 2)
        var i = 0
        var o = 0
        while (i + 1 < mono.size) {
            out[o] = mono[i]; out[o + 1] = mono[i + 1]
            out[o + 2] = mono[i]; out[o + 3] = mono[i + 1]
            i += 2; o += 4
        }
        return out
    }

    private fun encodeAudio(pcm: ByteArray, captureNs: Long) {
      synchronized(audioLock) {
        val codec = audioCodec ?: return
        try {
            var ptsUs = captureNs / 1000
            if (ptsUs <= lastAudioPtsUs) ptsUs = lastAudioPtsUs + 1
            lastAudioPtsUs = ptsUs
            var offset = 0
            while (offset < pcm.size) {
                val index = codec.dequeueInputBuffer(5_000)
                if (index < 0) break // codificador saturado: se pierde este trocito
                val buf = codec.getInputBuffer(index) ?: break
                buf.clear()
                val len = minOf(buf.remaining(), pcm.size - offset)
                buf.put(pcm, offset, len)
                val chunkPts = ptsUs + samplesToNs(offset / 4) / 1000
                codec.queueInputBuffer(index, 0, len, chunkPts, 0)
                offset += len
            }
            drainAudio(codec)
        } catch (e: Exception) {
            Log.w(TAG, "Fallo codificando audio", e)
        }
      }
    }

    private val audioInfo = MediaCodec.BufferInfo()

    private fun drainAudio(codec: MediaCodec) {
        while (true) {
            val index = codec.dequeueOutputBuffer(audioInfo, 0)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                codec.outputFormat.getByteBuffer("csd-0")?.let { csd ->
                    val b = ByteArray(csd.remaining()); csd.get(b)
                    aacConfig = b
                    maybeSendInfo()
                }
                continue
            }
            if (index < 0) return
            val buf = codec.getOutputBuffer(index)
            if (buf != null && audioInfo.size > 0) {
                val data = ByteArray(audioInfo.size)
                buf.position(audioInfo.offset)
                buf.get(data, 0, audioInfo.size)
                if (audioInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    aacConfig = data
                    maybeSendInfo()
                } else {
                    output.onAudio(toMs(audioInfo.presentationTimeUs), data)
                }
            }
            codec.releaseOutputBuffer(index, false)
        }
    }

    // ---------------------------------------------------------------- Común

    private fun toMs(ptsUs: Long): Int = maxOf(0L, (ptsUs * 1000 - startNs) / 1_000_000L).toInt()

    @Synchronized
    private fun maybeSendInfo() {
        val avc = avcConfig ?: return
        val aac = aacConfig ?: return
        if (infoSent) return
        infoSent = true
        output.onStreamInfo(
            RtmpPublisher.StreamInfo(WIDTH, HEIGHT, FPS, VIDEO_BITRATE, AUDIO_BITRATE, SAMPLE_RATE, avc, aac)
        )
    }
}
