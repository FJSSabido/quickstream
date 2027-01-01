package com.quickstream.app

import android.os.Handler
import android.os.Looper
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONObject
import org.webrtc.IceCandidate
import java.net.URI
import java.net.URLEncoder

/** Candidato ICE recibido desde el otro lado (formato neutro, sin depender de WebRTC). */
data class IceCandidateData(val sdpMid: String?, val sdpMLineIndex: Int, val sdp: String)

interface SignalingListener {
    /**
     * El servidor acepta a este móvil como anfitrión de la sala.
     * [token]: secreto para poder RETOMAR la sala si la conexión se corta.
     * [resumed]: true si es una reconexión que ha retomado la sala tal cual estaba
     * (los espectadores conservan su vídeo); [viewers] es entonces la lista de
     * espectadores que hay AHORA, para cuadrarla con las conexiones existentes.
     * [uploadToken]: clave para subir fotos al chat (vacía si el servidor es antiguo).
     */
    fun onHostReady(viewerCount: Int, token: String?, resumed: Boolean, viewers: List<String>, uploadToken: String)
    /** [relayed]: ve la emisión a través de LiveKit; no hay que abrirle conexión. */
    fun onViewerJoined(viewerId: String, relayed: Boolean)
    /** Cuántos espectadores hay, según el servidor. */
    fun onViewerCount(count: Int)
    /** Un espectador que ya estaba necesita ([on]) o deja de necesitar conexión directa. */
    fun onViewerMedia(viewerId: String, on: Boolean)
    fun onViewerLeft(viewerId: String)
    fun onAnswer(viewerId: String, sdp: String)
    fun onRemoteCandidate(viewerId: String, candidate: IceCandidateData)
    /** [fatal]: error del propio servidor (sala ocupada, etc.) — no tiene sentido
     *  reintentar. Si es false, es un fallo de red y el cierre llega a continuación. */
    fun onSignalingError(message: String, fatal: Boolean)
    fun onSignalingClosed()
    /** Mensaje de chat de un espectador (nunca del propio anfitrión: sus mensajes
     *  los añade la app localmente en cuanto los envía, no hace falta esperar a
     *  que vuelvan del servidor). */
    fun onChat(id: String, viewerId: String, name: String, text: String, ts: Long, reply: ChatQuote?, image: ChatImage?, audio: ChatAudio?)
    /** El autor del mensaje [id] (puede ser el propio anfitrión) le ha cambiado el texto. */
    fun onChatEdited(id: String, text: String)
    /** El servidor ha preparado (o retirado, si es null) la previsualización del enlace del mensaje [id]. */
    fun onChatPreview(id: String, preview: ChatPreview?)
    /** Alguien ([by]: "host" o un viewerId) ha puesto o quitado ([emoji] vacío) una
     *  reacción al mensaje [id]; [reactions] es el recuento completo ya actualizado. */
    fun onChatReactions(id: String, reactions: List<ChatReaction>, by: String, emoji: String)

    // --- Directo con invitados (LiveKit, ver GuestCall) ---
    /** Permiso para entrar en la sala de LiveKit de esta emisión. */
    fun onLivekitToken(url: String, token: String) {}
    /** Invitación de un solo uso lista para compartir. */
    fun onLivekitInvite(code: String) {}
    fun onLivekitError(message: String) {}
    /** Cómo va la llamada a un amigo: ringing, offline, accepted o declined. */
    fun onLivekitCallStatus(callId: String, to: String, status: String) {}
}

/**
 * Cliente WebSocket que habla con el servidor de señalización (server/server.js).
 * Solo transporta mensajes de "apretón de manos" de WebRTC (offer/answer/ICE);
 * el vídeo/audio en sí nunca pasa por aquí.
 */
