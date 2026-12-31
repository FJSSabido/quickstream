package com.quickstream.app

import android.content.Context
import android.os.Build
import android.util.Log
import io.livekit.android.AudioOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.VideoQuality
import io.livekit.android.room.track.VideoTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private const val TAG = "GuestCall"

/** Una persona en la cuadrícula: el anfitrión (este móvil) o un invitado. */
data class GuestTile(
    val identity: String,
    val name: String,
    val isLocal: Boolean,
    val video: VideoTrack?,
    val micOn: Boolean,
    val camOn: Boolean = true,
    /** Lo que se ve es su pantalla, no su cámara. */
    val screen: Boolean = false,
    /** Por dónde ha entrado: [host, quien le invitó…]. Vacío en quien emite o graba. */
    val path: List<String> = emptyList(),
)

/** Quién puede expulsar a quién y quién cae con él: las mismas reglas que server/livekit.js. */
object CallTree {
    fun canExpel(by: String, t: GuestTile) = !t.isLocal && by.isNotEmpty() && by in t.path

    /** Los que saldrán si [by] expulsa a [target]: él, quien le invitó y los que entraron por ellos. */
    fun affected(tiles: List<GuestTile>, by: String, target: GuestTile): List<GuestTile> {
        val inviter = target.path.lastOrNull()
        val root = if (inviter == null || inviter == by || inviter == "host") target.identity else inviter
        return tiles.filter { it.identity == root || root in it.path }
    }
}

/**
 * Cuánta calidad pedir a los demás. LiveKit manda a cada persona el vídeo de todas las otras,
 * así que lo repartido crece con el cuadrado de la gente. Desde 4, con recuadros pequeños,
 * basta con 360p: gasta casi cuatro veces menos datos y alivia al móvil. Lo mismo hacen
 * watch.html y join.html (SMALL_FROM).
 */
object CallQuality {
    const val SMALL_FROM = 4

    /** [people]: todas las personas de la llamada, contando la de este móvil. */
    fun of(people: Int): VideoQuality = if (people >= SMALL_FROM) VideoQuality.MEDIUM else VideoQuality.HIGH
}

data class GuestCallState(
    /** Dentro de la sala de LiveKit (escuchando, aunque aún no haya invitados). */
    val connected: Boolean = false,
    /** La cámara y el micro de este móvil salen por LiveKit (hay invitados). */
    val publishing: Boolean = false,
    val tiles: List<GuestTile> = emptyList(),
    val error: String? = null,
    /** Quien emite ha hecho la llamada privada (solo la veis los invitados). */
    val privateMode: Boolean = false,
    /** Te han expulsado de la llamada. */
    val expelled: Boolean = false,
    /** «Estamos juntos»: este móvil no recoge ni saca sonido, solo la imagen (ver [GuestCall.setTogether]). */
    val together: Boolean = false,
    /** Este móvil está compartiendo su pantalla en la llamada. */
    val screen: Boolean = false,
) {
    val guestCount: Int get() = tiles.count { !it.isLocal }
}

/**
 * Directo con invitados. Mientras no hay nadie invitado, la emisión va como siempre
 * (directa a cada espectador, ver WebRtcClient). Al crear la primera invitación este
 * móvil entra en la sala de LiveKit solo para escuchar; cuando entra el primer
 * invitado, la cámara y el micro pasan a LiveKit (BroadcastEngine suelta los suyos)
 * y todos —invitados y espectadores de la web— ven la cuadrícula. Cuando se va el
 * último invitado, se vuelve a la emisión normal.
 *
 * LiveKit trae su propio motor WebRTC (paquete livekit.org.webrtc), independiente del
 * que usa el resto de la app.
 */
object GuestCall {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var room: Room? = null
    private var eventsJob: Job? = null
    private var frontCamera = true

    private val _state = MutableStateFlow(GuestCallState())

    /** Avisos para enseñar en pantalla: quién entra o sale de la llamada y los cortes. */
    val notices = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
    fun notice(text: String) { Log.i(TAG, text); notices.tryEmit(text) }
    val state: StateFlow<GuestCallState> = _state

