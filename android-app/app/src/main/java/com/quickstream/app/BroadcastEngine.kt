package com.quickstream.app

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection

private const val TAG = "BroadcastEngine"

/** Las tres fuentes de vídeo posibles. Nunca hay dos activas a la vez. */
enum class VideoSource { NONE, FRONT_CAMERA, BACK_CAMERA, SCREEN }

/** Un mensaje del chat compartido — de un espectador o del propio anfitrión. */
data class ChatMessage(
    val id: String,
    val fromHost: Boolean,
    val name: String,
    val text: String,
    val ts: Long,
    val viewerId: String? = null,
    val reply: ChatQuote? = null,
    val reactions: List<ChatReaction> = emptyList(),
    /** Con qué ha reaccionado el anfitrión (este móvil), o null. */
    val myReaction: String? = null,
    val edited: Boolean = false,
    /** Previsualización de su primer enlace; llega un momento después que el mensaje. */
    val preview: ChatPreview? = null,
    val image: ChatImage? = null,
    val audio: ChatAudio? = null,
    /** Línea pequeña al final: la hora y si ha llegado (entre amigos). */
    val footer: String = ""
) {
    /** Lo que se enseña de él al citarlo. */
    val quoteText: String get() = when {
        audio != null -> "🎤 Audio (${audioTime(audio.seconds)})"
        image != null -> "📷 ${text.ifEmpty { "Foto" }}"
        else -> text
    }
}

/** Audio de un mensaje. [path]: su ruta en nuestro servidor. */
data class ChatAudio(val path: String, val seconds: Int)

/** Foto de un mensaje. [path]: su ruta en nuestro servidor. */
data class ChatImage(val path: String, val width: Int, val height: Int)

/** Previsualización de un enlace. [image]: ruta de la foto en nuestro servidor, o vacío. */
data class ChatPreview(val url: String, val site: String, val title: String, val description: String, val image: String)

/** El mensaje citado en una respuesta. */
data class ChatQuote(val id: String, val fromHost: Boolean, val name: String, val text: String)

/** No se pudo subir una foto o un audio; el mensaje es para enseñarlo tal cual. */
class ChatUploadException(message: String) : java.io.IOException(message)

/** Cuántas personas han reaccionado con un mismo emoji. */
data class ChatReaction(val emoji: String, val count: Int)

/** Emojis para reaccionar. La misma lista está en server.js y en watch.html. */
val CHAT_REACTIONS = listOf(
    "👍", "❤️", "😂", "😮", "😢", "🙏",
    "👏", "🔥", "🎉", "😍", "🤣", "😎",
    "🤔", "😅", "😡", "👎", "💯", "👋"
)

data class BroadcastState(
    // true desde el instante en que se intenta arrancar (cámara/pantalla + micrófono ya
    // en marcha) hasta que se detiene o falla del todo. Es lo que debe usar la UI para
    // decidir si el botón dice "Detener" y si hay que dejar los campos bloqueados —
    // NO depende de si ya hay conexión confirmada con el servidor.
    val isRunning: Boolean = false,
    // true solo cuando el servidor de señalización ha confirmado la conexión
    // (host-ready). Se usa para mostrar la tarjeta con el enlace/QR para compartir.
    val isLive: Boolean = false,
    val statusText: String = "Desconectado",
    val viewerUrl: String? = null,
    val viewerCount: Int = 0,
    val error: String? = null,
    val activeSource: VideoSource = VideoSource.NONE,
    val micEnabled: Boolean = true,
    // Modo macro de la cámara trasera (solo tiene sentido con activeSource = BACK_CAMERA).
    val backMacro: Boolean = false,
    // Flash de la cámara trasera, encendido de continuo.
    val torchOn: Boolean = false,
    // Cámara en el círculo sobre la pantalla (solo con activeSource = SCREEN).
    val screenOverlay: OverlayCamera = OverlayCamera.NONE,
    // En pausa: conectados con todos, pero sin imagen ni sonido hasta reanudar.
    val paused: Boolean = false,
    /** Directo con invitados: la cámara y el micro salen por LiveKit (ver GuestCall). */
    val guestMode: Boolean = false,
    /** Llamada privada: los espectadores no ven ni oyen nada; solo tus invitados. */
    val privateCall: Boolean = false
)

/** Imagen que se está emitiendo, para la vista previa de la app. */
data class LocalPreview(val track: org.webrtc.VideoTrack?, val isCamera: Boolean)

/** Estado del modo conversación (ver ConversationClient). */
data class ConversationState(
    val active: Boolean = false,
    val room: String = "",
    val status: String = "",
    val connected: Boolean = false,
    // Imagen del otro, para pintarla en la pantalla (null = todavía no llega o se fue).
    val remoteVideo: org.webrtc.VideoTrack? = null,
    val remoteHasVideo: Boolean = true,
    val remoteHasAudio: Boolean = true,
    /** La has silenciado tú (botón 🔇 sobre su imagen). */
    val remoteMuted: Boolean = false
)

/**
 * Singleton que coordina señalización + WebRTC. Tanto la Activity (para pintar la
 * UI) como el Service en primer plano (para mantenerlo vivo mientras la pantalla
 * está apagada) hablan con este objeto, así que la lógica de la emisión vive en un
 * solo sitio.
 */
object BroadcastEngine {

    val stateFlow = MutableStateFlow(BroadcastState())

    // Historial del chat compartido de la emisión actual — se vacía en cada
    // start() (sala/emisión nueva = chat nuevo). Se limita a los últimos 200
    // mensajes para no crecer sin límite en una emisión muy larga.
    val chatMessages = MutableStateFlow<List<ChatMessage>>(emptyList())

    /** Pista de vídeo propia para la vista previa en la app (null = sin imagen). */
    val localPreview = MutableStateFlow(LocalPreview(null, false))
    private const val MAX_CHAT_MESSAGES = 200

    private var webRtcClient: WebRtcClient? = null
    private var signalingClient: SignalingClient? = null

