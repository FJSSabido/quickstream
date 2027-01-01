package com.quickstream.app

import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONObject
import java.net.URI

/**
 * El chat del directo para quien sale como invitado desde la app (CallActivity), con lo
 * mismo que la web: fotos, audios, responder, reaccionar y editar lo tuyo. Se conecta
 * como un espectador «solo chat»: con el permiso de chat que le dio el servidor al
 * entrar (chatToken), sin contraseña, sin vídeo y sin contar como espectador.
 */
object GuestChat : ChatBackend {
    private const val TAG = "GuestChat"
    private const val MAX_MESSAGES = 200
    private val main = Handler(Looper.getMainLooper())

    private val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val chatMessages: StateFlow<List<ChatMessage>> = messages
    private val hiddenAuthors = mutableSetOf<String>() // '' es quien emite

    override fun hideAuthor(m: ChatMessage) {
        hiddenAuthors += m.viewerId.orEmpty()
        messages.value = messages.value.map { if (it.viewerId == m.viewerId) Safety.masked(it) else it }
    }
    /** Conectado al chat (para poder escribir). */
    val connected = MutableStateFlow(false)
    override val live: Boolean get() = connected.value
    override val micHeardLive: Boolean get() = GuestCall.isMicEnabled

    private var ws: WebSocketClient? = null
    private var myViewerId = ""
    private var uploadToken = ""
    private var wanted = false
    private var url = ""
    private var base = ""
    private var token = ""

    private val pinger = object : Runnable {
        override fun run() {
            try { ws?.send("{\"type\":\"ping\"}") } catch (e: Exception) { }
            main.postDelayed(this, 25_000)
        }
    }

    fun connect(serverUrl: String, room: String, chatToken: String) {
        if (chatToken.isEmpty() || room.isEmpty()) return
        disconnect()
        base = serverUrl.trim().removeSuffix("/")
        val wsBase = base.replaceFirst(Regex("^https://"), "wss://").replaceFirst(Regex("^http://"), "ws://")
        url = "$wsBase/ws?room=" + java.net.URLEncoder.encode(room, "UTF-8") + "&role=viewer&auth=msg"
        token = chatToken
        wanted = true
        openSocket()
    }

    private fun openSocket() {
        if (!wanted || ws != null) return
        val client = object : WebSocketClient(URI(url)) {
            override fun onOpen(handshakedata: ServerHandshake?) {
                send(JSONObject().put("type", "auth").put("key", "").put("chat", token).toString())
                main.post { main.removeCallbacks(pinger); main.postDelayed(pinger, 25_000) }
            }
            override fun onMessage(message: String?) { message?.let { m -> main.post { if (ws === this) handle(m) } } }
            override fun onClose(code: Int, reason: String?, remote: Boolean) {
                val me = this
                main.post {
                    if (ws !== me) return@post
                    ws = null
                    connected.value = false
                    if (wanted) main.postDelayed({ openSocket() }, 3000)
                }
            }
            override fun onError(ex: Exception?) { Log.w(TAG, "chat: ${ex?.message}") }
        }
        ws = client
        try { client.connect() } catch (e: Exception) { ws = null }
    }

    private fun handle(raw: String) {
        val m = try { JSONObject(raw) } catch (e: Exception) { return }
        when (m.optString("type")) {
            "viewer-registered" -> {
                val id = m.optString("viewerId")
                // Tras un corte el servidor da otro identificador: lo de antes ya no es «mío».
                if (myViewerId.isNotEmpty() && id != myViewerId) {
                    messages.value = messages.value.map { it.copy(myReaction = null) }
                }
                myViewerId = id
                uploadToken = m.optString("uploadToken")
                connected.value = true
            }
            "chat" -> {
                val msg = ChatFiles.parse(m)
                if (msg.id.isEmpty() || messages.value.any { it.id == msg.id } || msg.viewerId.orEmpty() in hiddenAuthors) return
                messages.value = (messages.value + msg).takeLast(MAX_MESSAGES)
            }
            "chat-edited" -> {
                val id = m.optString("id")
                messages.value = messages.value.map { if (it.id == id) it.copy(text = m.optString("text"), edited = true) else it }
            }
            "chat-preview" -> {
                val id = m.optString("id")
                val p = ChatFiles.parsePreview(m)
                messages.value = messages.value.map { if (it.id == id) it.copy(preview = p) else it }
            }
            "reactions" -> {
                val id = m.optString("id")
                val list = ChatFiles.parseReactions(m)
                val mine = m.optString("by") == myViewerId
                val emoji = m.optString("emoji")
                messages.value = messages.value.map {
                    if (it.id != id) it else it.copy(reactions = list, myReaction = if (mine) emoji.ifEmpty { null } else it.myReaction)
                }
            }
            "host-offline" -> connected.value = false
        }
    }

    override fun isMine(m: ChatMessage) = !m.fromHost && myViewerId.isNotEmpty() && m.viewerId == myViewerId
    override fun displayName(m: ChatMessage) = when {
        isMine(m) -> "Tú"
        m.fromHost -> "Anfitrión"
        else -> m.name
    }
    override fun quoteName(q: ChatQuote) = if (q.fromHost) "Anfitrión" else q.name

    private fun send(json: JSONObject) {
        try { ws?.send(json.toString()) } catch (e: Exception) { }
    }

    override fun sendChat(text: String, replyTo: ChatMessage?, image: ChatImage?, audio: ChatAudio?) {
        val t = text.trim().take(500)
        if (t.isEmpty() && image == null && audio == null) return
        val json = JSONObject().put("type", "chat").put("text", t).put("name", Friends.myName.ifEmpty { "Invitado" })
        if (image != null) json.put("image",
            JSONObject().put("id", image.path.substringAfterLast('/')).put("width", image.width).put("height", image.height))
        if (audio != null) json.put("audio",
            JSONObject().put("id", audio.path.substringAfterLast('/')).put("duration", audio.seconds))
        if (replyTo != null) json.put("replyTo", replyTo.id)
        send(json) // se pinta cuando vuelve del servidor, con su id
    }

    override fun reactToChat(message: ChatMessage, emoji: String) {
        send(JSONObject().put("type", "react").put("id", message.id).put("emoji", if (message.myReaction == emoji) "" else emoji))
    }

    override fun editChat(message: ChatMessage, text: String) {
        val t = text.trim()
        if (!isMine(message) || (t.isEmpty() && message.image == null) || t == message.text) return
        send(JSONObject().put("type", "edit").put("id", message.id).put("text", t))
    }

    override suspend fun uploadChatImage(image: OutgoingImage): ChatImage {
        val id = ChatFiles.upload(base, uploadToken, "/chat-image", "image/jpeg", image.jpeg, "la foto")
        return ChatImage("/chat-image/$id", image.width, image.height)
    }

    override suspend fun uploadChatAudio(m4a: ByteArray, seconds: Int): ChatAudio =
        ChatAudio("/chat-audio/${ChatFiles.upload(base, uploadToken, "/chat-audio", "audio/mp4", m4a, "el audio")}", seconds)

    override fun chatAudioUrl(audio: ChatAudio) = ChatFiles.audioUrl(base, audio)
    override fun chatImageUrl(image: ChatImage) = ChatFiles.imageUrl(base, image)
    override fun previewImageUrl(preview: ChatPreview) = ChatFiles.previewUrl(base, preview)

    fun disconnect() {
        wanted = false
        main.removeCallbacks(pinger)
        val w = ws
        ws = null
        try { w?.close() } catch (e: Exception) { }
        messages.value = emptyList()
        connected.value = false
        myViewerId = ""
        uploadToken = ""
    }
}