    /** Avisa a BroadcastEngine cuando cambia el número de invitados (para el relevo). */
    var onGuestCountChanged: ((Int) -> Unit)? = null

    val currentRoom: Room? get() = room

    /**
     * Copia del sonido de cada persona de la sala (este móvil incluido), para grabar
     * el podcast con amigos. Llega en hilos de WebRTC: (quién, pcm, bits, Hz, canales, muestras).
     */
    @Volatile var audioTap: ((String, java.nio.ByteBuffer, Int, Int, Int, Int) -> Unit)? = null
    /** En un podcast, tu voz sin el eco de los demás: (pcm mono, Hz). La copia directa del micro lo llevaría. */
    @Volatile var micTap: ((ShortArray, Int) -> Unit)? = null
    /**
     * Copia de lo que capta el micro de este móvil, para un audio del chat (ver
     * ChatVoiceRecorder): (pcm, bits, Hz, canales, muestras). Tras cambiarla, [refreshAudioTap].
     */
    @Volatile var localAudioTap: ((java.nio.ByteBuffer, Int, Int, Int, Int) -> Unit)? = null
    private var localSink: Pair<io.livekit.android.room.track.AudioTrack, livekit.org.webrtc.AudioTrackSink>? = null

    private fun syncLocalSink(r: Room?) {
        val want = if (localAudioTap == null) null
            else r?.localParticipant?.getTrackPublication(Track.Source.MICROPHONE)?.track as? io.livekit.android.room.track.AudioTrack
        val have = localSink
        if (have?.first === want) return
        if (have != null) {
            try { have.first.removeSink(have.second) } catch (e: Exception) { }
            localSink = null
        }
        if (want == null) return
        val sink = livekit.org.webrtc.AudioTrackSink { buf, bits, rate, ch, frames, _ ->
            localAudioTap?.invoke(buf, bits, rate, ch, frames)
        }
        try { want.addSink(sink); localSink = want to sink } catch (e: Exception) { Log.w(TAG, "audio del chat", e) }
    }

    private val audioSinks = mutableMapOf<String, Pair<io.livekit.android.room.track.AudioTrack, livekit.org.webrtc.AudioTrackSink>>()

    /** Engancha (o suelta) la copia del sonido de las pistas de audio que haya ahora. */
    private fun syncAudioSinks(r: Room) {
        syncLocalSink(r)
        val want = mutableMapOf<String, io.livekit.android.room.track.AudioTrack>()
        if (audioTap != null) {
            if (!podcast) (r.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track as? io.livekit.android.room.track.AudioTrack)
                ?.let { want["local"] = it }
            for (p in r.remoteParticipants.values) {
                val id = p.identity?.value ?: continue
                (p.getTrackPublication(Track.Source.MICROPHONE)?.track as? io.livekit.android.room.track.AudioTrack)
                    ?.let { want[id] = it }
            }
        }
        val gone = audioSinks.filter { (k, v) -> want[k] !== v.first }
        for ((k, v) in gone) {
            try { v.first.removeSink(v.second) } catch (e: Exception) { }
            audioSinks.remove(k)
        }
        for ((k, t) in want) {
            if (audioSinks.containsKey(k)) continue
            val sink = livekit.org.webrtc.AudioTrackSink { buf, bits, rate, ch, frames, _ ->
                // Tu copia sale directa del micro, antes de silenciarlo: callado (o en pausa), no se graba.
                if (k != "local" || (micWanted && !held)) audioTap?.invoke(k, buf, bits, rate, ch, frames)
            }
            try { t.addSink(sink); audioSinks[k] = t to sink } catch (e: Exception) { Log.w(TAG, "audio $k", e) }
        }
    }

    /** Vuelve a mirar las pistas de audio (tras activar o quitar [audioTap]). */
    fun refreshAudioTap() { room?.let { syncAudioSinks(it) } }

    /** La sala es la de un podcast: solo voz y con la calidad de una grabación (ver [PodcastSound]). */
    private var podcast = false