    // --- Directo con invitados (ver GuestCall) -----------------------------------
    /** Enlaces de invitación recién creados, para que la pantalla los comparta. */
    val guestInvites = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)
    private var guestContext: Context? = null
    /** Fuente y micro de antes de pasar a LiveKit, para devolverlos al terminar. */
    private var guestHandoff: Pair<VideoSource, Boolean>? = null

    init {
        GuestCall.onGuestCountChanged = { n -> onGuestCountChanged(n) }
        // Con invitados, se ha dejado de compartir la pantalla (también desde el aviso de Android).
        GuestCall.onScreenStopped = {
            val s = stateFlow.value
            if (s.guestMode && s.activeSource == VideoSource.SCREEN) {
                stateFlow.value = s.copy(activeSource = VideoSource.NONE)
                broadcastState()
            }
        }
    }

    /** Crea una invitación (y entra en LiveKit si aún no estaba). Solo con cámara o sin imagen. */
    fun inviteGuest() {
        val sc = guestSignaling() ?: return
        sc.sendLivekitInvite()
    }

    /** Cómo van las llamadas a amigos, para avisar en pantalla («Llamando a…»). */
    val callStatus = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 4)

    /** Hace sonar la llamada en el QuickStream de [friend]: si acepta, entra como invitado. */
    fun callFriend(friend: Friend) {
        val sc = guestSignaling() ?: run {
            // Aún arrancando la emisión: la llamada sale en cuanto esté en directo.
            if (stateFlow.value.isRunning || startingForCall) queuedCall = friend
            return
        }
        val callId = java.util.UUID.randomUUID().toString().take(12)
        sc.sendLivekitCall(friend.id, callId, Friends.mySecret, Friends.myName.ifEmpty { "Un amigo" }, friend.push,
            private = stateFlow.value.privateCall)
        Profile.callMade()
    }

    /** Expulsa a un invitado de tu directo. */
    fun expelGuest(identity: String) { signalingClient?.sendLivekitExpel(identity) }

    /** Llamada pendiente hasta que la emisión esté en directo (ver [callFriendWhenLive]). */
    private var queuedCall: Friend? = null
    private var startingForCall = false

    /**
     * Llamada privada o en el directo. En privada, quien mira deja de verte y oírte (el
     * servidor le avisa y le saca de la cuadrícula) y tus invitados lo saben; en el
     * directo, tus invitados salen contigo en la cuadrícula que ven todos.
     */
    fun setPrivateCall(on: Boolean) {
        val s = stateFlow.value
        if (!s.isRunning || s.privateCall == on) return
        stateFlow.value = s.copy(privateCall = on)
        signalingClient?.sendLivekitPrivate(on)
        GuestCall.setPrivate(on)
        applyPrivatePause()
    }

    // Sin invitados todavía (sonando), la emisión directa también se pausa en privada.
    private fun applyPrivatePause() {
        val s = stateFlow.value
        val client = webRtcClient ?: return
        if (s.guestMode) return
        val hold = s.privateCall || s.paused
        client.setPaused(hold)
        Restreamer.setHasVideo(s.activeSource != VideoSource.NONE && !hold)
        Restreamer.setMicMuted(!hasSound(s) || hold)
    }

    /** Sale algún sonido: tu micro o, compartiendo pantalla, el del móvil. */
    private fun hasSound(s: BroadcastState) = s.micEnabled || webRtcClient?.hasDeviceAudio == true

    fun cancelQueuedCall() { queuedCall = null; startingForCall = false }

    /** Desde 👥 Amigos sin estar emitiendo: la llamada sale al quedar en directo. */
    fun callFriendWhenLive(friend: Friend) {
        queuedCall = friend
        startingForCall = true
    }

    private fun guestSignaling(): SignalingClient? {
        val s = stateFlow.value
        val sc = signalingClient ?: return null
        if (!s.isRunning || (s.activeSource == VideoSource.SCREEN && !s.guestMode)) return null
        if (GuestCall.currentRoom == null) sc.sendLivekitJoin(Friends.myName.ifEmpty { "Anfitrión" }, Friends.mySecret)
        return sc
    }

    private fun onGuestCountChanged(n: Int) {
        val s = stateFlow.value
        if (n > 0 && guestHandoff == null && s.isRunning) {
            // Llega el primer invitado: la cámara y el micro pasan a LiveKit. Antes hay
            // que soltarlos aquí, porque el móvil no deja abrir la cámara dos veces.
            guestHandoff = s.activeSource to s.micEnabled
            val front = s.activeSource != VideoSource.BACK_CAMERA
            setTorch(false)
            webRtcClient?.stopVideo()
            webRtcClient?.setMicEnabled(false)
            Restreamer.setHasVideo(false)
            // La pantalla de la emisión directa no pasa a la llamada (Android pide permiso otra vez).
            val wasScreen = s.activeSource == VideoSource.SCREEN
            stateFlow.value = s.copy(guestMode = true, paused = false, backMacro = false,
                activeSource = if (wasScreen) VideoSource.NONE else s.activeSource)
            if (wasScreen) GuestCall.notice("Al entrar tu invitado se ha dejado de compartir la pantalla: toca 🖥️ para volver a hacerlo")
            if (s.paused || s.privateCall) webRtcClient?.setPaused(false)
            val camera = s.activeSource == VideoSource.FRONT_CAMERA || s.activeSource == VideoSource.BACK_CAMERA
            GuestCall.publish(front, s.micEnabled, camera)
            PodcastRecorder.onLiveGuests() // si se graba un podcast, con la voz de todos
        } else if (n == 0 && guestHandoff != null) {
            // Se ha ido el último invitado: vuelta a la emisión normal.
            GuestCall.setTogether(false) // sin nadie más, el sonido vuelve a este móvil
            guestHandoff = null
            GuestCall.unpublish {
                GuestCall.leave()
                signalingClient?.sendLivekitLeave()
                val now = stateFlow.value
                // Sin invitados ya no hay llamada que proteger: vuelve a ser pública.
                // Si compartías la pantalla en la llamada, ese permiso ya no vale: se queda sin imagen.
                stateFlow.value = now.copy(guestMode = false, privateCall = false,
                    activeSource = if (now.activeSource == VideoSource.SCREEN) VideoSource.NONE else now.activeSource)
                if (!now.isRunning) return@unpublish
                PodcastRecorder.stopMix() // el podcast vuelve al micro de la emisión
                if (now.privateCall) applyPrivatePause()
                webRtcClient?.setMicEnabled(now.micEnabled)
                // La cámara que estaba en LiveKit (frontal o trasera) vuelve a la emisión normal.
                if (now.activeSource == VideoSource.FRONT_CAMERA || now.activeSource == VideoSource.BACK_CAMERA) {
                    switchSource(now.activeSource)
                }
                Restreamer.setMicMuted(!now.micEnabled)
                broadcastState()
            }
        }
    }

    // --- Modo conversación ---------------------------------------------------------
    val conversationState = MutableStateFlow(ConversationState())
    private var conversationClient: ConversationClient? = null

    /** Contexto gráfico del motor WebRTC, para pintar la imagen del otro. */
    /** El motor WebRTC de la emisión en marcha (para el podcast), o null. */
    fun currentWebRtc(): WebRtcClient? = webRtcClient

    fun eglContext(): org.webrtc.EglBase.Context? = try { webRtcClient?.eglContext() } catch (e: Exception) { null }

    /**
     * Empieza a ver y oír DENTRO de la app la emisión de otra persona (su enlace),
     * con el cancelador de eco activado para que no se forme acople. Solo con la
     * emisión propia ya en marcha. Devuelve un mensaje de error, o null si arranca.
     */
    fun startConversation(linkText: String): String? {
        val client = webRtcClient
        if (!stateFlow.value.isRunning || client == null) return "Primero inicia tu transmisión."
        if (ConversationClient.isInsecureLink(linkText)) {
            return "Ese enlace no va cifrado (empieza por http://). Pide uno que empiece por https://."
        }
        val (server, room, password) = ConversationClient.parseLink(linkText)
            ?: return "Eso no parece un enlace de QuickStream."
        if (room == sessionRoom) return "Ese es tu propio enlace: pega el de la otra persona."
        stopConversation()
        client.setEchoCancellation(true)
        lateinit var conv: ConversationClient
        conv = ConversationClient(client, server, room, password, object : ConversationClient.Listener {
            override fun onStatus(text: String, connected: Boolean) {
                if (conversationClient !== conv) return
                conversationState.value = conversationState.value.copy(status = text, connected = connected)
            }
            override fun onRemoteVideo(track: org.webrtc.VideoTrack?) {
                if (conversationClient !== conv) return
                conversationState.value = conversationState.value.copy(remoteVideo = track)
            }
            override fun onRemoteState(hasVideo: Boolean, hasAudio: Boolean) {
                if (conversationClient !== conv) return
                conversationState.value = conversationState.value.copy(remoteHasVideo = hasVideo, remoteHasAudio = hasAudio)
            }
        })
        conversationClient = conv
        conversationState.value = ConversationState(active = true, room = room, status = "Conectando…")
        conv.start()
        return null
    }

    fun setConversationMuted(muted: Boolean) {
        val conv = conversationClient ?: return
        conv.setMuted(muted)
        conversationState.value = conversationState.value.copy(remoteMuted = muted)
    }

    fun stopConversation() {
        val conv = conversationClient ?: return
        conversationClient = null
        conversationState.value = ConversationState()
        conv.stop()
        webRtcClient?.setEchoCancellation(false)
    }
    // Se incrementa en cada start()/stop(): si una consulta TURN todavía en vuelo
    // (ver fetchTurnIceServers) responde tarde, comparando este número se sabe si
    // sigue hablando de LA MISMA emisión o si ya se paró/arrancó otra mientras
    // tanto — evita que una respuesta tardía pise un estado más nuevo.
    private var startGeneration = 0

    // --- Reconexión automática de la señalización ---------------------------
    // Si el WebSocket con el servidor se corta en plena emisión (microcorte de red,
    // el proxy lo cierra...), NO se para la emisión: el vídeo sigue llegando a los
    // espectadores por su conexión directa. Solo se reconecta la señalización, con
    // el token que dio el servidor, para retomar la sala exactamente donde estaba.
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sessionServerUrl = ""
    private var sessionRoom = ""
    private var sessionPassword = ""
    private var sessionOwnerSecret: String? = null
    private var hostToken: String? = null
    // Donde se guarda el token de la sala, para poder retomarla si la app se
    // cierra sin despedirse del servidor (ver startAfterTurnLookup).
    private var prefs: android.content.SharedPreferences? = null
    // true en cuanto el servidor ha aceptado esta emisión al menos una vez: a
    // partir de ahí, un corte se reintenta; antes (fallo al conectar de primeras)
    // se informa del error y se para, como siempre.
    private var everLive = false
    private var reconnectAttempt = 0
    private var reconnectPending = false

    fun start(
        context: Context,
        serverUrl: String,
        room: String,
        password: String,
        source: VideoSource,
        micEnabled: Boolean,
        projectionData: Intent?,
        overlay: OverlayCamera = OverlayCamera.NONE
    ) {
        // stop() vacía la llamada pendiente: la de 👥 Amigos (callFriendWhenLive) se guarda
        // antes de arrancar, así que se conserva para que suene al quedar en directo.
        val pendingCall = queuedCall
        val pendingStart = startingForCall
        stop()
        queuedCall = pendingCall
        startingForCall = pendingStart

        chatMessages.value = emptyList() // sala/emisión nueva = chat nuevo, sin arrastrar el anterior

        val appContext = context.applicationContext
        guestContext = appContext
        Profile.init(appContext)
        prefs = appContext.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
        val viewerUrl = buildViewerUrl(serverUrl, room)
        stateFlow.value = BroadcastState(
            isRunning = true, isLive = false, statusText = "Conectando…", viewerUrl = viewerUrl,
            activeSource = source, micEnabled = micEnabled
        )

        val generation = ++startGeneration
        // La consulta al servidor por si hay TURN configurado (ver
        // /turn-credentials en server.js) es una llamada de red: va en un hilo de
        // fondo para no bloquear el hilo principal. Cámara/WebRTC sí necesitan
        // seguir tocándose desde el hilo principal como siempre (por eso
        // startAfterTurnLookup vuelve a Dispatchers.Main antes de continuar).
        val ownerSecret = prefs?.let { RoomIds.secretFor(it, room) }
        CoroutineScope(Dispatchers.IO).launch {
            val extraIceServers = fetchTurnIceServers(serverUrl, room, ownerSecret)
            withContext(Dispatchers.Main) {
                if (generation != startGeneration) return@withContext // ya no es la emisión actual
                startAfterTurnLookup(
                    appContext, serverUrl, room, password, source, micEnabled, projectionData, extraIceServers, overlay
                )
            }
        }
    }

    private fun startAfterTurnLookup(
        appContext: Context,
        serverUrl: String,
        room: String,
        password: String,
        source: VideoSource,
        micEnabled: Boolean,
        projectionData: Intent?,
        extraIceServers: List<PeerConnection.IceServer>,
        overlay: OverlayCamera
    ) {
        val client = WebRtcClient(appContext, object : WebRtcClient.Listener {
            override fun onLocalIceCandidate(viewerId: String, candidate: org.webrtc.IceCandidate) {
                signalingClient?.sendCandidate(viewerId, candidate)
            }
            override fun onLocalOffer(viewerId: String, sdp: String) {
                signalingClient?.sendOffer(viewerId, sdp)
            }
        }, extraIceServers)
        webRtcClient = client
        client.onLocalVideoChanged = { track, isCamera -> localPreview.value = LocalPreview(track, isCamera) }
        // Si el móvil ya viene caliente, se empieza directamente con la calidad rebajada.
        client.setThermalStatus(thermalStatus)

        try {
            client.initialize()
            // Si se está grabando un podcast, pasa a tomar el sonido de aquí.
            PodcastRecorder.onWebRtcReady(client)
            when (source) {
                VideoSource.SCREEN -> {
                    if (projectionData == null) throw IllegalStateException("Falta el permiso de captura de pantalla")
                    client.startScreenCapture(projectionData, overlay)
                    stateFlow.value = stateFlow.value.copy(screenOverlay = client.screenOverlay)
                }
                VideoSource.FRONT_CAMERA -> client.startCameraCapture(true)
                VideoSource.BACK_CAMERA -> client.startCameraCapture(false)
                // El vídeo es opcional, igual que el micrófono: se puede emitir solo
                // audio desde el principio, sin arrancar ninguna cámara/pantalla.
                VideoSource.NONE -> { /* sin vídeo */ }
            }
            client.setMicEnabled(micEnabled)
            // Si YouTube/Twitch están encendidos, empiezan a recibir la emisión ya.
            Restreamer.init(appContext)
            Restreamer.onBroadcastStarted(client, hasSound(stateFlow.value), source != VideoSource.NONE)
        } catch (e: Exception) {
            // La captura no ha llegado a arrancar bien: no dejamos nada a medias
            // encendido (cámara/micrófono) sin ningún motivo. Se registra también en
            // Logcat (antes solo quedaba el mensaje en pantalla) para poder diagnosticar
            // fallos futuros sin depender de leer el texto de estado de la app.
            Log.e(TAG, "Fallo al iniciar la captura (fuente=$source)", e)
            stopInternal("No se pudo iniciar la captura: ${e.message}")
            return
        }

        sessionServerUrl = serverUrl
        sessionRoom = room
        sessionPassword = password
        sessionOwnerSecret = prefs?.let { RoomIds.secretFor(it, room) }
        // Si esta misma sala se quedó abierta en el servidor (la app se cerró o se
        // reinstaló sin despedirse, y el servidor la guarda 30 s por si vuelve), se
        // retoma con su token en vez de chocar con "la sala ya tiene una emisión".
        val savedToken = prefs?.getString("hostToken_$room", null)
        hostToken = savedToken
        everLive = false
        reconnectAttempt = 0
        reconnectPending = false
        connectSignaling(resumeToken = savedToken)
    }

    /**
     * Abre (o vuelve a abrir, tras un corte) la conexión con el servidor de
     * señalización. Con [resumeToken] se pide retomar la sala tal cual estaba.
     */
    private fun connectSignaling(resumeToken: String?) {
        // "thisClient" nos permite, dentro de los callbacks (que llegan más tarde, de forma
        // asíncrona), comprobar que seguimos hablando de ESTA sesión de señalización y no de
        // una anterior ya cerrada — evita que un mensaje tardío de una conexión vieja toque
        // por error el estado de una emisión nueva que ya se haya iniciado mientras tanto.
        lateinit var thisClient: SignalingClient
        thisClient = SignalingClient(sessionServerUrl, sessionRoom, sessionPassword, resumeToken, sessionOwnerSecret, object : SignalingListener {
            override fun onHostReady(viewerCount: Int, token: String?, resumed: Boolean, viewers: List<String>, uploadToken: String) {
                if (signalingClient !== thisClient) return
                chatUploadToken = uploadToken
                hostToken = token
                prefs?.edit()?.putString("hostToken_$sessionRoom", token)?.apply()
                everLive = true
                reconnectAttempt = 0
                val client = webRtcClient
                val count: Int
                if (resumed && client != null) {
                    // Sala retomada: cuadramos las conexiones que ya tenemos con la
                    // lista actual del servidor. Los que siguen, siguen viendo sin
                    // corte; se cierran los que se fueron durante el corte y se
                    // conecta a los que entraron mientras tanto.
                    val existing = client.viewerIds()
                    existing.filter { it !in viewers }.forEach { client.closeViewer(it) }
                    // La de LiveKit no la repara nadie al otro lado: si se rompió en el corte, se rehace.
                    if (WebRtcClient.RELAY_ID in existing && WebRtcClient.RELAY_ID in viewers && !client.relayHealthy) connectViewer(WebRtcClient.RELAY_ID)
                    viewers.filter { it !in existing }.forEach { connectViewer(it) }
                    count = viewerCount
                    viewers.filter { it != WebRtcClient.RELAY_ID }.forEach { Profile.viewerJoined(it) }
                } else {
                    // Sala nueva (o la anterior ya caducó en el servidor): se empieza
                    // de cero. Cada espectador llega después con su "viewer-joined",
                    // que es quien suma al contador.
                    client?.closeAllViewers()
                    count = 0
                }
                stateFlow.value = stateFlow.value.copy(
                    isRunning = true, isLive = true, statusText = "En directo", viewerCount = count, error = null
                )
                // Por si algo cambió (micro/fuente) mientras estábamos desconectados.
                if (resumed) broadcastState()
                startingForCall = false
                queuedCall?.let { f -> queuedCall = null; callFriend(f); callStatus.tryEmit(f.id to "calling") }
            }
            override fun onViewerCount(count: Int) {
                if (signalingClient !== thisClient) return
                stateFlow.value = stateFlow.value.copy(viewerCount = count)
            }
            override fun onViewerMedia(viewerId: String, on: Boolean) {
                if (signalingClient !== thisClient) return
                if (on) connectViewer(viewerId) else webRtcClient?.closeViewer(viewerId)
            }
            override fun onViewerJoined(viewerId: String, relayed: Boolean) {
                if (signalingClient !== thisClient) return
                if (relayed) sendStateTo(viewerId) else connectViewer(viewerId)
                Profile.viewerJoined(viewerId)
                stateFlow.value = stateFlow.value.copy(viewerCount = stateFlow.value.viewerCount + 1)
            }
            override fun onViewerLeft(viewerId: String) {
                if (signalingClient !== thisClient) return
                webRtcClient?.closeViewer(viewerId)
                stateFlow.value = stateFlow.value.copy(viewerCount = maxOf(0, stateFlow.value.viewerCount - 1))
            }
            override fun onAnswer(viewerId: String, sdp: String) {
                if (signalingClient !== thisClient) return
                webRtcClient?.handleAnswer(viewerId, sdp)
            }
            override fun onRemoteCandidate(viewerId: String, candidate: IceCandidateData) {
                if (signalingClient !== thisClient) return
                webRtcClient?.handleRemoteCandidate(viewerId, candidate)
            }
            override fun onSignalingError(message: String, fatal: Boolean) {
                if (signalingClient !== thisClient) return
                if (fatal || !everLive) {
                    // Error del propio servidor (sala ocupada...) o no se llegó a
                    // conectar nunca: sin señalización no hay forma de que esto llegue
                    // a ningún espectador, así que se corta también la captura en vez
                    // de dejarla encendida indefinidamente sin ningún sitio al que emitir.
                    stopInternal(message)
                } else {
                    scheduleReconnect()
                }
            }
            override fun onSignalingClosed() {
                if (signalingClient !== thisClient) return
                if (everLive) scheduleReconnect() else stopInternal("Desconectado")
            }
            override fun onChat(id: String, viewerId: String, name: String, text: String, ts: Long, reply: ChatQuote?, image: ChatImage?, audio: ChatAudio?) {
                if (signalingClient !== thisClient) return
                appendChatMessage(
                    ChatMessage(
                        // Un servidor antiguo no manda id: se pone uno para poder pintarlo.
                        id = id.ifEmpty { newChatId() },
                        fromHost = false, name = name, text = text, ts = ts, viewerId = viewerId, reply = reply, image = image, audio = audio
                    )
                )
            }
            override fun onChatEdited(id: String, text: String) {
                if (signalingClient !== thisClient) return
                chatMessages.value = chatMessages.value.map { msg ->
                    if (msg.id == id) msg.copy(text = text, edited = true) else msg
                }
            }
            override fun onChatPreview(id: String, preview: ChatPreview?) {
                if (signalingClient !== thisClient) return
                chatMessages.value = chatMessages.value.map { msg ->
                    if (msg.id == id) msg.copy(preview = preview) else msg
                }
            }
            override fun onChatReactions(id: String, reactions: List<ChatReaction>, by: String, emoji: String) {
                if (signalingClient !== thisClient) return
                chatMessages.value = chatMessages.value.map { msg ->
                    if (msg.id != id) msg else msg.copy(
                        reactions = reactions,
                        myReaction = if (by == "host") emoji.ifEmpty { null } else msg.myReaction
                    )
                }
            }
            override fun onLivekitToken(url: String, token: String) {
                if (signalingClient !== thisClient) return
                val ctx = guestContext ?: return
                if (url.isNotEmpty() && token.isNotEmpty()) GuestCall.connect(ctx, url, token)
            }
            override fun onLivekitInvite(code: String) {
                if (signalingClient !== thisClient || code.isEmpty()) return
                val base = sessionServerUrl.trim().removeSuffix("/")
                guestInvites.tryEmit("$base/join/${java.net.URLEncoder.encode(sessionRoom, "UTF-8")}#$code")
            }
            override fun onLivekitCallStatus(callId: String, to: String, status: String) {
                if (signalingClient !== thisClient) return
                callStatus.tryEmit(to to status)
            }
            override fun onLivekitError(message: String) {
                if (signalingClient !== thisClient) return
                stateFlow.value = stateFlow.value.copy(error = message)
            }
        })
        signalingClient = thisClient
        thisClient.connect()
    }

    /** Crea la conexión WebRTC con un espectador y le dice el estado actual de vídeo/audio. */
    private fun connectViewer(viewerId: String) {
        webRtcClient?.createPeerConnectionForViewer(viewerId)
        if (viewerId != WebRtcClient.RELAY_ID) sendStateTo(viewerId)
    }

    private fun sendStateTo(viewerId: String) {
        // Al espectador que se acaba de conectar (o que ya estaba esperando)
        // hay que decirle el estado ACTUAL de vídeo/audio directamente a él —
        // si más adelante cambia, ya lo cubre broadcastState() avisando a todos.
        val s = stateFlow.value
        signalingClient?.sendState(
            hasVideo = s.activeSource != VideoSource.NONE, hasAudio = hasSound(s),
            source = s.activeSource.name, viewerId = viewerId
        )
    }

    /**
     * La señalización se ha cortado en plena emisión: se reintenta con esperas
     * crecientes (1, 2, 4, 8 s y luego cada 8 s) mientras el usuario no pulse
     * "Detener". Cámara, micrófono y las conexiones de vídeo ya abiertas con los
     * espectadores siguen funcionando mientras tanto.
     */
    private fun scheduleReconnect() {
        if (reconnectPending || !stateFlow.value.isRunning) return
        reconnectPending = true
        signalingClient?.disconnect()
        signalingClient = null
        stateFlow.value = stateFlow.value.copy(statusText = "Reconectando con el servidor…")
        val delayMs = (1000L shl minOf(reconnectAttempt, 3))
        reconnectAttempt++
        val generation = startGeneration
        mainHandler.postDelayed({
            reconnectPending = false
            if (generation != startGeneration || !stateFlow.value.isRunning) return@postDelayed
            Log.i(TAG, "Reconectando señalización (intento $reconnectAttempt)")
            connectSignaling(resumeToken = hostToken)
        }, delayMs)
    }

    /**
     * Cambia la fuente de vídeo (cámara delantera/trasera/pantalla/ninguna) EN
     * CALIENTE, SIN cortar la emisión ni pasar por el Service: la pista nueva se
     * empuja directamente a todos los espectadores ya conectados (ver
     * [WebRtcClient.pushVideoTrackToExistingSenders]).
     *
     * [VideoSource.NONE] apaga la cámara/pantalla y deja la emisión solo con
     * audio — es tan válido como apagar el micrófono ([setMicEnabled]): los
     * espectadores ya conectados se quedan sin imagen (pero siguen oyendo) sin
     * que la conexión se corte ni haga falta volver a conectar nada.
     *
     * Si se cambia A pantalla, [projectionData] tiene que venir de un permiso de
     * captura recién concedido — Android exige pedirlo de nuevo cada vez, el "token"
     * de una captura anterior no se puede reutilizar para otra nueva.
     *
     * IMPORTANTE: quien llame a esto para cambiar A o DESDE pantalla (o DESDE/A
     * ninguna fuente) debe asegurarse antes de que el tipo de servicio en primer
     * plano ya está actualizado (ver BroadcastService.ACTION_SWITCH_SOURCE) — si
     * no, Android 14+ puede matar el servicio al detectar un tipo de "foreground
     * service" no declarado a tiempo.
     */
    fun switchSource(source: VideoSource, projectionData: Intent? = null, overlay: OverlayCamera = OverlayCamera.NONE) {
        val client = webRtcClient ?: return
        if (!stateFlow.value.isRunning) return
        if (stateFlow.value.guestMode) {
            // Con invitados, la imagen la lleva LiveKit.
            when (source) {
                VideoSource.FRONT_CAMERA, VideoSource.BACK_CAMERA -> GuestCall.showCamera(source == VideoSource.FRONT_CAMERA)
                VideoSource.NONE -> { GuestCall.stopScreen(); GuestCall.setCameraEnabled(false) }
                VideoSource.SCREEN -> {
                    val before = stateFlow.value.activeSource
                    GuestCall.startScreen(projectionData ?: return) { ok ->
                        // No ha podido: vuelve el botón de antes.
                        if (!ok && stateFlow.value.guestMode) stateFlow.value = stateFlow.value.copy(activeSource = before)
                    }
                }
            }
            stateFlow.value = stateFlow.value.copy(activeSource = source)
            broadcastState()
            return
        }

        setTorch(false) // al volver a la trasera, el flash empieza apagado
        try {
            when (source) {
                VideoSource.FRONT_CAMERA -> client.startCameraCapture(true)
                VideoSource.BACK_CAMERA -> client.startCameraCapture(false)
                VideoSource.SCREEN -> {
                    if (projectionData == null) return
                    client.startScreenCapture(projectionData, overlay)
                }
                VideoSource.NONE -> client.stopVideo()
            }
            Restreamer.setHasVideo(source != VideoSource.NONE && !stateFlow.value.paused)
            Restreamer.setMicMuted(!hasSound(stateFlow.value) || stateFlow.value.paused)
            stateFlow.value = stateFlow.value.copy(
                activeSource = source, backMacro = false, error = null, screenOverlay = client.screenOverlay
            )
            broadcastState()
        } catch (e: Exception) {
            Log.e(TAG, "Fallo al cambiar de fuente (fuente=$source)", e)
            stateFlow.value = stateFlow.value.copy(error = "No se pudo cambiar de fuente: ${e.message}")
        }
    }

    /**
     * Avisa a TODOS los espectadores ya conectados de si hay vídeo y/o audio
     * saliendo ahora mismo — se llama cada vez que cambia la fuente o el
     * micrófono con la emisión ya en marcha, para que sus iconos de "sin señal"
     * se actualicen sin que tengan que recargar ni reconectar nada. Al espectador
     * que se conecta por primera vez se le informa aparte, dirigido solo a él
     * (ver el "state" que se manda dentro de onViewerJoined más arriba).
     */
    private fun broadcastState() {
        val s = stateFlow.value
        signalingClient?.sendState(
            hasVideo = s.activeSource != VideoSource.NONE && !s.paused,
            hasAudio = hasSound(s) && !s.paused,
            source = s.activeSource.name
        )
    }

    /**
     * Pausa o reanuda la emisión sin cortarla: quien mira sigue conectado y ve su aviso
     * de «sin imagen / sin sonido» hasta que se reanuda. También YouTube/Twitch.
     */
    fun setPaused(on: Boolean) {
        val client = webRtcClient ?: return
        val s = stateFlow.value
        if (!s.isRunning || s.paused == on || s.guestMode) return
        client.setPaused(on)
        Restreamer.setHasVideo(s.activeSource != VideoSource.NONE && !on)
        Restreamer.setMicMuted(!hasSound(s) || on)
        stateFlow.value = s.copy(paused = on)
        broadcastState()
    }

    /**
     * Activa o quita el modo macro de la cámara trasera, sin cortar la emisión: se
     * reabre la cámara (la lente macro si el móvil la deja usar, si no la principal
     * enfocando de cerca) y la nueva imagen se empuja en caliente a quien esté mirando.
     */
    fun setBackMacro(on: Boolean) {
        val client = webRtcClient ?: return
        val s = stateFlow.value
        if (!s.isRunning || s.activeSource != VideoSource.BACK_CAMERA || s.backMacro == on) return
        try {
            client.startCameraCapture(false, macro = on)
            stateFlow.value = stateFlow.value.copy(backMacro = on, torchOn = client.torchOn, error = null)
        } catch (e: Exception) {
            Log.e(TAG, "Fallo al cambiar el modo macro", e)
            stateFlow.value = stateFlow.value.copy(error = "No se pudo cambiar el modo macro: ${e.message}")
        }
    }

    /**
     * Pone, cambia o quita la cámara en el círculo sobre la pantalla, sin cortar la
     * emisión. Igual que al cambiar de fuente, el servicio debe haber declarado
     * antes el tipo "cámara" (ver BroadcastService.ACTION_SET_OVERLAY).
     */
    fun setScreenOverlay(overlay: OverlayCamera) {
        val client = webRtcClient ?: return
        val s = stateFlow.value
        if (!s.isRunning || s.activeSource != VideoSource.SCREEN) return
        try {
            client.setScreenOverlay(overlay)
            stateFlow.value = stateFlow.value.copy(screenOverlay = client.screenOverlay, error = null)
        } catch (e: Exception) {
            Log.e(TAG, "Fallo al poner la cámara sobre la pantalla", e)
            stateFlow.value = stateFlow.value.copy(
                screenOverlay = client.screenOverlay, error = "No se pudo abrir la cámara: ${e.message}"
            )
        }
    }

    /** true si la cámara que se está emitiendo tiene flash. */
    fun hasTorch(): Boolean = webRtcClient?.hasTorch ?: false

    /** Enciende o apaga el flash de la cámara trasera, sin cortar la emisión. */
    fun setTorch(on: Boolean) {
        val client = webRtcClient ?: return
        client.setTorch(on)
        stateFlow.value = stateFlow.value.copy(torchOn = client.torchOn)
    }

    /** true si el modo macro usa una lente macro de verdad. */
    fun macroUsesLens(): Boolean = webRtcClient?.macroUsesLens ?: false

    /** true si el modo macro actual se enfoca a mano (deslizador de enfoque). */
    fun macroManualFocus(): Boolean = webRtcClient?.macroManualFocus ?: false

    fun macroFocusPosition(): Float = webRtcClient?.macroFocusPosition ?: 0f

    fun setMacroFocusPosition(value: Float) {
        webRtcClient?.setMacroFocusPosition(value)
    }

    /** Vuelve a enfocar la cámara (en modo macro el enfoque no se mueve solo). */
    fun triggerFocus() {
        webRtcClient?.triggerFocus()
    }

    /** Zoom óptico de la cámara trasera (no afecta a la frontal ni a la pantalla). */
    fun setBackZoom(zoom: Float) {
        webRtcClient?.setBackZoom(zoom)
    }

    fun backZoom(): Float = webRtcClient?.backZoom ?: 1f

    fun backZoomRange(): ClosedFloatingPointRange<Float> = webRtcClient?.backZoomRange ?: 1f..1f

    private var thermalStatus = 0

    /**
     * Temperatura del móvil (PowerManager.THERMAL_STATUS_*), avisada por
     * BroadcastService: con el móvil caliente se baja la calidad del vídeo para que
     * el sistema no cierre la app por sobrecalentamiento (ver WebRtcClient.setThermalStatus).
     */
    fun setThermalStatus(status: Int) {
        thermalStatus = status
        webRtcClient?.setThermalStatus(status)
    }

    fun setMicEnabled(enabled: Boolean) {
        if (stateFlow.value.guestMode) {
            GuestCall.setMicEnabled(enabled)
            stateFlow.value = stateFlow.value.copy(micEnabled = enabled)
            return
        }
        webRtcClient?.setMicEnabled(enabled)
        stateFlow.value = stateFlow.value.copy(micEnabled = enabled)
        Restreamer.setMicMuted(!hasSound(stateFlow.value) || stateFlow.value.paused)
        broadcastState()
    }

    /**
     * Manda un mensaje del anfitrión a todo el chat compartido (lo ven todos los
     * espectadores conectados, igual que en watch.html). Se añade también al
     * historial local de inmediato — no hace falta esperar a que "vuelva" del
     * servidor, a diferencia de los mensajes de los espectadores.
     * [replyTo]: mensaje al que responde, que se verá citado. [image] y [audio]: ya subidos
     * con [uploadChatImage] y [uploadChatAudio].
     */
    fun sendChat(text: String, replyTo: ChatMessage? = null, image: ChatImage? = null, audio: ChatAudio? = null) {
        val trimmed = text.trim()
        if ((trimmed.isEmpty() && image == null && audio == null) || !stateFlow.value.isRunning) return
        val id = newChatId()
        // Tal como está ahora: puede haberse editado mientras se escribía la respuesta.
        val quoted = replyTo?.let { r -> chatMessages.value.firstOrNull { it.id == r.id } ?: r }
        signalingClient?.sendChat(id, trimmed, quoted?.id, image, audio)
        appendChatMessage(
            ChatMessage(
                id = id, fromHost = true, name = "Anfitrión", text = trimmed, ts = System.currentTimeMillis(),
                reply = quoted?.let { ChatQuote(it.id, it.fromHost, it.name, it.quoteText) },
                image = image, audio = audio
            )
        )
    }

    /**
     * Reacciona a un mensaje; repetir el mismo emoji lo quita. No se pinta nada
     * aquí: el servidor contesta con el recuento (ver onChatReactions).
     */
    fun reactToChat(message: ChatMessage, emoji: String) {
        signalingClient?.sendReaction(message.id, if (message.myReaction == emoji) "" else emoji)
    }

    /** Edita un mensaje propio. Se cambia en pantalla cuando el servidor lo confirma (onChatEdited). */
    fun editChat(message: ChatMessage, text: String) {
        val trimmed = text.trim()
        if (!message.fromHost || (trimmed.isEmpty() && message.image == null) || trimmed == message.text) return
        signalingClient?.sendChatEdit(message.id, trimmed)
    }

    // Clave que da el servidor en cada conexión para subir fotos y audios al chat.
    private var chatUploadToken = ""

    /** Sube una foto al servidor para mandarla en un mensaje. Lanza [ChatUploadException] si no puede. */
    suspend fun uploadChatImage(image: OutgoingImage): ChatImage {
        val id = uploadChatFile("/chat-image", "image/jpeg", image.jpeg, "la foto")
        return ChatImage("/chat-image/$id", image.width, image.height)
    }

    /** Lo mismo, con un audio en M4A. */
    suspend fun uploadChatAudio(m4a: ByteArray, seconds: Int): ChatAudio =
        ChatAudio("/chat-audio/${uploadChatFile("/chat-audio", "audio/mp4", m4a, "el audio")}", seconds)

    private suspend fun uploadChatFile(path: String, type: String, data: ByteArray, what: String): String {
        val token = chatUploadToken
        val failed = "No se pudo enviar $what. Inténtalo otra vez."
        if (token.isEmpty()) throw ChatUploadException("El servidor es antiguo y no lo admite. Hay que actualizarlo.")
        val base = sessionServerUrl.trim().removeSuffix("/")
        return withContext(Dispatchers.IO) {
            val conn = java.net.URL("$base$path").openConnection() as java.net.HttpURLConnection
            try {
                conn.connectTimeout = 8000
                conn.readTimeout = 20000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", type)
                conn.setRequestProperty("X-QuickStream-Upload", token)
                conn.setFixedLengthStreamingMode(data.size)
                conn.outputStream.use { it.write(data) }
                val code = conn.responseCode
                if (code == 429) throw ChatUploadException("Has mandado muchos archivos seguidos. Espera un minuto.")
                if (code != 200) throw ChatUploadException(failed)
                JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).getString("id")
            } catch (e: org.json.JSONException) {
                throw ChatUploadException(failed)
            } catch (e: java.io.IOException) {
                throw if (e is ChatUploadException) e else ChatUploadException(failed)
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Dirección completa del audio de un mensaje, o null si no es válida. */
    fun chatAudioUrl(audio: ChatAudio): String? {
        if (!CHAT_AUDIO.matches(audio.path)) return null
        return sessionServerUrl.trim().removeSuffix("/") + audio.path
    }
    private val CHAT_AUDIO = Regex("/chat-audio/[0-9a-f]{32}")

    /** Dirección completa de la foto de un mensaje, o null si no es válida. */
    fun chatImageUrl(image: ChatImage): String? {
        if (!CHAT_IMAGE.matches(image.path)) return null
        return sessionServerUrl.trim().removeSuffix("/") + image.path
    }
    private val CHAT_IMAGE = Regex("/chat-image/[0-9a-f]{32}")

    /** Dirección completa de la foto de una previsualización, o null si no tiene. */
    fun previewImageUrl(preview: ChatPreview): String? {
        if (!PREVIEW_IMAGE.matches(preview.image)) return null
        return sessionServerUrl.trim().removeSuffix("/") + preview.image
    }
    private val PREVIEW_IMAGE = Regex("/preview-image/[0-9a-f]{32}")

    /** Identificador de mensaje con el formato que acepta el servidor: 16 cifras hexadecimales. */
    private fun newChatId() = java.util.UUID.randomUUID().toString().replace("-", "").take(16)

    private val hiddenAuthors = mutableSetOf<String>()

    /** Oculta lo que ha escrito esa persona en este directo y lo que escriba después. */
    fun hideChatAuthor(viewerId: String) {
        hiddenAuthors += viewerId
        chatMessages.value = chatMessages.value.map { if (it.viewerId == viewerId) Safety.masked(it) else it }
    }

    private fun appendChatMessage(msg: ChatMessage) {
        if (msg.viewerId in hiddenAuthors) return
        val updated = (chatMessages.value + msg)
        chatMessages.value = if (updated.size > MAX_CHAT_MESSAGES) updated.takeLast(MAX_CHAT_MESSAGES) else updated
    }

    /** Parada "normal": vacía el estado por completo, sin mensaje de error. */
    fun stop() = stopInternal(null)

    /**
     * Libera cámara/micrófono/señalización, igual que [stop], pero dejando un mensaje de
     * error visible en el estado final en vez de dejarlo en blanco — para los casos en los
     * que la emisión se corta sola (fallo de red, sala ocupada, etc.) y el usuario necesita
     * saber por qué ha dejado de estar "en directo".
     */
    private fun stopInternal(errorMessage: String?) {
        queuedCall = null
        startingForCall = false
        // Invalida cualquier consulta TURN todavía en vuelo de un start() anterior
        // (ver comentario en startGeneration) — si responde después de esto, su
        // comprobación de generación fallará y no hará nada.
        startGeneration++
        if (errorMessage != null) {
            // Traza con pila de llamada para saber, en Logcat, DESDE DÓNDE se ha
            // disparado una parada con error (señalización, captura, etc.) sin tener
            // que adivinarlo solo por el texto del mensaje.
            Log.w(TAG, "stopInternal con error: $errorMessage", Exception("stack trace informativo"))
        }
        mainHandler.removeCallbacksAndMessages(null)
        // La conversación usa el mismo motor WebRTC: se cierra antes de liberarlo.
        stopConversation()
        guestHandoff = null
        GuestCall.leave()
        reconnectPending = false
        everLive = false
        hostToken = null
        // Al terminar de verdad (con despedida al servidor) ya no hay nada que retomar.
        if (signalingClient != null) prefs?.edit()?.remove("hostToken_$sessionRoom")?.apply()
        signalingClient?.disconnect(bye = true)
        signalingClient = null
        // Antes de soltar WebRTC: el reenvío usa su contexto gráfico y su micrófono.
        Restreamer.onBroadcastStopped()
        val hadWebRtc = webRtcClient != null
        webRtcClient?.release()
        webRtcClient = null
        if (hadWebRtc) PodcastRecorder.onWebRtcReleased()
        localPreview.value = LocalPreview(null, false)
        stateFlow.value = if (errorMessage != null) BroadcastState(error = errorMessage) else BroadcastState()
    }

    fun buildViewerUrl(serverUrl: String, room: String): String {
        val base = serverUrl.trim().removeSuffix("/")
        return "$base/watch/${java.net.URLEncoder.encode(room, "UTF-8")}"
    }

    /**
     * Pregunta al propio servidor de señalización (endpoint /turn-credentials,
     * ver server.js) si tiene un servidor TURN configurado (Cloudflare Realtime).
     * Solo STUN (lo que ya llevaba WebRtcClient de fábrica) sirve únicamente si
     * se consigue conexión DIRECTA entre el móvil y quien mira — en redes con NAT
     * restrictivo (datos móviles, wifis corporativas) eso puede no llegar a pasar
     * nunca, y entonces no se ve ni se oye nada aunque todo lo demás vaya bien.
     * Llamada de red BLOQUEANTE a propósito: se invoca desde Dispatchers.IO en
     * [start], nunca desde el hilo principal. Ante cualquier fallo (sin
     * conexión, servidor sin TURN configurado, timeout...) devuelve la lista
     * vacía — nunca bloquea ni corta el arranque de la emisión por esto, sigue
     * funcionando solo con STUN igual que antes.
     */
    private fun fetchTurnIceServers(
        serverUrl: String,
        room: String,
        ownerSecret: String?
    ): List<PeerConnection.IceServer> {
        // El servidor solo da TURN a quien demuestra ser el dueño de la sala.
        if (ownerSecret == null) return emptyList()
        return try {
            val base = serverUrl.trim().removeSuffix("/")
            val url = java.net.URL("$base/turn-credentials")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            try {
                val payload = JSONObject().put("room", room).put("owner", ownerSecret).toString()
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in 200..299) return emptyList()
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                parseIceServers(body)
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudieron obtener credenciales TURN (se sigue solo con STUN): ${e.message}")
            emptyList()
        }
    }

    private fun parseIceServers(body: String): List<PeerConnection.IceServer> {
        val arr = JSONObject(body).optJSONArray("iceServers") ?: return emptyList()
        val result = mutableListOf<PeerConnection.IceServer>()
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val urls = mutableListOf<String>()
            when (val u = entry.opt("urls")) {
                is JSONArray -> for (j in 0 until u.length()) urls.add(u.getString(j))
                is String -> urls.add(u)
            }
            if (urls.isEmpty()) continue
            val builder = PeerConnection.IceServer.builder(urls)
            entry.optString("username", "").takeIf { it.isNotEmpty() }?.let { builder.setUsername(it) }
            entry.optString("credential", "").takeIf { it.isNotEmpty() }?.let { builder.setPassword(it) }
            result.add(builder.createIceServer())
        }
        return result
    }
}