class SignalingClient(
    serverUrl: String,
    room: String,
    password: String,
    resumeToken: String?,
    ownerSecret: String?,
    private val listener: SignalingListener
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client: WebSocketClient

    init {
        val wsBase = serverUrl.trim()
            .removeSuffix("/")
            .replaceFirst(Regex("^https://"), "wss://")
            .replaceFirst(Regex("^http://"), "ws://")
        val resumeParam = if (resumeToken.isNullOrEmpty()) "" else "&resume=${enc(resumeToken)}"
        // La contraseña no va en la URL (acabaría en registros de servidores y
        // proxies): se manda como primer mensaje al abrir la conexión (auth=msg).
        val uri = URI("$wsBase/ws?room=${enc(room)}&role=host&auth=msg$resumeParam")

        // El secreto de dueño va en una cabecera, no en la URL, para que no acabe
        // en los registros de proxies y servidores (ver RoomIds).
        val headers = if (ownerSecret.isNullOrEmpty()) emptyMap() else mapOf("X-QuickStream-Owner" to ownerSecret)
        client = object : WebSocketClient(uri, headers) {
            override fun onOpen(handshakedata: ServerHandshake?) {
                // Primero la contraseña; el servidor contesta con "host-ready".
                send(JSONObject().put("type", "auth").put("key", password).put("relay", true).toString())
            }

            override fun onMessage(message: String?) {
                if (message != null) handleMessage(message)
            }

            override fun onClose(code: Int, reason: String?, remote: Boolean) {
                mainHandler.post { listener.onSignalingClosed() }
            }

            override fun onError(ex: Exception?) {
                mainHandler.post { listener.onSignalingError(ex?.message ?: "Error de conexión con el servidor", false) }
            }
        }
        // Latido: cada 20 s la librería manda un "ping" al servidor y, si no recibe
        // respuesta, da la conexión por muerta y la cierra (lo que dispara la
        // reconexión automática en BroadcastEngine). Así el WebSocket nunca pasa
        // minutos en silencio — que es lo que hacía que los proxies lo cortaran — y
        // un corte real se detecta en segundos en vez de quedarse colgado.
        client.connectionLostTimeout = 20
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun connect() {
        try {
            client.connect()
        } catch (e: Exception) {
            listener.onSignalingError(e.message ?: "No se pudo conectar", false)
        }
    }

    /**
     * Cierra la conexión. Con [bye] = true avisa antes al servidor de que es una
     * parada INTENCIONADA (el usuario pulsó "Detener"), para que dé la emisión por
     * terminada en el acto en vez de esperar a una posible reconexión.
     */
    fun disconnect(bye: Boolean = false) {
        if (bye) send(JSONObject().put("type", "bye"))
        try { client.close() } catch (e: Exception) { /* ignorar */ }
    }

    private fun handleMessage(raw: String) {
        val json = try { JSONObject(raw) } catch (e: Exception) { return }
        val type = json.optString("type")
        mainHandler.post {
            when (type) {
                "host-ready" -> {
                    val arr = json.optJSONArray("viewers")
                    val viewers = if (arr == null) emptyList() else List(arr.length()) { arr.optString(it) }
                    val relay = if (json.optBoolean("relay")) listOf(WebRtcClient.RELAY_ID) else emptyList()
                    listener.onHostReady(
                        json.optInt("viewerCount", 0),
                        json.optString("token").ifEmpty { null },
                        json.optBoolean("resumed", false),
                        viewers + relay,
                        json.optString("uploadToken")
                    )
                }
                "viewer-joined" -> listener.onViewerJoined(json.optString("viewerId"), json.optBoolean("relayed"))
                "viewer-count" -> listener.onViewerCount(json.optInt("count"))
                "viewer-media" -> listener.onViewerMedia(json.optString("viewerId"), json.optBoolean("on"))
                // Muchos espectadores: LiveKit recibe una copia, como si fuera uno más, y la reparte.
                "relay" -> listener.onViewerMedia(WebRtcClient.RELAY_ID, json.optBoolean("on"))
                "viewer-left" -> listener.onViewerLeft(json.optString("viewerId"))
                "answer" -> listener.onAnswer(json.optString("viewerId"), json.optString("sdp"))
                "candidate" -> {
                    val c = json.optJSONObject("candidate") ?: return@post
                    listener.onRemoteCandidate(
                        json.optString("viewerId"),
                        IceCandidateData(
                            sdpMid = if (c.isNull("sdpMid")) null else c.optString("sdpMid"),
                            sdpMLineIndex = c.optInt("sdpMLineIndex", 0),
                            sdp = c.optString("candidate")
                        )
                    )
                }
                "error" -> listener.onSignalingError(json.optString("message", "Error del servidor"), true)
                "chat" -> listener.onChat(
                    json.optString("id"),
                    json.optString("viewerId"),
                    json.optString("name", "Invitado"),
                    json.optString("text", ""),
                    json.optLong("ts", System.currentTimeMillis()),
                    json.optJSONObject("reply")?.let {
                        ChatQuote(
                            id = it.optString("id"),
                            // Solo los mensajes de espectadores llevan viewerId.
                            fromHost = !it.has("viewerId"),
                            name = it.optString("name", "Invitado"),
                            text = it.optString("text")
                        )
                    },
                    json.optJSONObject("image")?.let {
                        ChatImage(it.optString("url"), it.optInt("width", 1), it.optInt("height", 1))
                    },
                    json.optJSONObject("audio")?.let { ChatAudio(it.optString("url"), it.optInt("duration", 1)) }
                )
                "chat-edited" -> listener.onChatEdited(json.optString("id"), json.optString("text"))
                "chat-preview" -> listener.onChatPreview(
                    json.optString("id"),
                    json.optJSONObject("preview")?.let {
                        ChatPreview(
                            url = it.optString("url"),
                            site = it.optString("site"),
                            title = it.optString("title"),
                            description = it.optString("description"),
                            image = it.optString("image")
                        )
                    }?.takeIf { it.url.startsWith("https://") || it.url.startsWith("http://") }
                )
                "lk-token" -> listener.onLivekitToken(json.optString("url"), json.optString("token"))
                "lk-invite" -> listener.onLivekitInvite(json.optString("code"))
                "lk-error" -> listener.onLivekitError(json.optString("message", "No se pudo invitar."))
                "lk-call-status" -> listener.onLivekitCallStatus(
                    json.optString("callId"), json.optString("to"), json.optString("status")
                )
                "reactions" -> {
                    val arr = json.optJSONArray("reactions") ?: return@post
                    val reactions = (0 until arr.length()).mapNotNull { i ->
                        arr.optJSONObject(i)?.let { ChatReaction(it.optString("emoji"), it.optInt("count")) }
                    }
                    listener.onChatReactions(
                        json.optString("id"), reactions, json.optString("by"), json.optString("emoji")
                    )
                }
            }
        }
    }

    fun sendOffer(viewerId: String, sdp: String) {
        send(JSONObject().put("type", "offer").put("viewerId", viewerId).put("sdp", sdp))
    }

    fun sendCandidate(viewerId: String, candidate: IceCandidate) {
        val c = JSONObject()
            .put("sdpMid", candidate.sdpMid)
            .put("sdpMLineIndex", candidate.sdpMLineIndex)
            .put("candidate", candidate.sdp)
        send(JSONObject().put("type", "candidate").put("viewerId", viewerId).put("candidate", c))
    }

    /**
     * Avisa de si hay vídeo y/o audio saliendo AHORA MISMO, para que cada espectador
     * pueda mostrar un icono de "sin señal" en vez de quedarse con la última imagen
     * congelada sin explicación. Sin [viewerId] se manda a TODOS los espectadores
     * conectados (para avisar de un cambio en caliente); con [viewerId], solo a ese
     * espectador en concreto (para ponerlo al día justo al conectarse).
     */
    fun sendState(hasVideo: Boolean, hasAudio: Boolean, source: String, viewerId: String? = null) {
        // "source" (FRONT_CAMERA, BACK_CAMERA, SCREEN, NONE): qué está emitiendo
        // ahora mismo, por si el visor lo necesita.
        val json = JSONObject().put("type", "state").put("hasVideo", hasVideo).put("hasAudio", hasAudio)
            .put("source", source)
        if (viewerId != null) json.put("viewerId", viewerId)
        send(json)
    }

    /**
     * Manda un mensaje de chat del ANFITRIÓN a todos los espectadores conectados
     * (chat compartido: lo ve todo el mundo, igual que en watch.html). El propio
     * mensaje NO vuelve aquí — [BroadcastEngine.sendChat] lo añade en local en
     * cuanto se llama a esto, sin esperar respuesta del servidor. Por eso el [id]
     * lo elige la app: así las respuestas y reacciones encuentran el mensaje.
     */
    fun sendChat(id: String, text: String, replyTo: String?, image: ChatImage?, audio: ChatAudio?) {
        val json = JSONObject().put("type", "chat").put("id", id).put("text", text)
        if (image != null) json.put(
            "image",
            JSONObject().put("id", image.path.substringAfterLast('/')).put("width", image.width).put("height", image.height)
        )
        if (audio != null) json.put(
            "audio", JSONObject().put("id", audio.path.substringAfterLast('/')).put("duration", audio.seconds)
        )
        if (replyTo != null) json.put("replyTo", replyTo)
        send(json)
    }

    /** Cambia el texto de un mensaje del propio anfitrión. */
    fun sendChatEdit(id: String, text: String) {
        send(JSONObject().put("type", "edit").put("id", id).put("text", text))
    }

    /** Reacción del anfitrión a un mensaje; [emoji] vacío la quita. */
    /** Directo con invitados: pide permiso para LiveKit, una invitación, o lo termina. */
    /** [fromSecret]: para que tus invitados puedan añadirte a sus amigos (ver CallPeople). */
    fun sendLivekitJoin(name: String, fromSecret: String) =
        send(JSONObject().put("type", "lk-join").put("name", name).put("from", fromSecret))
    fun sendLivekitInvite() = send(JSONObject().put("type", "lk-invite"))
    /** Expulsa a un invitado (y a los que caen con él: lo decide el servidor). */
    fun sendLivekitExpel(identity: String) = send(JSONObject().put("type", "lk-expel").put("identity", identity))
    fun sendLivekitLeave() = send(JSONObject().put("type", "lk-leave"))
    /** Hace sonar la llamada en el QuickStream del amigo [to] (su código de amigo). */
    fun sendLivekitCall(to: String, callId: String, fromSecret: String, name: String, push: String, private: Boolean = false) =
        send(JSONObject().put("type", "lk-call").put("to", to).put("callId", callId)
            .put("from", fromSecret).put("name", name).put("push", push).put("private", private))
    /** Llamada privada (solo los invitados) o en el directo (la ven los espectadores). */
    fun sendLivekitPrivate(on: Boolean) = send(JSONObject().put("type", "lk-private").put("on", on))
    fun sendLivekitCallCancel(to: String, callId: String) =
        send(JSONObject().put("type", "lk-call-cancel").put("to", to).put("callId", callId))

    fun sendReaction(id: String, emoji: String) {
        send(JSONObject().put("type", "react").put("id", id).put("emoji", emoji))
    }

    private fun send(json: JSONObject) {
        if (client.isOpen) client.send(json.toString())
    }
}