    fun connect(context: Context, url: String, token: String, podcast: Boolean = false,
                onConnected: (() -> Unit)? = null) {
        if (room != null) return
        this.podcast = podcast
        val r = if (podcast) LiveKit.create(
            context.applicationContext, PodcastSound.roomOptions(),
            PodcastSound.overrides { pcm, rate -> if (micWanted && !held) micTap?.invoke(pcm, rate) },
        ) else LiveKit.create(
            context.applicationContext,
            RoomOptions(adaptiveStream = false, dynacast = true),
            // El quitaecos del móvil está hecho para su propio micro: con uno externo lo hace WebRTC.
            if (ExternalMic.current == null) LiveKitOverrides() else LiveKitOverrides(audioOptions = AudioOptions(
                javaAudioDeviceModuleCustomizer = { it.setUseHardwareAcousticEchoCanceler(false) },
            )),
        )
        room = r
        appContext = context.applicationContext
        roomId = ""
        followMic = { mic: android.media.AudioDeviceInfo? ->
            audioModule(r)?.setPreferredInputDevice(mic)
            Unit
        }.also { ExternalMic.follow(it) }
        eventsJob = scope.launch {
            r.events.collect { ev ->
                when (ev) {
                    is RoomEvent.DataReceived -> {
                        // Avisos de quien emite (solo se le hace caso a él).
                        if (ev.topic == "qs" && ev.participant?.identity?.value == "host") {
                            try {
                                val m = org.json.JSONObject(String(ev.data))
                                if (m.optString("type") == "private") {
                                    _state.value = _state.value.copy(privateMode = m.optBoolean("on"))
                                }
                            } catch (e: Exception) { }
                        }
                    }
                    is RoomEvent.ParticipantConnected -> {
                        hostPrivate?.let { sendPrivate(it) } // que el recién llegado lo sepa
                        val id = ev.participant.identity?.value.orEmpty()
                        if (!id.startsWith("viewer-")) notice("${if (id == "host") "Quien emite" else displayName(ev.participant)} ha entrado en la llamada")
                        refresh()
                    }
                    is RoomEvent.ParticipantDisconnected -> {
                        val id = ev.participant.identity?.value.orEmpty()
                        if (!id.startsWith("viewer-")) notice("${if (id == "host") "Quien emite" else displayName(ev.participant)} ha salido de la llamada")
                        refresh()
                        // Se ha ido quien ponía el sonido en tu sitio: ahí ya no os oye nadie.
                        if (_state.value.together && id in near && nearTiles().isEmpty()) {
                            notice("📍 Este móvil sigue sin sonido. Toca «📍 Sin sonido» para recuperarlo.")
                        }
                    }
                    is RoomEvent.Disconnected -> {
                        val why = "${ev.reason}"
                        Log.i(TAG, "Desconectado de LiveKit: $why")
                        if (room === r) {
                            // Si no lo ha pedido este móvil, se dice el motivo (para poder arreglarlo).
                            if (why.contains("PARTICIPANT_REMOVED")) {
                                cleanup(error = "Te han expulsado de la llamada", expelled = true)
                                return@collect
                            }
                            val mine = why.contains("CLIENT_INITIATED")
                            if (!mine) notice("Se cortó la conexión con la llamada ($why)")
                            cleanup(error = if (mine) null else "Se cortó la conexión con la llamada ($why)")
                        }
                    }
                    else -> refresh()
                }
            }
        }
        scope.launch {
            try {
                r.connect(url, token)
                roomId = r.name.orEmpty().removePrefix("qs-")
                _state.value = _state.value.copy(connected = true, error = null, expelled = false)
                refresh()
                onConnected?.invoke()
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo entrar en LiveKit", e)
                if (room === r) cleanup(error = "No se pudo conectar con el directo con invitados.")
            }
        }
    }

    /** Pasa la cámara ([front] o trasera, si [camera]) y el micro de este móvil a LiveKit. */
    fun publish(front: Boolean, mic: Boolean, camera: Boolean = true) {
        val r = room ?: return
        frontCamera = front
        micWanted = mic
        scope.launch {
            try {
                val lp = r.localParticipant
                if (camera) {
                    openCamera(lp, front)
                }
                lp.setMicrophoneEnabled(mic)
                _state.value = _state.value.copy(publishing = true)
                refresh()
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo publicar en LiveKit", e)
                _state.value = _state.value.copy(error = "No se pudo abrir la cámara para el directo con invitados.")
            }
        }
    }

