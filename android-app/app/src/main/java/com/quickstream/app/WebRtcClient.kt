package com.quickstream.app

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import org.webrtc.ZoomableCamera2Capturer

/**
 * Encapsula todo el motor WebRTC: cámara/pantalla como fuente de vídeo, micrófono
 * como fuente de audio, y una PeerConnection independiente por cada espectador
 * conectado (para poder emitir a varias personas a la vez desde un único móvil).
 *
 * La fuente de vídeo se puede cambiar EN CALIENTE (cámara delantera ↔ trasera ↔
 * pantalla) sin cortar ni renegociar ninguna conexión ya abierta: basta con darle a
 * cada RtpSender ya existente una pista de vídeo nueva ([RtpSender.setTrack]). Ver
 * [pushVideoTrackToExistingSenders].
 */
class WebRtcClient(
    private val context: Context,
    private val listener: Listener,
    // Servidores TURN adicionales, obtenidos del propio servidor de señalización
    // (ver BroadcastEngine.fetchTurnIceServers) antes de crear este cliente. Con
    // solo STUN (los de abajo) la conexión únicamente sirve si se consigue
    // establecer DIRECTA entre el móvil y quien mira — en redes con NAT
    // restrictivo eso puede no llegar a pasar nunca. Vacío si el servidor no
    // tiene TURN configurado (o si aún no se ha podido consultar): la app
    // sigue funcionando igual que antes, solo sin ese repetidor de más.
    extraIceServers: List<PeerConnection.IceServer> = emptyList()
) {
    interface Listener {
        fun onLocalIceCandidate(viewerId: String, candidate: IceCandidate)
        fun onLocalOffer(viewerId: String, sdp: String)
    }

    companion object {
        private const val TAG = "WebRtcClient"
        /** Opus en estéreo a 256 kbps: no se distingue del original. */
        private const val MUSIC_BITRATE = 256_000
        private const val VOICE_BITRATE = 128_000
        // Techo de RESOLUCIÓN de captura. Antes era 4K (2160p): en teoría más nítido,
        // pero en la práctica casi ninguna red de subida (ni wifi de casa ni datos
        // móviles) sostiene de forma fiable los ~20 Mbps que hacen falta para que 4K
        // se vea limpio — y en cuanto la red da menos de eso, son los MISMOS bits
        // repartidos entre muchos más píxeles, que es justo lo que se ve como imagen
        // "pixelada"/a bloques. Se confirmó que pasaba tanto en wifi como en datos
        // móviles y ya desde antes de tocar el TURN, así que no era un problema de
        // una red en concreto sino del techo de resolución en sí. Full HD (1080p) es
        // el máximo habitual de las apps de streaming en directo por el mismo motivo:
        // sigue siendo una imagen nítida, pero alcanzable con el bitrate que de verdad
        // suele haber disponible. pickBestSize() elige lo mejor que dé la cámara sin
        // pasar de este techo. El bitrate que acompaña a cada resolución se calcula
        // aparte (ver [bitrateForResolution] y [minBitrateForResolution]).
        private const val MAX_CAPTURE_WIDTH = 1920
        private const val MAX_CAPTURE_HEIGHT = 1080
        private const val TARGET_FPS = 30
        // Pantalla: 30 fps (antes 20). Lo que se comparte suele moverse (rótulos que
        // se desplazan, vídeos, juegos) y a 20 fps ya se nota a saltos. Además es un
        // TECHO real: ver [startScreenCapture] y adaptOutputFormat.
        private const val SCREEN_FPS = 30
        // Techo del zoom de la trasera: algunos móviles anuncian 30× o 100×, pero más
        // allá de 10× es todo ampliación del procesador y la imagen no aporta nada.
        const val MAX_ZOOM = 10f

        /**
         * El «espectador» que en realidad es LiveKit: con muchos espectadores, el móvil le
         * manda una sola copia y él la reparte (ver server/relay.js). Va a 720p como mucho,
         * porque lo repartido se paga por cada espectador: unos 0,8 GB por hora.
         */
        const val RELAY_ID = "relay"
        private const val RELAY_SHORT_SIDE = 720
        private const val RELAY_MAX_BPS = 1_800_000
        private const val RELAY_MIN_BPS = 600_000
        // Zoom con el que arranca el modo macro cuando no hay lente macro disponible.
        const val MACRO_FALLBACK_ZOOM = 2f
    }

    private lateinit var eglBase: EglBase
    private var hardwareCodecNames: Set<String> = emptySet()

    // --- Recuperación automática de la cámara ---------------------------------
    // Al pasar a otra app, Android (y sobre todo capas como ColorOS) puede quitarle
    // la cámara a QuickStream aunque siga emitiendo en primer plano: la imagen se
    // congela o se corta para los espectadores. Cuando eso pasa, la librería avisa
    // (desconexión, error o "cámara congelada" tras unos segundos sin fotogramas) y
    // aquí se vuelve a abrir la misma cámara sola, reintentando cada vez con más
    // espera (1, 2, 4, 8 s) hasta que el sistema la devuelva — como muy tarde, en
    // cuanto se vuelve a la app. Los espectadores no tienen que recargar nada.
    private val mainHandler = Handler(Looper.getMainLooper())
    private var cameraFront: Boolean? = null // cámara activa ahora (null = pantalla o sin vídeo)
    private var cameraRetryDelayMs = 1000L
    private var cameraRestartPending = false
    private var released = false

    private val cameraEvents = object : CameraVideoCapturer.CameraEventsHandler {
        override fun onCameraError(errorDescription: String?) {
            Log.w(TAG, "Error de cámara: $errorDescription")
            scheduleCameraRestart()
        }
        override fun onCameraDisconnected() {
            Log.w(TAG, "El sistema ha desconectado la cámara")
            scheduleCameraRestart()
        }
        override fun onCameraFreezed(errorDescription: String?) {
            Log.w(TAG, "Cámara congelada: $errorDescription")
            scheduleCameraRestart()
        }
        override fun onCameraOpening(cameraName: String?) {}
        override fun onFirstFrameAvailable() {
            Log.i(TAG, "Cámara funcionando (primer fotograma recibido)")
            mainHandler.post { cameraRetryDelayMs = 1000L }
        }
        override fun onCameraClosed() {}
    }

    private fun scheduleCameraRestart() {
        mainHandler.post {
            val front = cameraFront ?: return@post
            val macro = cameraMacro
            if (released || cameraRestartPending) return@post
            cameraRestartPending = true
            val delay = cameraRetryDelayMs
            cameraRetryDelayMs = minOf(cameraRetryDelayMs * 2, 8000L)
            mainHandler.postDelayed({
                cameraRestartPending = false
                // Si mientras tanto se cambió de fuente o se paró la emisión, nada que hacer.
                if (released || cameraFront != front) return@postDelayed
                try {
                    Log.i(TAG, "Reabriendo la cámara (${if (front) "frontal" else "trasera"})")
                    startCameraCapture(front, macro)
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo reabrir la cámara todavía", e)
                    scheduleCameraRestart()
                }
            }, delay)
        }
    }
    private lateinit var factory: PeerConnectionFactory

    private var videoCapturer: VideoCapturer? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    // Corrige el giro de la imagen de la cámara según el sensor (ver CameraOrientationFixer).
    private var orientationFixer: CameraOrientationFixer? = null

    /**
     * Zoom ÓPTICO de la cámara trasera (ver org.webrtc.ZoomableCamera2Capturer): el
     * propio móvil cambia de lente (gran angular / principal / tele) según el valor.
     * Se conserva al cambiar de fuente y volver a la trasera.
     */
    private var mainZoom = 1f
    // Zoom del modo macro, aparte del normal (null = aún no se ha usado: ver startCameraCapture).
    private var macroZoom: Float? = null
    private var zoomCapturer: ZoomableCamera2Capturer? = null

    /** true si la trasera está ahora en modo macro. */
    var cameraMacro = false
        private set

    /** true si el modo macro usa una lente macro de verdad (false = cámara principal enfocando de cerca). */
    var macroUsesLens = false
        private set

    /** Zoom de la trasera en el modo actual (normal o macro). */
    val backZoom: Float
        get() = (if (cameraMacro) macroZoom ?: 1f else mainZoom).coerceIn(backZoomRange)

    /** Rango de zoom de la cámara trasera (p. ej. 0,5×–10×), con el máximo limitado a [MAX_ZOOM]. */
    var backZoomRange: ClosedFloatingPointRange<Float> = 1f..1f
        private set

    fun setBackZoom(value: Float) {
        val z = value.coerceIn(backZoomRange)
        if (cameraMacro) macroZoom = z else mainZoom = z
        zoomCapturer?.setZoom(z)
    }

    // Flash pedido; se conserva al reabrir la trasera (modo macro) si esa lente también tiene.
    private var torchWanted = false

    /** true si la cámara que se está usando tiene flash. */
    val hasTorch: Boolean
        get() = zoomCapturer?.supportsTorch() == true

    /** true si el flash está encendido. */
    val torchOn: Boolean
        get() = torchWanted && hasTorch

    fun setTorch(on: Boolean) {
        torchWanted = on
        zoomCapturer?.setTorch(on)
    }

    /** Enfoque manual del modo macro (0 = lo más cerca posible, 1 = más lejos). */
    var macroFocusPosition = 0f
        private set

    /** true si el modo macro actual se enfoca a mano (cámara principal enfocando de cerca). */
    val macroManualFocus: Boolean
        get() = cameraMacro && !macroUsesLens && zoomCapturer?.supportsManualFocus() == true

    fun setMacroFocusPosition(value: Float) {
        macroFocusPosition = value.coerceIn(0f, 1f)
        zoomCapturer?.setMacroFocusPosition(macroFocusPosition)
    }

    /** Vuelve a enfocar (útil en modo macro, donde el enfoque no se mueve solo). */
    fun triggerFocus() {
        zoomCapturer?.triggerFocus()
    }

    /** Avisa cada vez que cambia la pista de vídeo propia (para la vista previa); null = sin imagen. */
    var onLocalVideoChanged: ((VideoTrack?, Boolean) -> Unit)? = null

    /**
     * Busca una lente macro de verdad entre las traseras que el móvil deja usar a las
     * apps. Muchos móviles (OnePlus/OPPO, entre otros) la reservan para su propia app
     * de cámara y aquí no aparece. Se reconoce por enfocar muy cerca (5 cm o menos) o,
     * en las de enfoque fijo, por ser un sensor pequeño (5 MP o menos) sin ser gran angular.
     */
    private fun findMacroCamera(enumerator: Camera2Enumerator, mainBack: String): String? {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        return enumerator.deviceNames.firstOrNull { id ->
            if (id == mainBack || !enumerator.isBackFacing(id)) return@firstOrNull false
            try {
                val c = manager.getCameraCharacteristics(id)
                val caps = c.get(android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                if (caps?.contains(android.hardware.camera2.CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true) {
                    return@firstOrNull false
                }
                val minFocus = c.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                if (minFocus >= 20f) return@firstOrNull true
                val pixels = c.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                    ?.let { it.width.toLong() * it.height } ?: return@firstOrNull false
                val focal = c.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.firstOrNull() ?: return@firstOrNull false
                val sensorWidth = c.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width
                    ?: return@firstOrNull false
                val fovDeg = Math.toDegrees(2 * Math.atan(sensorWidth / (2.0 * focal)))
                minFocus == 0f && pixels <= 5_000_000L && fovDeg < 90.0
            } catch (e: Exception) {
                false
            }
        }
    }
    // Pista de vídeo vacía (sin cámara detrás) para negociar el canal de vídeo de
    // quien se conecta mientras se emite solo con micrófono (ver createPeerConnectionForViewer).
    private var placeholderSource: VideoSource? = null
    private var placeholderTrack: VideoTrack? = null

    private fun placeholderVideoTrack(): VideoTrack {
        placeholderTrack?.let { return it }
        val source = factory.createVideoSource(false)
        val track = factory.createVideoTrack("video-reserva", source)
        placeholderSource = source
        placeholderTrack = track
        return track
    }
    private var videoSource: VideoSource? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var localVideoTrack: VideoTrack? = null
    // Resolución que se está capturando AHORA MISMO — se usa para calcular el techo
    // de bitrate a juego (ver [bitrateForResolution]), tanto al conectar un
    // espectador nuevo como al cambiar de fuente en caliente.
    private var currentCaptureWidth: Int = MAX_CAPTURE_WIDTH
    private var currentCaptureHeight: Int = MAX_CAPTURE_HEIGHT

    /** Lo que se envía como sonido: tu micro y, compartiendo pantalla, lo que suena en el móvil. */
    private val soundMixer = SoundMixer()
    private val deviceAudio = DeviceAudio(context, soundMixer)

    /** Al conectar un micro por USB-C se pasa a él sin cortar la emisión (ver [ExternalMic]). */
    private var followMic: ((android.media.AudioDeviceInfo?) -> Unit)? = null

    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null

    private val peerConnections = mutableMapOf<String, PeerConnection>()

    // Sender de vídeo "main" de cada espectador: guardarlo aquí es justo lo que
    // permite cambiar de fuente (cámara delantera/trasera/pantalla) EN CALIENTE, sin
    // cortar ni renegociar la conexión — basta con darle a cada sender ya existente
    // una pista de vídeo nueva (sender.setTrack) y sigue mandando por el mismo canal
    // RTP ya establecido con cada espectador.
    private val mainVideoSenders = mutableMapOf<String, RtpSender>()

    private val iceServers = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
    ) + extraIceServers

    fun initialize() {
        eglBase = EglBase.create()

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .createInitializationOptions()
        )

        // Por defecto, WebRTC captura el micrófono por la ruta "de llamada"
        // (VOICE_COMMUNICATION): pensada para videollamadas, con banda más estrecha y
        // una nivelación automática más agresiva orientada a que la voz se entienda
        // por teléfono, no a captar el sonido con fidelidad. QuickStream no es una
        // llamada — es una emisión en un solo sentido — así que se usa en su lugar la
        // ruta CAMCORDER, la misma que usan las apps de cámara/vídeo: más sensible,
        // con más rango de frecuencias, y sin ese "aplanado" pensado para teléfono.
        // Por el mismo motivo se apaga la cancelación de eco por hardware: solo tiene
        // sentido si el propio móvil reproduce audio que le puede "hacer eco" al
        // micrófono (como en una llamada con altavoz) — aquí no se reproduce nada, así
        // que ese filtro no protege de nada y solo puede restar nitidez/sensibilidad
        // de más a la señal real.
        // ACTUALIZACIÓN (desfase audio/vídeo): la ruta CAMCORDER sonaba bien, pero en
        // muchos móviles (OPPO/ColorOS incluido) el fabricante le mete su propia
        // cadena de procesado y búferes grandes pensados para grabar vídeo a
        // fichero, donde la latencia da igual. En directo esa latencia extra hace
        // que el sonido llegue algo DESPUÉS que la imagen. Se usa en su lugar
        // VOICE_RECOGNITION: Android exige que esta ruta llegue "en crudo" — sin
        // ganancia automática ni reducción de ruido del fabricante y con respuesta
        // de frecuencia prácticamente plana —, así que conserva la fidelidad de
        // CAMCORDER (no es la ruta "de llamada") pero con mucha menos latencia. El
        // procesado que sí queremos (ganancia automática, supresión de ruido y
        // filtro de graves) lo sigue haciendo WebRTC por software más abajo.
        val adm = JavaAudioDeviceModule.builder(context)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setUseHardwareAcousticEchoCanceler(false)
            // Supresor de ruido por HARDWARE apagado: el del fabricante está afinado
            // para llamadas y, sumado al de software de WebRTC (que sigue activo más
            // abajo, NS2), hacía una doble supresión que deja la voz "enlatada"/bajo
            // el agua. Con uno solo se sigue quitando el ruido de fondo sin comerse
            // matices de la voz.
            .setUseHardwareNoiseSuppressor(false)
            // Captura a 48 kHz (banda completa, lo máximo que maneja Opus) en vez de
            // la frecuencia que el móvil proponga por defecto, que en algunos
            // modelos es más baja y recorta los agudos.
            .setInputSampleRate(48000)
            // En estéreo para que quepa la música del móvil; el micro va igual en los dos lados.
            .setUseStereoInput(true)
            // Aquí se cambia el sonido de verdad, antes de comprimirlo: se le suma el del móvil.
            .setAudioBufferCallback { buffer, _, channels, _, bytes, captureTimeNs ->
                soundMixer.mix(buffer, channels, bytes)
                captureTimeNs
            }
            // Copia de lo que se envía, para YouTube/Twitch (ver Restreamer). El podcast y
            // los audios del chat se llevan solo tu voz.
            .setSamplesReadyCallback { samples ->
                restreamTap?.onMicSamples(samples.data, samples.sampleRate, samples.channelCount)
                podcastTap?.invoke(soundMixer.micPcm, samples.sampleRate, 1)
                chatVoiceTap?.invoke(soundMixer.micPcm, samples.sampleRate, 1)
            }
            // Lo que se REPRODUCE (solo en el modo conversación: la voz del otro) sale
            // por el altavoz como cualquier sonido multimedia, con el volumen normal
            // del móvil, en vez de por el auricular de llamada.
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .createAudioDeviceModule()
        followMic = { mic: android.media.AudioDeviceInfo? ->
            adm.setPreferredInputDevice(mic)
            soundMixer.externalMic = mic != null
        }.also { ExternalMic.follow(it) }

        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)

        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory()

        // Qué códecs de vídeo puede comprimir ESTE móvil con su chip de vídeo
        // (hardware), en vez de con el procesador. Se consulta una vez y se usa en
        // [preferHardwareCodec] para cada espectador. Queda en Logcat (filtra por
        // "WebRtcClient") para saber qué ha tocado en cada móvil.
        hardwareCodecNames = try {
            HardwareVideoEncoderFactory(eglBase.eglBaseContext, true, true)
                .supportedCodecs.map { it.name.uppercase() }.toSet()
        } catch (e: Throwable) {
            emptySet()
        }
        Log.i(TAG, "Códecs de vídeo por hardware en este móvil: ${hardwareCodecNames.ifEmpty { setOf("ninguno") }}")

        // Igual que arriba: se apaga también la cancelación de eco por software (no
        // hace nada útil sin audio que reproducir de vuelta, y de paso deja de
        // "tocar" la señal sin necesidad).
        // Ganancia automática y supresión de ruido, APAGADAS: sobre la señal en crudo
        // de VOICE_RECOGNITION, la ganancia automática subía y aplastaba el volumen
        // (sonaba alto y saturado) y la supresión de ruido dejaba artefactos de
        // sonido "metálico". Sin ellas la voz llega tal cual la capta el micrófono.
        // Solo se filtran los graves del micro, que quita el runrún de fondo (golpes,
        // viento, zumbido eléctrico) sin tocar la voz: lo hace [SoundMixer].
        audioSource = factory.createAudioSource(audioConstraints(echoCancellation = false))
        localAudioTrack = factory.createAudioTrack("mic0", audioSource)
    }

    private fun audioConstraints(echoCancellation: Boolean): MediaConstraints {
        val ec = echoCancellation.toString()
        return MediaConstraints().apply {
            // Cancelación de eco y supresión de ruido solo en el modo conversación
            // (ver setEchoCancellation): ahí el móvil reproduce la voz del otro por
            // el altavoz y hay que restarla de lo que capta el micrófono para que
            // no se forme el acople.
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", ec))
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation2", ec))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl2", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", ec))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression2", ec))
            // Con cualquier procesado activo WebRTC pasa el sonido a mono: ver SoundMixer.
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", ec))
        }
    }

    // --- Modo conversación ---------------------------------------------------------
    // Sender de audio de cada espectador, para poder cambiar en caliente la pista
    // del micrófono por otra con (o sin) cancelación de eco.
    private val mainAudioSenders = mutableMapOf<String, RtpSender>()
    private var echoCancellationOn = false

    /**
     * Activa o desactiva la cancelación de eco del micrófono SIN cortar la emisión:
     * se crea una pista de micrófono nueva con el procesado pedido y se pone en el
     * lugar de la anterior en cada espectador (igual que al cambiar de cámara).
     * Solo funciona con lo que la propia app reproduce (la voz del otro en el modo
     * conversación), porque es lo único que WebRTC sabe que está sonando.
     */
    fun setEchoCancellation(on: Boolean) {
        if (on == echoCancellationOn || !::factory.isInitialized) return
        echoCancellationOn = on
        val enabled = localAudioTrack?.enabled() ?: true
        val newSource = factory.createAudioSource(audioConstraints(echoCancellation = on))
        val newTrack = factory.createAudioTrack(if (on) "mic-conversacion" else "mic0", newSource)
        newTrack.setEnabled(enabled)
        (mainAudioSenders.values + listOfNotNull(keepAliveSender)).forEach { sender ->
            try { sender.setTrack(newTrack, false) } catch (e: Exception) { /* seguimos con el resto */ }
        }
        val oldTrack = localAudioTrack
        val oldSource = audioSource
        localAudioTrack = newTrack
        audioSource = newSource
        oldTrack?.dispose()
        oldSource?.dispose()
        Log.i(TAG, "Cancelación de eco ${if (on) "activada" else "desactivada"}")
    }

    // Siempre el mismo objeto para este cliente: así la pantalla sabe si sus visores
    // siguen enganchados a este contexto o a uno de una emisión anterior ya liberada.
    private val cachedEglContext: EglBase.Context by lazy { eglBase.eglBaseContext }

    fun eglContext(): EglBase.Context = cachedEglContext

    /** Conexión para RECIBIR la emisión de otro móvil (modo conversación). */
    fun createReceiverPeerConnection(observer: PeerConnection.Observer): PeerConnection? {
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        return factory.createPeerConnection(rtcConfig, observer)
    }

    /** Pide al otro móvil su audio en alta calidad (mismos ajustes de Opus que al emitir). */
    fun tuneOpusForReceiving(sdp: String): String = preferHighQualityOpus(sdp)

    /**
     * Elige la mejor (mayor) resolución que ofrece la cámara indicada, sin pasar de
     * [MAX_CAPTURE_WIDTH]x[MAX_CAPTURE_HEIGHT] — en la práctica, la resolución máxima
     * real de la cámara si no supera ese techo de 4K.
     */
    private fun pickBestSize(
        enumerator: Camera2Enumerator,
        deviceName: String,
        maxWidth: Int = MAX_CAPTURE_WIDTH,
        maxHeight: Int = MAX_CAPTURE_HEIGHT
    ): Pair<Int, Int> {
        val formats = try { enumerator.getSupportedFormats(deviceName) } catch (e: Exception) { null }
        if (formats.isNullOrEmpty()) return maxWidth to maxHeight

        val withinCap = formats.filter { it.width <= maxWidth && it.height <= maxHeight }
        val best = (withinCap.ifEmpty { formats }).maxByOrNull { it.width.toLong() * it.height.toLong() }
        return if (best != null) best.width to best.height else maxWidth to maxHeight
    }

    /**
     * Arranca la cámara indicada. Si ya hay espectadores conectados, la nueva pista
     * se empuja EN CALIENTE a todos ellos (ver [pushVideoTrackToExistingSenders]) —
     * no hace falta parar ni volver a conectar nada.
     */
    fun startCameraCapture(useFrontCamera: Boolean, macro: Boolean = false) {
        stopVideoCapture()

        val enumerator = Camera2Enumerator(context)
        val mainName = enumerator.deviceNames.firstOrNull {
            if (useFrontCamera) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it)
        } ?: enumerator.deviceNames.firstOrNull()
            ?: throw IllegalStateException("Este dispositivo no tiene ninguna cámara disponible")

        val backFacing = enumerator.isBackFacing(mainName)
        val useMacro = macro && backFacing
        val macroLens = if (useMacro) findMacroCamera(enumerator, mainName) else null
        val deviceName = macroLens ?: mainName
        cameraMacro = useMacro
        macroUsesLens = macroLens != null

        val capturer = if (backFacing) {
            ZoomableCamera2Capturer(context, deviceName, cameraEvents).also { zoomable ->
                val r = zoomable.zoomRange
                backZoomRange = r.lower..maxOf(r.lower, minOf(r.upper, MAX_ZOOM))
                // Sin lente macro, el modo macro arranca a 2x: la principal enfoca a
                // unos 10 cm como mínimo y el zoom le da el aumento que le falta.
                if (useMacro && macroZoom == null) macroZoom = if (macroLens != null) 1f else MACRO_FALLBACK_ZOOM
                zoomable.setMacroFocusPosition(macroFocusPosition)
                zoomable.setMacroFocus(useMacro && macroLens == null)
                zoomable.setZoom(backZoom)
                zoomable.setTorch(torchWanted)
                zoomCapturer = zoomable
            }
        } else {
            enumerator.createCapturer(deviceName, cameraEvents)
        }
        videoCapturer = capturer
        cameraFront = useFrontCamera

        val source = factory.createVideoSource(false)
        videoSource = source

        // La app está fijada en vertical: sin esto, al girar el móvil quien mira
        // veía la imagen tumbada. Así cada fotograma lleva el giro real del móvil.
        val fixer = CameraOrientationFixer(context, enumerator.isFrontFacing(deviceName))
        source.setVideoProcessor(fixer)
        fixer.start()
        orientationFixer = fixer

        val helper = SurfaceTextureHelper.create("CaptureThread", eglBase.eglBaseContext)
        surfaceTextureHelper = helper

        capturer.initialize(helper, context, source.capturerObserver)
        cameraDeviceName = deviceName
        val (w, h) = cameraSizeForThermal(enumerator, deviceName)
        capturer.startCapture(w, h, thermalFps())
        applyOutputFormat(source, w, h)
        currentCaptureWidth = w
        currentCaptureHeight = h

        localVideoTrack = factory.createVideoTrack("video0", source)
        localVideoTrack?.setEnabled(!paused) // cambiar de cámara en pausa no la reanuda
        restreamTap?.let { localVideoTrack?.addSink(it) }
        pushVideoTrackToExistingSenders()
        onLocalVideoChanged?.invoke(localVideoTrack, true)
    }

    /**
     * Arranca la captura de pantalla. Igual que [startCameraCapture]: si ya hay
     * espectadores conectados, la nueva pista se empuja en caliente sin cortar nada.
     */
    // Mezcla la pantalla con la cámara en un círculo (ver ScreenCompositor).
    private var compositor: ScreenCompositor? = null

    /** Cámara que hay ahora mismo en el círculo sobre la pantalla. */
    val screenOverlay: OverlayCamera get() = compositor?.overlay ?: OverlayCamera.NONE

    /**
     * Pone, cambia o quita la cámara en el círculo sobre la pantalla, sin cortar la
     * captura de pantalla. Lanza una excepción si la cámara no se puede abrir.
     */
    fun setScreenOverlay(camera: OverlayCamera) {
        val comp = compositor ?: return
        comp.setOverlay(camera)
    }

    fun startScreenCapture(data: Intent, overlay: OverlayCamera = OverlayCamera.NONE) {
        stopVideoCapture()
        cameraFront = null

        val capturer = ResizableScreenCapturer(data, object : MediaProjection.Callback() {
            override fun onStop() {
                // El usuario ha detenido la captura desde el panel de sistema de Android.
            }
        })
        videoCapturer = capturer

        // isScreencast = FALSE a propósito. Marcada como "screencast", WebRTC no deja
        // que el codificador baje la resolución nunca: cuando el contenido pesa (un
        // rótulo LED desplazándose, un vídeo) lo único que puede hacer para no pasarse
        // de bitrate es TIRAR FOTOGRAMAS. Medido en OBS: la cámara llegaba a ~30 fps,
        // pero la pantalla (2412×1080) a solo 4-7 fps. Tratada como vídeo normal, el
        // reparto BALANCED de [applyBitrateLimits] puede ceder algo de nitidez en
        // vez de quedarse siempre a saltos.
        val source = factory.createVideoSource(false)
        videoSource = source
        // La pantalla del móvil es más grande que Full HD (p. ej. 2412×1080) y puede
        // refrescar a 90-120 Hz: sin límite, al codificador le llegaban más píxeles y
        // más fotogramas de los que puede comprimir en directo. Se captura ya reducida
        // para que quepa en 1920×1080 SIN recortar (ver [fitScreen]) y como mucho a
        // SCREEN_FPS.
        val (rawW, rawH) = realScreenSize()
        val (w, h) = fitScreen(rawW, rawH)
        applyOutputFormat(source, w, h)

        // La pantalla no va directa a WebRTC: pasa por el compositor, que le puede
        // poner encima la cámara en un círculo (ahora o más tarde, en pleno directo).
        val comp = ScreenCompositor(context, eglBase.eglBaseContext, source.capturerObserver)
        comp.start(w, h)
        compositor = comp

        capturer.initialize(comp.screenHelper, context, comp.screenObserver)
        capturer.startCapture(w, h, SCREEN_FPS)
        currentCaptureWidth = w
        currentCaptureHeight = h
        if (overlay != OverlayCamera.NONE) {
            try {
                comp.setOverlay(overlay)
            } catch (e: Exception) {
                Log.w(TAG, "Pantalla sin cámara encima: no se pudo abrir la cámara", e)
            }
        }

        capturer.projection?.let { deviceAudio.start(it) }
        updateSound()

        localVideoTrack = factory.createVideoTrack("video0", source)
        localVideoTrack?.setEnabled(!paused)
        restreamTap?.let { localVideoTrack?.addSink(it) }
        pushVideoTrackToExistingSenders()
        onLocalVideoChanged?.invoke(localVideoTrack, false)
        watchScreenRotation(capturer)
    }

    /**
     * Reduce el tamaño de la pantalla para que quepa en 1920×1080 (girado según
     * convenga) conservando su forma. Antes se le pedía a WebRTC que la encajara en
     * 16:9 y, como la pantalla del móvil es más alargada (20:9), recortaba arriba y
     * abajo: quien miraba no veía la parte de arriba (ni la cámara en el círculo).
     */
    private fun fitScreen(w: Int, h: Int): Pair<Int, Int> {
        val long = maxOf(w, h).toFloat()
        val short = minOf(w, h).toFloat()
        val scale = minOf(1f, MAX_CAPTURE_WIDTH / long, MAX_CAPTURE_HEIGHT / short)
        fun even(v: Float) = (Math.round(v / 2f) * 2).coerceAtLeast(2)
        return even(w * scale) to even(h * scale)
    }

    /**
     * Límite de tamaño y fps de lo que llega al codificador: el de la captura (así no
     * recorta nada), salvo que el móvil esté caliente — entonces el de [thermalSize]
     * y [thermalFps]. Vale para cámara y para pantalla.
     */
    private fun applyOutputFormat(source: VideoSource, w: Int, h: Int) {
        val (tw, th) = thermalSize(w, h)
        val long = maxOf(tw, th)
        val short = minOf(tw, th)
        source.adaptOutputFormat(long, short, short, long, thermalFps())
    }

    // --- Temperatura ------------------------------------------------------------
    // Emitir a 1080p/30 con la pantalla apagada calienta el móvil, y algunas capas
    // (OnePlus/ColorOS: "guardelf thermal control") MATAN la app que más consume al
    // pasar unos minutos en estado térmico SEVERO — visto en un OnePlus con la
    // carcasa a 42 °C: cerró QuickStream a los 6 min. Así que, según avisa Android
    // (PowerManager.THERMAL_STATUS_*), se baja resolución, fps y bitrate para que el
    // móvil se enfríe en vez de que el sistema corte la emisión. Al enfriarse, vuelve.
    private var thermalStatus = 0

    /** Lado corto máximo según la temperatura (sin límite si está frío). */
    private fun thermalMaxShortSide(): Int = when {
        thermalStatus >= 3 -> 540  // SEVERO o peor
        thermalStatus >= 1 -> 720  // LIGERO / MODERADO
        else -> Int.MAX_VALUE
    }

    private fun thermalFps(): Int = when {
        thermalStatus >= 3 -> 15
        thermalStatus == 2 -> 24
        else -> TARGET_FPS
    }

    private fun thermalSize(w: Int, h: Int): Pair<Int, Int> {
        val short = minOf(w, h)
        val max = thermalMaxShortSide()
        if (short <= max) return w to h
        val scale = max.toFloat() / short
        fun even(v: Float) = (Math.round(v / 2f) * 2).coerceAtLeast(2)
        return even(w * scale) to even(h * scale)
    }

    // Cámara abierta ahora (para volver a pedirle otro tamaño al cambiar la temperatura).
    private var cameraDeviceName: String? = null

    /**
     * Tamaño de captura de la cámara según la temperatura. No basta con reducir lo
     * que llega al codificador: la cámara grabando a 1080p/30 ya calienta por sí sola
     * (visto en el OnePlus: con solo eso rebajado, siguió en estado SEVERO y el
     * sistema volvió a cerrar la app). Así que, caliente, la propia cámara graba menos.
     */
    private fun cameraSizeForThermal(enumerator: Camera2Enumerator, deviceName: String): Pair<Int, Int> {
        val maxShort = thermalMaxShortSide()
        return if (maxShort == Int.MAX_VALUE) pickBestSize(enumerator, deviceName)
        else pickBestSize(enumerator, deviceName, maxShort * 16 / 9, maxShort)
    }

    // Al enfriarse no se vuelve a la calidad completa en el acto: el estado puede
    // ir y venir varias veces por minuto (41 °C justos, por ejemplo), y cada cambio
    // de formato de cámara es un pequeño salto en la imagen. Solo tras un rato frío.
    private var pendingCoolDown: Runnable? = null
    private val COOL_DOWN_MS = 2 * 60_000L

    /** [status]: PowerManager.THERMAL_STATUS_* (0 = normal … 3 = severo …). */
    fun setThermalStatus(status: Int) {
        pendingCoolDown?.let { mainHandler.removeCallbacks(it) }
        pendingCoolDown = null
        if (status == thermalStatus) return
        if (status < thermalStatus) {
            val r = Runnable {
                pendingCoolDown = null
                if (!released) applyThermalStatus(status)
            }
            pendingCoolDown = r
            mainHandler.postDelayed(r, COOL_DOWN_MS)
            return
        }
        applyThermalStatus(status)
    }

    private fun applyThermalStatus(status: Int) {
        Log.i(TAG, "Estado térmico $thermalStatus -> $status: ajustando calidad de vídeo")
        thermalStatus = status
        val camera = videoCapturer as? CameraVideoCapturer
        val name = cameraDeviceName
        if (camera != null && cameraFront != null && name != null) {
            try {
                val (w, h) = cameraSizeForThermal(Camera2Enumerator(context), name)
                camera.changeCaptureFormat(w, h, thermalFps())
                currentCaptureWidth = w
                currentCaptureHeight = h
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo cambiar el formato de la cámara por temperatura", e)
            }
        }
        videoSource?.let { applyOutputFormat(it, currentCaptureWidth, currentCaptureHeight) }
        mainVideoSenders.values.forEach { applyBitrateLimits(it, currentCaptureWidth, currentCaptureHeight) }
    }

    /** Tamaño real de la pantalla, incluida la barra de navegación, en su orientación actual. */
    @Suppress("DEPRECATION")
    private fun realScreenSize(): Pair<Int, Int> {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val metrics = android.util.DisplayMetrics()
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    /**
     * La captura de pantalla se crea con el tamaño del momento (vertical). Si luego se
     * gira el móvil (por ejemplo, para ver un vídeo en horizontal), Android encajaría la
     * imagen apaisada dentro de ese marco vertical con grandes franjas negras, y en la
     * web se vería pequeña aunque se pusiera a pantalla completa. Así que, al girar, se
     * cambia también el tamaño de la captura (y el techo de bitrate a juego).
     */
    private fun watchScreenRotation(capturer: ResizableScreenCapturer) {
        unwatchScreenRotation()
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY || videoCapturer !== capturer) return
                val (rawW, rawH) = realScreenSize()
                val (w, h) = fitScreen(rawW, rawH)
                if (w == currentCaptureWidth && h == currentCaptureHeight) return
                try {
                    capturer.changeCaptureFormat(w, h, SCREEN_FPS)
                    compositor?.resize(w, h)
                    videoSource?.let { applyOutputFormat(it, w, h) }
                    currentCaptureWidth = w
                    currentCaptureHeight = h
                    mainVideoSenders.values.forEach { applyBitrateLimits(it, w, h) }
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo adaptar la captura al giro de pantalla", e)
                }
            }
        }
        dm.registerDisplayListener(listener, mainHandler)
        displayListener = listener
    }

    private fun unwatchScreenRotation() {
        val listener = displayListener ?: return
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dm.unregisterDisplayListener(listener)
        displayListener = null
    }

    /**
     * Techo de bitrate a juego con la resolución que se esté capturando — subir la
     * resolución sin subir el bitrate solo cambia unos píxeles borrosos por otros
     * (los mismos bits repartidos entre más píxeles), así que van siempre unidos.
     * Son valores de partida razonables para vídeo en directo a [TARGET_FPS] fps;
     * como sigue siendo un TECHO, WebRTC solo los usa si la red aguanta — en redes
     * flojas reduce bitrate y/o resolución automáticamente por su cuenta.
     */
    private fun bitrateForResolution(width: Int, height: Int): Int {
        val pixels = width.toLong() * height.toLong()
        return when {
            pixels >= 3840L * 2160L -> 20_000_000 // 4K / 2160p (por si en el futuro se vuelve a permitir)
            pixels >= 2560L * 1440L -> 12_000_000 // 1440p / QHD
            pixels >= 1920L * 1080L -> 8_000_000  // 1080p / Full HD
            pixels >= 1280L * 720L -> 4_000_000   // 720p
            else -> 2_500_000
        }
    }

    /**
     * Suelo MÍNIMO de bitrate, a juego con [bitrateForResolution] (que solo pone el
     * TECHO). Sin este suelo, WebRTC arranca cada conexión con un bitrate de partida
     * muy conservador (pensado para no saturar redes desconocidas) y lo va subiendo
     * poco a poco según va viendo que la red aguanta — ese "arranque lento" es OTRA
     * causa de pixelado al principio de cada emisión (o durante toda ella, si la
     * sesión es corta y nunca le da tiempo a terminar de subir), aunque la red vaya
     * sobrada. Fijar un suelo razonable (bastante por debajo del techo, para no forzar
     * más bitrate del que una red realmente floja pueda dar) hace que la imagen sea
     * decente desde el primer segundo en vez de solo "después de un rato".
     */
    private fun minBitrateForResolution(width: Int, height: Int): Int {
        val pixels = width.toLong() * height.toLong()
        return when {
            pixels >= 2560L * 1440L -> 4_000_000  // 1440p+
            pixels >= 1920L * 1080L -> 3_000_000  // 1080p / Full HD
            pixels >= 1280L * 720L -> 1_500_000   // 720p
            else -> 800_000
        }
    }

    /**
     * Empuja [localVideoTrack] (la fuente que se acaba de arrancar) a los senders de
     * vídeo ya existentes de cada espectador conectado, SIN renegociar SDP — esto es
     * lo que hace posible cambiar de cámara/pantalla sin cortar la transmisión.
     */
    private fun pushVideoTrackToExistingSenders() {
        mainVideoSenders.values.forEach { sender ->
            try {
                sender.setTrack(localVideoTrack, false)
                applyBitrateLimits(sender, currentCaptureWidth, currentCaptureHeight)
            } catch (e: Exception) {
                // Si un sender concreto falla al recibir la pista nueva, seguimos con
                // el resto en vez de tirar abajo el cambio de fuente entero.
            }
        }
    }

    private fun stopVideoCapture() {
        if (deviceAudio.active) { deviceAudio.stop(); updateSound() }
        unwatchScreenRotation()
        orientationFixer?.stop()
        orientationFixer = null
        zoomCapturer = null
        if (localVideoTrack != null) onLocalVideoChanged?.invoke(null, false)
        restreamTap?.let { try { localVideoTrack?.removeSink(it) } catch (e: Exception) { } }
        try { videoCapturer?.stopCapture() } catch (e: Exception) { /* ignorar */ }
        videoCapturer?.dispose()
        videoCapturer = null
        // Después de parar la pantalla y antes de soltar la fuente a la que entrega.
        compositor?.release()
        compositor = null
        localVideoTrack?.dispose()
        localVideoTrack = null
        videoSource?.dispose()
        videoSource = null
        surfaceTextureHelper?.dispose()
        surfaceTextureHelper = null
    }

    /**
     * Apaga la cámara/pantalla y deja la emisión SOLO con audio, sin cortar la
     * conexión con los espectadores ya conectados — es tan válido como apagar el
     * micrófono ([setMicEnabled]): a cada sender de vídeo ya existente se le manda
     * una pista "nula" (mismo mecanismo que [pushVideoTrackToExistingSenders] usa
     * para cambiar de cámara en caliente), así que el espectador se queda sin
     * imagen pero sigue oyendo, sin tener que volver a conectar nada.
     */
    fun stopVideo() {
        stopVideoCapture()
        cameraFront = null
        pushVideoTrackToExistingSenders()
    }

    // Micro pedido por el usuario, aparte de la pausa (que lo silencia sin olvidarlo).
    private var micWanted = true

    /**
     * Emisión en pausa: se sigue conectado con todos, pero se manda imagen en negro y
     * silencio. Al reanudar vuelve todo tal cual, sin reconectar nada.
     */
    var paused = false
        private set

    fun setMicEnabled(enabled: Boolean) {
        micWanted = enabled
        updateSound()
    }

    /** Se está enviando el sonido del móvil (compartiendo pantalla), aunque el micro esté apagado. */
    val hasDeviceAudio: Boolean get() = deviceAudio.active

    private fun updateSound() {
        soundMixer.micOn = micWanted
        localAudioTrack?.setEnabled((micWanted || deviceAudio.active) && !paused)
        (mainAudioSenders.values + listOfNotNull(keepAliveSender)).forEach { applyAudioBitrate(it) }
    }

    /** La música necesita más que la voz; el resto del tiempo no hace falta gastar tanta red. */
    private fun applyAudioBitrate(sender: RtpSender?) {
        sender ?: return
        try {
            val params = sender.parameters
            if (params.encodings.isEmpty()) return
            params.encodings.forEach { it.maxBitrateBps = if (deviceAudio.active) MUSIC_BITRATE else VOICE_BITRATE }
            sender.parameters = params
        } catch (e: Exception) { Log.w(TAG, "bitrate del sonido", e) }
    }

    fun setPaused(on: Boolean) {
        paused = on
        localVideoTrack?.setEnabled(!on)
        updateSound()
    }

    // --- Reenvío a YouTube/Twitch (ver Restreamer) --------------------------------
    @Volatile private var restreamTap: RestreamEncoder? = null

    /**
     * Engancha (o suelta, con null) el codificador que reenvía la emisión a otras
     * plataformas: recibe los mismos fotogramas que los espectadores y una copia del
     * micrófono.
     */
    fun setRestreamTap(tap: RestreamEncoder?) {
        if (tap === restreamTap) return
        restreamTap?.let { old -> try { localVideoTrack?.removeSink(old) } catch (e: Exception) { } }
        restreamTap = tap
        tap?.let { localVideoTrack?.addSink(it) }
        updateMicKeepAlive()
    }

    // --- Grabar podcast (ver PodcastRecorder) -------------------------------------
    @Volatile private var podcastTap: ((ByteArray, Int, Int) -> Unit)? = null

    /** Copia del micrófono para el podcast; lo mantiene encendido aunque no haya espectadores. */
    fun setPodcastTap(tap: ((ByteArray, Int, Int) -> Unit)?) {
        podcastTap = tap
        if (!released) updateMicKeepAlive()
    }

    // --- Audios del chat (ver ChatVoiceRecorder) ----------------------------------
    @Volatile private var chatVoiceTap: ((ByteArray, Int, Int) -> Unit)? = null

    /** Copia del micrófono para un audio del chat, igual que [setPodcastTap]. */
    fun setChatVoiceTap(tap: ((ByteArray, Int, Int) -> Unit)?) {
        chatVoiceTap = tap
        if (!released) updateMicKeepAlive()
    }

    private fun updateMicKeepAlive() =
        setMicKeepAlive(restreamTap != null || podcastTap != null || chatVoiceTap != null)

    // WebRTC solo enciende el micrófono mientras hay alguna conexión enviando audio.
    // Sin espectadores en el enlace, YouTube/Twitch se quedarían sin sonido: para
    // evitarlo se abre una conexión "consigo mismo" dentro del propio móvil (no sale
    // nada a internet) que mantiene el micrófono funcionando. Lo que recibe esa
    // conexión se silencia para que no suene por el altavoz.
    private var keepAliveSend: PeerConnection? = null
    private var keepAliveRecv: PeerConnection? = null
    private var keepAliveSender: RtpSender? = null

    private fun setMicKeepAlive(on: Boolean) {
        if (!on) {
            keepAliveSender = null
            keepAliveSend?.close(); keepAliveSend = null
            keepAliveRecv?.close(); keepAliveRecv = null
            return
        }
        if (keepAliveSend != null || !::factory.isInitialized) return
        val track = localAudioTrack ?: return
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
        }
        var send: PeerConnection? = null
        var recv: PeerConnection? = null
        fun observer(other: () -> PeerConnection?, mute: Boolean) = object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) { other()?.addIceCandidate(candidate) }
            override fun onTrack(transceiver: RtpTransceiver?) {
                if (mute) (transceiver?.receiver?.track() as? AudioTrack)?.let { it.setVolume(0.0); it.setEnabled(false) }
            }
            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {
                Log.i(TAG, "Conexión interna del micrófono: $p0")
            }
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(p0: RtpReceiver?, p1: Array<out MediaStream>?) {}
        }
        send = factory.createPeerConnection(config, observer({ recv }, mute = false)) ?: return
        recv = factory.createPeerConnection(config, observer({ send }, mute = true))
        if (recv == null) { send.close(); return }
        keepAliveSend = send
        keepAliveRecv = recv
        keepAliveSender = send.addTrack(track, listOf("keepalive"))
        val s = send
        val r = recv
        s.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription) {
                s.setLocalDescription(SimpleSdpObserver(), desc)
                r.setRemoteDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        r.createAnswer(object : SimpleSdpObserver() {
                            override fun onCreateSuccess(answer: SessionDescription) {
                                r.setLocalDescription(SimpleSdpObserver(), answer)
                                s.setRemoteDescription(SimpleSdpObserver(), answer)
                            }
                        }, MediaConstraints())
                    }
                }, desc)
            }
        }, MediaConstraints())
    }

    /** La conexión con LiveKit sigue en pie. */
    val relayHealthy: Boolean
        get() = peerConnections[RELAY_ID]?.iceConnectionState().let {
            it == PeerConnection.IceConnectionState.CONNECTED || it == PeerConnection.IceConnectionState.COMPLETED
        }

    fun createPeerConnectionForViewer(viewerId: String) {
        closeViewer(viewerId)
        lateinit var thisPc: PeerConnection
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                listener.onLocalIceCandidate(viewerId, candidate)
            }
            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {
                if (viewerId != RELAY_ID || p0 != PeerConnection.IceConnectionState.FAILED) return
                // Perdida la conexión con LiveKit (p. ej. al pasar de wifi a datos): otra oferta.
                mainHandler.post {
                    if (!released && peerConnections[RELAY_ID] === thisPc) createPeerConnectionForViewer(RELAY_ID)
                }
            }
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onTrack(transceiver: RtpTransceiver?) {}
            override fun onAddTrack(p0: RtpReceiver?, p1: Array<out MediaStream>?) {}
        }) ?: return
        thisPc = pc

        // El canal de vídeo se abre SIEMPRE, aunque ahora mismo no haya cámara ni
        // pantalla (emisión que empieza solo con micrófono): así, al encender una
        // cámara después, la imagen entra por este canal ya negociado con
        // setTrack (ver pushVideoTrackToExistingSenders).
        // Sin cámara se negocia con una pista "de reserva" que no manda nada: si el
        // canal se negociaba SIN pista, en el móvil la imagen no llegaba a salir al
        // encender la cámara después (quien ya miraba se quedaba en negro), mientras
        // que el cambio de una pista a otra sí funciona siempre.
        val sender: RtpSender = pc.addTrack(localVideoTrack ?: placeholderVideoTrack(), listOf("main"))
        mainVideoSenders[viewerId] = sender
        applyBitrateLimits(sender, currentCaptureWidth, currentCaptureHeight)
        preferHardwareCodec(pc, sender, widest = viewerId == RELAY_ID)
        localAudioTrack?.let { mainAudioSenders[viewerId] = pc.addTrack(it, listOf("main")) }

        peerConnections[viewerId] = pc

        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription) {
                // Se sube la calidad de Opus AQUÍ, en la propia SDP, antes de fijarla —
                // es el único sitio donde de verdad se controla el bitrate de audio (ver
                // preferHighQualityOpus). Se manda la SDP ya retocada tanto en local como
                // al espectador, para que ambos lados estén de acuerdo en el mismo perfil.
                val tunedDesc = SessionDescription(desc.type, preferHighQualityOpus(desc.description))
                pc.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        // Red de seguridad: en cuanto la SDP local queda fijada, WebRTC
                        // ya tiene garantizado el "encoding" del sender creado, así que
                        // volvemos a aplicar los límites de bitrate por si la primera vez
                        // (justo tras addTrack) no tuviera efecto todavía.
                        applyBitrateLimits(sender, currentCaptureWidth, currentCaptureHeight)
                        applyAudioBitrate(mainAudioSenders[viewerId])
                    }
                }, tunedDesc)
                listener.onLocalOffer(viewerId, tunedDesc.description)
            }
        }, MediaConstraints())
    }

    /**
     * Ordena los códecs de vídeo de la oferta para que el navegador elija primero
     * uno que el móvil comprima por HARDWARE (su chip de vídeo), con H.264 delante
     * de todos. Por defecto WebRTC prefiere VP8, que en muchos móviles (por ejemplo
     * los de procesador MediaTek) solo se puede comprimir por software: a 1080p y
     * 30 fps eso exprime el procesador, calienta el móvil y provoca pequeñas
     * congelaciones cuando no da abasto. El chip de vídeo hace el mismo trabajo sin
     * apenas gastar procesador ni batería.
     *
     * Si el móvil no tiene ningún códec por hardware, no se toca nada (sigue igual
     * que antes, con VP8 por software). El navegador sigue pudiendo elegir otro de
     * la lista si no soporta el primero, así que nunca deja de verse.
     */
    // [widest]: la misma imagen va a muchos navegadores a la vez, así que se usa el perfil que entienden todos.
    private fun preferHardwareCodec(pc: PeerConnection, videoSender: RtpSender, widest: Boolean = false) {
        if (hardwareCodecNames.isEmpty()) return
        try {
            val transceiver = pc.transceivers.firstOrNull { it.sender.id() == videoSender.id() } ?: return
            val codecs = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
            fun rank(c: RtpCapabilities.CodecCapability): Int {
                val name = c.name.uppercase()
                return when {
                    name == "H264" && name in hardwareCodecNames -> 0
                    name in hardwareCodecNames -> 1
                    name == "RTX" || name == "RED" || name == "ULPFEC" || name == "FLEXFEC-03" -> 3
                    else -> 2
                }
            }
            // Dentro de H.264, el perfil High comprime mejor que Baseline: más detalle
            // con la misma velocidad de red. Va primero; Baseline queda detrás como
            // reserva para el navegador que no soporte High (el navegador elige el
            // primero de la lista que entienda, así que nunca deja de verse).
            fun h264Profile(c: RtpCapabilities.CodecCapability): Int {
                if (!c.name.equals("H264", ignoreCase = true)) return 0
                val plid = c.parameters?.get("profile-level-id")?.lowercase().orEmpty()
                return when {
                    widest && plid.startsWith("42e0") -> -1
                    plid.startsWith("64") -> 0 // High
                    plid.startsWith("4d") -> 1 // Main
                    plid.startsWith("42e0") -> 2 // Constrained Baseline
                    else -> 3 // Baseline u otros
                }
            }
            // sortedWith es estable: respeta el orden original dentro de cada grupo.
            val ordered = codecs.sortedWith(compareBy<RtpCapabilities.CodecCapability>({ rank(it) }, { h264Profile(it) }))
            transceiver.setCodecPreferences(ordered)
            Log.i(TAG, "Orden de códecs de vídeo: ${ordered.map {
                if (it.name.equals("H264", true)) "H264(${it.parameters?.get("profile-level-id")})" else it.name
            }.distinct()}")
        } catch (e: Throwable) {
            // Si esta versión de WebRTC o el móvil no lo permiten, se sigue con el
            // orden por defecto: la emisión funciona igual que antes.
            Log.w(TAG, "No se pudo cambiar el orden de códecs", e)
        }
    }

    /**
     * Sube la calidad del audio (códec Opus) muy por encima de lo que WebRTC usa
     * por defecto (pensado de fábrica para ahorrar red, no para sonar lo mejor
     * posible) — se prioriza que se oiga nítido y sin cortes, aunque cueste algo
     * más de red que el mínimo:
     *  - maxaveragebitrate=256000: techo de bitrate mucho más alto que el ~32kbps
     *    por defecto. Es para la música del móvil; con solo la voz se usa la mitad
     *    (ver [applyAudioBitrate]).
     *  - useinbandfec=1: el propio audio lleva "de propina" una copia reducida del
     *    paquete anterior, así que si la red pierde un paquete suelto se puede
     *    reconstruir sin pedirlo de nuevo — evita los cortes/robotización típicos
     *    de una red que va regular.
     *  - usedtx=0: NUNCA deja de mandar audio real en los silencios. El "ahorro"
     *    de DTX (dejar de emitir y mandar solo "ruido de confort") a veces se nota
     *    como un pequeño corte o un timbre raro al retomar la voz — mejor evitarlo
     *    si lo que se busca es sonar lo más limpio posible.
     *  - stereo=1: para la música del móvil al compartir pantalla. La voz va igual en
     *    los dos lados, y así Opus apenas gasta de más. En estéreo, además, WebRTC usa el
     *    modo de música de Opus en vez del de voz. El navegador también tiene que
     *    pedirlo en su respuesta (ver watch.html) o lo reproduciría en mono.
     *  - maxplaybackrate/sprop-maxcapturerate=48000: banda completa (hasta ~20 kHz),
     *    para que Opus no recorte agudos pasando a "banda ancha" o "súper ancha".
     * Se aplica tanto a nuestra oferta como a la respuesta del navegador (ver
     * [handleAnswer]) — es la de la respuesta la que de verdad decide la calidad con
     * la que el móvil codifica y envía el micrófono.
     * Busca el "payload type" que le ha tocado a Opus en esta SDP en concreto (no
     * es siempre el mismo número) y le añade o sustituye su línea `a=fmtp`.
     */
    private fun preferHighQualityOpus(sdp: String): String {
        val opusPt = Regex("a=rtpmap:(\\d+) opus/48000").find(sdp)?.groupValues?.get(1) ?: return sdp
        val fmtpParams = "minptime=10;useinbandfec=1;stereo=1;sprop-stereo=1;maxaveragebitrate=$MUSIC_BITRATE;" +
            "maxplaybackrate=48000;sprop-maxcapturerate=48000;usedtx=0"
        val fmtpRegex = Regex("a=fmtp:$opusPt .*")
        return if (fmtpRegex.containsMatchIn(sdp)) {
            sdp.replace(fmtpRegex) { "a=fmtp:$opusPt $fmtpParams" }
        } else {
            // Poco habitual que falte la línea fmtp, pero por si acaso se añade justo
            // después del rtpmap de Opus en vez de dejarlo sin retocar.
            sdp.replace(
                "a=rtpmap:$opusPt opus/48000",
                "a=rtpmap:$opusPt opus/48000\r\na=fmtp:$opusPt $fmtpParams"
            )
        }
    }

    /**
     * Sube el techo de bitrate del envío (WebRTC solo lo usará si la red aguanta;
     * si va justa, su propio control de congestión reduce la calidad automáticamente)
     * y le dice qué prefiere recortar si la red no da para todo.
     *
     * Se han probado los dos extremos y ambos tienen un problema con 4K de por
     * medio: MAINTAIN_RESOLUTION (mantener siempre el tamaño de imagen) se veía muy
     * nítido pero a saltos en cuanto la red apretaba un poco, porque en vez de
     * encoger la imagen tiraba fotogramas enteros. MAINTAIN_FRAMERATE (mantener
     * siempre los fotogramas por segundo) iba fluido pero se pixelaba de más,
     * porque encogía la imagen agresivamente para no perder ni un fotograma aunque
     * sobrara red de sobra. BALANCED es el término medio que da WebRTC para esto: va
     * repartiendo el recorte entre resolución y fotogramas según lo que la red vaya
     * necesitando en cada momento (a veces cede algo de nitidez, a veces algo de
     * fluidez, nunca todo a un único lado), en vez de sacrificar siempre lo mismo.
     * No exige más al hardware que las otras dos opciones — es el mismo techo de
     * bitrate y la misma resolución de captura ([bitrateForResolution],
     * [MAX_CAPTURE_WIDTH]/[MAX_CAPTURE_HEIGHT]); solo cambia el CRITERIO que usa
     * WebRTC para repartir esos mismos recursos cuando la red no da para todo.
     */
    private fun applyBitrateLimits(sender: RtpSender?, width: Int, height: Int) {
        sender ?: return
        // Con el móvil caliente se codifica a menos resolución: el bitrate, a juego.
        val (w, h) = thermalSize(width, height)
        try {
            val params = sender.parameters
            if (params.encodings.isNotEmpty()) {
                val relay = sender === mainVideoSenders[RELAY_ID]
                params.encodings.forEach {
                    it.maxBitrateBps = if (relay) RELAY_MAX_BPS else bitrateForResolution(w, h)
                    it.minBitrateBps = if (relay) RELAY_MIN_BPS else minBitrateForResolution(w, h)
                    if (relay) it.scaleResolutionDownBy = maxOf(1.0, minOf(w, h) / RELAY_SHORT_SIDE.toDouble())
                }
            }
            params.degradationPreference = RtpParameters.DegradationPreference.BALANCED
            sender.parameters = params
        } catch (e: Exception) {
            // Si algo falla aquí, WebRTC sigue funcionando con su bitrate por defecto.
        }
    }

    fun handleAnswer(viewerId: String, sdp: String) {
        // IMPORTANTE: en Opus, los parámetros `a=fmtp` de una SDP dicen cómo quiere
        // RECIBIR audio quien escribe esa SDP. Retocar solo nuestra oferta (como se
        // hacía antes) le dice al navegador cómo mandarnos audio a NOSOTROS — algo
        // que aquí no se usa, porque el espectador no emite nada. Lo que controla
        // cómo CODIFICA el móvil su micrófono es la RESPUESTA del navegador, que por
        // defecto viene sin `maxaveragebitrate` — así que el audio salía en realidad
        // a los ~32 kbps de fábrica pese al 128000 de la oferta. Retocando también la
        // respuesta antes de aplicarla, el codificador del móvil por fin usa el
        // perfil de alta calidad de [preferHighQualityOpus].
        peerConnections[viewerId]?.setRemoteDescription(
            SimpleSdpObserver(),
            SessionDescription(SessionDescription.Type.ANSWER, preferHighQualityOpus(sdp))
        )
    }

    fun handleRemoteCandidate(viewerId: String, c: IceCandidateData) {
        peerConnections[viewerId]?.addIceCandidate(IceCandidate(c.sdpMid, c.sdpMLineIndex, c.sdp))
    }

    /** Espectadores con conexión WebRTC abierta ahora mismo. */
    fun viewerIds(): Set<String> = peerConnections.keys.toSet()

    /** Cierra todas las conexiones con espectadores, sin soltar cámara/micrófono. */
    fun closeAllViewers() {
        viewerIds().forEach { closeViewer(it) }
    }

    fun closeViewer(viewerId: String) {
        mainVideoSenders.remove(viewerId)
        mainAudioSenders.remove(viewerId)
        peerConnections.remove(viewerId)?.close()
    }

    fun release() {
        // Antes que nada: sin copias enganchadas, la conexión interna que mantiene el
        // micrófono encendido se cierra. Si siguiera abierta al liberar el motor, su hilo
        // de audio se quedaría usando memoria ya liberada y la app se cerraría.
        podcastTap = null
        chatVoiceTap = null
        setRestreamTap(null)
        setMicKeepAlive(false)
        released = true
        followMic?.let { ExternalMic.unfollow(it) }
        followMic = null
        cameraFront = null
        mainHandler.removeCallbacksAndMessages(null)
        peerConnections.values.forEach { it.close() }
        peerConnections.clear()
        mainVideoSenders.clear()
        mainAudioSenders.clear()
        stopVideoCapture()
        placeholderTrack?.dispose()
        placeholderTrack = null
        placeholderSource?.dispose()
        placeholderSource = null
        audioSource?.dispose()
        audioSource = null
        localAudioTrack?.dispose()
        localAudioTrack = null
        if (::factory.isInitialized) factory.dispose()
        if (::eglBase.isInitialized) eglBase.release()
    }
}

/** Implementación con los 4 métodos vacíos por defecto, para no repetirlos en cada callback. */
open class SimpleSdpObserver : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(error: String?) {}
    override fun onSetFailure(error: String?) {}
}