    private val cameras = java.util.WeakHashMap<VideoTrack, CallCamera>()

    private suspend fun openCamera(lp: io.livekit.android.room.participant.LocalParticipant, front: Boolean) {
        val camera = CallCamera()
        val t = lp.createVideoTrack("camara",
            LocalVideoTrackOptions(position = if (front) CameraPosition.FRONT else CameraPosition.BACK), camera)
        cameras[t] = camera
        t.startCapture()
        lp.publishVideoTrack(t)
    }

    /** Pinta [track] en [view]; tu propia cámara, sin la espera con la que sale hacia los demás. */
    fun show(track: VideoTrack, view: livekit.org.webrtc.VideoSink) {
        cameras[track]?.addPreview(view) ?: track.addRenderer(view)
    }

    fun hide(track: VideoTrack, view: livekit.org.webrtc.VideoSink) {
        cameras[track]?.removePreview(view) ?: track.removeRenderer(view)
    }

    /** Suelta la cámara y el micro de LiveKit (para devolvérselos a la emisión normal). */
    fun unpublish(then: () -> Unit) {
        val r = room
        if (r == null || !_state.value.publishing) { then(); return }
        scope.launch {
            try {
                val lp = r.localParticipant
                dropScreen(r)
                lp.setMicrophoneEnabled(false)
                (lp.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack)?.let { t ->
                    lp.unpublishTrack(t)
                    t.stopCapture()
                    t.dispose()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Fallo al soltar la cámara de LiveKit", e)
            }
            _state.value = _state.value.copy(publishing = false)
            refresh()
            then()
        }
    }

    /** Si quieres el micro abierto; en pausa ([setHeld]) no suena aunque lo esté. */
    @Volatile var micWanted = true
        private set
    @Volatile private var held = false

    /** Abrir el micro termina «Estamos juntos»: con sonido propio, este móvil vuelve a oír también. */
    fun setMicEnabled(on: Boolean) {
        micWanted = on
        if (on && _state.value.together) endTogether()
        applyMic()
    }

    /** Pausa: calla el micro sin olvidar cómo lo tenías. */
    fun setHeld(on: Boolean) { held = on; applyMic() }

    private fun applyMic() {
        val r = room ?: return
        if (!_state.value.publishing) return
        val on = micWanted && !held
        scope.launch {
            try { r.localParticipant.setMicrophoneEnabled(on) } catch (e: Exception) { Log.w(TAG, "micro", e) }
            refresh()
        }
    }

    // ---- «Estamos juntos» ----
    // Con dos móviles de la llamada en la misma habitación, el micro de uno recoge el
    // altavoz del otro y el sonido se acopla. En cada sitio basta un móvil con sonido:
    // los demás callan a la vez su micro y su altavoz, y siguen saliendo con su imagen.
    private var micBefore = true
    /** Quienes entraron desde tu misma red (lo dice el servidor al entrar). */
    private var near: Set<String> = emptySet()

    fun noteNear(ids: Collection<String>) { near = ids.toSet() }

    /** Los de tu misma red que siguen en la llamada. */
    fun nearTiles(): List<GuestTile> = _state.value.tiles.filter { !it.isLocal && it.identity in near }

    fun setTogether(on: Boolean) {
        if (on == _state.value.together || room == null) return
        if (on) {
            micBefore = micWanted
            _state.value = _state.value.copy(together = true)
            chooseMic(false)
            room?.let { applyVolumes(it) }
        } else {
            micWanted = micBefore
            endTogether()
            chooseMic(micBefore)
        }
    }

    private fun endTogether() {
        _state.value = _state.value.copy(together = false)
        room?.let { applyVolumes(it) }
    }

    // Quien emite lleva la cuenta de su micro en BroadcastEngine (botón y notificación).
    private fun chooseMic(on: Boolean) =
        if (BroadcastEngine.stateFlow.value.guestMode) BroadcastEngine.setMicEnabled(on) else setMicEnabled(on)

    // ---- Compartir la pantalla ----
    // Sale en tu recuadro en lugar de la cámara, que mientras tanto se suelta.
    private var appContext: Context? = null
    /** La sala de QuickStream a la que pertenece la llamada. */
    private var roomId = ""
    private var screenTrack: io.livekit.android.room.track.LocalScreencastVideoTrack? = null
    private var screenAudio: Pair<io.livekit.android.room.track.LocalAudioTrack, io.livekit.android.audio.ScreenAudioCapturer>? = null

    /** [data]: el permiso de Android. Antes, el servicio en primer plano ya tiene que estar en marcha. */
    fun startScreen(data: android.content.Intent, done: (Boolean) -> Unit = {}) {
        val r = room
        if (r == null || !_state.value.publishing || podcast) { done(false); return }
        scope.launch {
            var track: io.livekit.android.room.track.LocalScreencastVideoTrack? = null
            val ok = try {
                dropScreen(r)
                val lp = r.localParticipant
                val t = lp.createScreencastTrack("pantalla", data, lp.screenShareTrackCaptureDefaults, null) {
                    // La persona (o Android) ha cortado la captura desde fuera de la app.
                    scope.launch { if (screenTrack === track && track != null) stopScreen() }
                }
                track = t
                t.startCapture()
                val published = lp.publishVideoTrack(t, io.livekit.android.room.participant.VideoTrackPublishOptions(
                    "pantalla", lp.screenShareTrackPublishDefaults, Track.Source.SCREEN_SHARE))
                check(published && room === r) { "no se ha podido publicar" }
                screenTrack = t
                holdCamera(r, true)
                true
            } catch (e: Exception) {
                Log.w(TAG, "pantalla", e)
                track?.let { t ->
                    try { r.localParticipant.unpublishTrack(t) } catch (e: Exception) { }
                    try { t.stopCapture(); t.dispose() } catch (e: Exception) { }
                }
                notice("No se pudo compartir la pantalla")
                false
            }
            _state.value = _state.value.copy(screen = ok)
            refresh()
            done(ok)
        }
    }

    /** Deja de compartir. La cámara no se enciende sola: se elige con sus botones. */
    fun stopScreen() {
        val r = room ?: return
        if (screenTrack == null) return
        dropScreen(r)
        refresh()
        onScreenStopped?.invoke()
    }

    /** Para que quien emite apague también su botón de pantalla (ver BroadcastEngine). */
    var onScreenStopped: (() -> Unit)? = null

    private fun dropScreen(r: Room) {
        val t = screenTrack ?: return
        screenTrack = null
        syncScreenAudio(r)
        // Primero, silenciada: la retirada puede no llegar a los demás y verían un recuadro vacío.
        try {
            (r.localParticipant.getTrackPublication(Track.Source.SCREEN_SHARE)
                as? io.livekit.android.room.track.LocalTrackPublication)?.muted = true
        } catch (e: Exception) { Log.w(TAG, "pantalla", e) }
        try { r.localParticipant.unpublishTrack(t) } catch (e: Exception) { Log.w(TAG, "pantalla", e) }
        try { t.stopCapture() } catch (e: Exception) { }
        try { t.dispose() } catch (e: Exception) { }
        _state.value = _state.value.copy(screen = false)
    }

    /** Lo que suena en el móvil va con tu voz mientras compartes (Android 10 o posterior, con el micro abierto). */
    private fun syncScreenAudio(r: Room) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val screen = screenTrack
        val mic = if (screen == null) null else
            r.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track as? io.livekit.android.room.track.LocalAudioTrack
        val have = screenAudio
        if (have?.first === mic) return
        if (have != null) {
            screenAudio = null
            try { have.first.setAudioBufferCallback(null) } catch (e: Exception) { }
            try { have.second.releaseAudioResources() } catch (e: Exception) { }
        }
        if (mic == null || screen == null) return
        try {
            val capturer = io.livekit.android.audio.ScreenAudioCapturer.createFromScreenShareTrack(screen) ?: return
            mic.setAudioBufferCallback(capturer)
            screenAudio = mic to capturer
        } catch (e: Exception) { Log.w(TAG, "sonido de la pantalla", e) }
    }

    /** Suelta la cámara ([on]) o la vuelve a abrir, sin quitar su pista de la llamada. */
    private fun holdCamera(r: Room, on: Boolean) {
        val pub = r.localParticipant.getTrackPublication(Track.Source.CAMERA)
            as? io.livekit.android.room.track.LocalTrackPublication ?: return
        val t = pub.track as? LocalVideoTrack ?: return
        try {
            if (on) { pub.muted = true; t.stopCapture() } else { t.startCapture(); pub.muted = false }
        } catch (e: Exception) { Log.w(TAG, "cámara", e) }
    }

    /** Pone una de las cámaras: deja de compartir la pantalla si hacía falta y la abre si no lo estaba. */
    fun showCamera(front: Boolean) {
        val r = room ?: return
        val wasScreen = screenTrack != null
        dropScreen(r)
        val lp = r.localParticipant
        if (lp.getTrackPublication(Track.Source.CAMERA)?.track == null) {
            // Se entró en la llamada sin cámara (compartiendo pantalla o solo con voz).
            scope.launch {
                try {
                    openCamera(lp, front)
                    frontCamera = front
                } catch (e: Exception) { Log.w(TAG, "cámara", e); notice("No se pudo abrir la cámara") }
                refresh()
            }
            return
        }
        if (wasScreen) holdCamera(r, false)
        if (frontCamera != front) switchCamera(front)
        setCameraEnabled(true)
    }

    /** Pausa: los demás dejan de ver tu imagen, sea la cámara ([camera] encendida) o la pantalla. */
    fun setImageHeld(on: Boolean, camera: Boolean) {
        if (screenTrack == null) { setCameraEnabled(camera && !on); return }
        val pub = room?.localParticipant?.getTrackPublication(Track.Source.SCREEN_SHARE)
            as? io.livekit.android.room.track.LocalTrackPublication ?: return
        try { pub.muted = on } catch (e: Exception) { Log.w(TAG, "pantalla", e) }
        refresh()
    }

    fun switchCamera(front: Boolean) {
        frontCamera = front
        val r = room ?: return
        val t = r.localParticipant.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack ?: return
        try {
            t.switchCamera(position = if (front) CameraPosition.FRONT else CameraPosition.BACK)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo cambiar de cámara", e)
        }
        refresh()
    }

    val isFrontCamera: Boolean get() = frontCamera

    /** Apaga o enciende la imagen sin soltar la cámara (los demás ven 🎥 en su recuadro). */
    fun setCameraEnabled(on: Boolean) {
        val r = room ?: return
        val pub = r.localParticipant.getTrackPublication(Track.Source.CAMERA)
            as? io.livekit.android.room.track.LocalTrackPublication ?: return
        try { pub.muted = !on } catch (e: Exception) { Log.w(TAG, "cámara", e) }
        refresh()
    }

    val isCameraEnabled: Boolean
        get() = (room?.localParticipant?.getTrackPublication(Track.Source.CAMERA)
            as? io.livekit.android.room.track.LocalTrackPublication)?.muted == false

    val isMicEnabled: Boolean get() = room?.localParticipant?.isMicrophoneEnabled == true

    fun leave() {
        cleanup(error = null)
    }

    // Lado de quien emite: el modo de la llamada, que se repite a cada invitado que entra.
    private var hostPrivate: Boolean? = null

    /** Lado del invitado: lo que dijo el servidor al entrar, hasta que hable quien emite. */
    fun notePrivate(on: Boolean) {
        _state.value = _state.value.copy(privateMode = on)
    }

    /** Quien emite avisa a sus invitados de si la llamada es privada o en el directo. */
    fun setPrivate(on: Boolean) {
        hostPrivate = on
        _state.value = _state.value.copy(privateMode = on)
        sendPrivate(on)
    }

    private fun sendPrivate(on: Boolean) {
        val r = room ?: return
        val data = org.json.JSONObject().put("type", "private").put("on", on).toString().toByteArray()
        scope.launch {
            try { r.localParticipant.publishData(data, topic = "qs") } catch (e: Exception) { Log.w(TAG, "aviso privado", e) }
        }
    }

    // ---- Volumen de cada persona, solo en este móvil ----
    /** Volumen máximo: el doble del normal, para quien se oye bajo. */
    const val MAX_VOLUME = 200
    private class Volume(val percent: Int = 100, val muted: Boolean = false)
    private val volumes = mutableMapOf<String, Volume>()
    /** Lo último que se le puso a cada pista, para no repetirlo en cada aviso de la sala. */
    private val appliedVolume = mutableMapOf<String, Pair<Any, Double>>()

    fun volumeOf(identity: String): Int = volumes[identity]?.percent ?: 100
    fun isMuted(identity: String): Boolean = volumes[identity]?.muted == true

    /** Sube o baja a [identity] (0 a [MAX_VOLUME], 100 es lo normal). Mover el volumen quita el silencio. */
    fun setVolume(identity: String, percent: Int) = putVolume(identity, Volume(percent.coerceIn(0, MAX_VOLUME)))

    /** Silencia a [identity], o le devuelve el volumen que tenía. */
    fun setMuted(identity: String, muted: Boolean) = putVolume(identity, Volume(volumeOf(identity), muted))

    private fun putVolume(identity: String, v: Volume) {
        volumes[identity] = v
        room?.let { applyVolumes(it) }
    }

    // Solo cambia lo que suena aquí: ni lo que oyen los demás ni la grabación del podcast.
    private fun applyVolumes(r: Room) {
        for (p in r.remoteParticipants.values) {
            val id = p.identity?.value ?: continue
            val together = _state.value.together
            // Su voz y, si comparte pantalla desde un ordenador, lo que suena en ella.
            for ((key, source) in listOf(id to Track.Source.MICROPHONE, "$id/pantalla" to Track.Source.SCREEN_SHARE_AUDIO)) {
                // A quien nunca se le ha tocado el volumen no hace falta ponérselo.
                val v = volumes[id] ?: if (together || key in appliedVolume) Volume() else continue
                val track = p.getTrackPublication(source)?.track
                    as? io.livekit.android.room.track.RemoteAudioTrack ?: continue
                val gain = if (v.muted || together) 0.0 else v.percent / 100.0
                val last = appliedVolume[key]
                if (last != null && last.first === track && last.second == gain) continue
                try { track.setVolume(gain); appliedVolume[key] = track to gain } catch (e: Exception) { Log.w(TAG, "volumen", e) }
            }
        }
    }

    /** A quién tienes ampliado a toda la pantalla (su identidad), o null si ves a todos. */
    var focused: String? = null
        private set

    fun focus(identity: String?) {
        focused = identity
        room?.let { applyQuality(it) }
    }

    /** Llamada solo con sonido (podcast): no hay imagen que ampliar. */
    val audioOnly: Boolean get() = podcast

    /** Pide el vídeo de cada persona con la calidad que toca según cuántas sois. */
    private fun applyQuality(r: Room) {
        val everyone = CallQuality.of(_state.value.guestCount + 1)
        for (p in r.remoteParticipants.values) {
            // Con alguien ampliado, su imagen a tope y la de los demás, que no se ve, al mínimo.
            val quality = when (focused) {
                null -> everyone
                p.identity?.value -> VideoQuality.HIGH
                else -> VideoQuality.LOW
            }
            val pub = p.getTrackPublication(Track.Source.CAMERA) as? RemoteTrackPublication ?: continue
            // Si ya tiene esa calidad, el kit no vuelve a pedirla.
            try { pub.setVideoQuality(quality) } catch (e: Exception) { Log.w(TAG, "calidad", e) }
            // La pantalla de alguien, siempre nítida: suele llevar letra pequeña.
            try {
                p.trackPublications.values.filter { it.source == Track.Source.SCREEN_SHARE }
                    .forEach { (it as? RemoteTrackPublication)?.setVideoQuality(VideoQuality.HIGH) }
            } catch (e: Exception) { Log.w(TAG, "calidad", e) }
        }
    }

    private var followMic: ((android.media.AudioDeviceInfo?) -> Unit)? = null

    /** LiveKit no deja elegir el micro desde fuera: se coge su módulo de audio, que sí puede. */
    private fun audioModule(r: Room): livekit.org.webrtc.audio.JavaAudioDeviceModule? = try {
        Room::class.java.getDeclaredField("audioDeviceModule").apply { isAccessible = true }
            .get(r) as? livekit.org.webrtc.audio.JavaAudioDeviceModule
    } catch (e: Exception) { null }.also { if (it == null) Log.w(TAG, "Sin acceso al micro de la llamada") }

    private fun cleanup(error: String?, expelled: Boolean = false) {
        followMic?.let { ExternalMic.unfollow(it) }
        followMic = null
        val r = room
        val shared = screenTrack != null
        r?.let { dropScreen(it) }
        room = null
        if (shared) onScreenStopped?.invoke()
        CallPeople.clear()
        focused = null
        // Se acaba la llamada estando juntos: a quien emite se le devuelve el micro, o
        // seguiría en directo sin sonido y sin saberlo.
        if (_state.value.together) { endTogether(); chooseMic(micBefore) }
        micWanted = true
        held = false
        near = emptySet()
        hostPrivate = null
        volumes.clear()
        appliedVolume.clear()
        for ((_, v) in audioSinks) { try { v.first.removeSink(v.second) } catch (e: Exception) { } }
        audioSinks.clear()
        syncLocalSink(null)
        eventsJob?.cancel()
        eventsJob = null
        try { r?.disconnect() } catch (e: Exception) { }
        try { r?.release() } catch (e: Exception) { }
        val hadGuests = _state.value.guestCount > 0
        _state.value = GuestCallState(error = error, expelled = expelled)
        if (hadGuests) onGuestCountChanged?.invoke(0)
    }

    private fun refresh() {
        val r = room ?: return
        val before = _state.value.guestCount
        val tiles = mutableListOf<GuestTile>()
        val lp = r.localParticipant
        syncScreenAudio(r)
        if (_state.value.publishing) {
            val mine = screenTrack != null
            tiles += GuestTile(
                identity = lp.identity?.value ?: "host",
                name = "Tú",
                isLocal = true,
                // Tu propia pantalla no se pinta: se vería dentro de sí misma sin fin.
                video = if (mine) null else lp.getTrackPublication(Track.Source.CAMERA)?.track as? VideoTrack,
                micOn = lp.isMicrophoneEnabled,
                camOn = !mine && lp.getTrackPublication(Track.Source.CAMERA)?.muted == false,
                screen = mine,
            )
        }
        for (p in r.remoteParticipants.values) {
            val id = p.identity?.value ?: continue
            if (id.startsWith("viewer-")) continue // espectadores de la web: solo miran
            val shared = p.trackPublications.values.firstOrNull {
                it.source == Track.Source.SCREEN_SHARE && it.track is VideoTrack && !it.muted // silenciada: ya no comparte
            }
            val image = shared ?: p.getTrackPublication(Track.Source.CAMERA)
            tiles += GuestTile(
                identity = id,
                name = displayName(p),
                isLocal = false,
                video = image?.track as? VideoTrack,
                micOn = p.isMicrophoneEnabled,
                camOn = image?.muted == false,
                screen = shared != null,
                path = pathOf(p),
            )
        }
        if (tiles.none { it.identity == focused }) focused = null // se ha ido: vuelven todos
        _state.value = _state.value.copy(tiles = tiles)
        appContext?.let { CallPeople.update(it, roomId, tiles.filter { t -> !t.isLocal }.map { t -> t.identity }.toSet()) }
        syncAudioSinks(r)
        applyVolumes(r)
        applyQuality(r)
        val after = _state.value.guestCount
        if (after != before) onGuestCountChanged?.invoke(after)
    }

    /** Tu identidad en la llamada ("host" si es tuya). */
    val myIdentity: String get() = room?.localParticipant?.identity?.value.orEmpty()

    // Lo firma el servidor en el permiso de cada invitado: no se puede falsear desde un móvil.
    private fun pathOf(p: Participant): List<String> = try {
        val arr = org.json.JSONObject(p.metadata ?: "{}").optJSONArray("path")
        (0 until (arr?.length() ?: 0)).map { arr!!.optString(it) }
    } catch (e: Exception) { emptyList() }

    private fun displayName(p: Participant): String =
        p.name?.takeIf { it.isNotBlank() } ?: "Invitado"
}
