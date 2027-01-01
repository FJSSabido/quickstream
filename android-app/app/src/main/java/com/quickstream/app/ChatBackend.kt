package com.quickstream.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Lo que necesita la pantalla del chat ([ChatPanel]) de quien está al otro lado: los
 * mensajes y cómo mandar, reaccionar, editar y subir fotos y audios. Lo cumple el chat
 * del invitado ([GuestChat]) y el de la conversación con un amigo ([FriendChatActivity]).
 */
interface ChatBackend {
    val chatMessages: StateFlow<List<ChatMessage>>
    /** Conectado: se puede escribir. */
    val live: Boolean
    /** Si se puede cambiar lo ya enviado. */
    val canEdit: Boolean get() = true
    /** Mensaje escrito desde este móvil (se puede editar y va a la derecha). */
    fun isMine(m: ChatMessage): Boolean
    /** Nombre que se enseña encima del mensaje. */
    fun displayName(m: ChatMessage): String
    /** Quién dijo lo citado, visto desde aquí. */
    fun quoteName(q: ChatQuote): String
    /** Si al grabar un audio el micrófono también se oye en directo. */
    val micHeardLive: Boolean
    fun sendChat(text: String, replyTo: ChatMessage?, image: ChatImage? = null, audio: ChatAudio? = null)
    fun reactToChat(message: ChatMessage, emoji: String)
    fun editChat(message: ChatMessage, text: String)
    suspend fun uploadChatImage(image: OutgoingImage): ChatImage
    suspend fun uploadChatAudio(m4a: ByteArray, seconds: Int): ChatAudio
    /** Código de amigo de quien escribió [m], si se sabe. */
    fun friendIdOf(m: ChatMessage): String = ""
    /** Oculta lo que ha escrito y escriba el autor de [m]. */
    fun hideAuthor(m: ChatMessage) {}
    fun chatAudioUrl(audio: ChatAudio): String?
    fun chatImageUrl(image: ChatImage): String?
    fun previewImageUrl(preview: ChatPreview): String?
}

/** Rutas de archivos del chat en nuestro servidor (las únicas que se descargan). */
object ChatFiles {
    private val CHAT_AUDIO = Regex("/chat-audio/[0-9a-f]{32}")
    private val CHAT_IMAGE = Regex("/chat-image/[0-9a-f]{32}")
    private val PREVIEW_IMAGE = Regex("/preview-image/[0-9a-f]{32}")

    fun audioUrl(base: String, audio: ChatAudio): String? =
        if (CHAT_AUDIO.matches(audio.path)) base.trim().removeSuffix("/") + audio.path else null
    fun imageUrl(base: String, image: ChatImage): String? =
        if (CHAT_IMAGE.matches(image.path)) base.trim().removeSuffix("/") + image.path else null
    fun previewUrl(base: String, preview: ChatPreview): String? =
        if (PREVIEW_IMAGE.matches(preview.image)) base.trim().removeSuffix("/") + preview.image else null

    /** Sube un archivo al chat con la clave [token] que dio el servidor. Devuelve su id. */
    suspend fun upload(base: String, token: String, path: String, type: String, data: ByteArray, what: String): String {
        if (token.isEmpty()) throw ChatUploadException("El servidor es antiguo y no lo admite. Hay que actualizarlo.")
        return post(base.trim().removeSuffix("/") + path, mapOf("X-QuickStream-Upload" to token), type, data, what)
    }

    /** Manda [data] por POST y devuelve el id que le da el servidor. */
    suspend fun post(url: String, headers: Map<String, String>, type: String, data: ByteArray, what: String): String {
        val failed = "No se pudo enviar $what. Inténtalo otra vez."
        return withContext(Dispatchers.IO) {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            try {
                conn.connectTimeout = 8000
                conn.readTimeout = 20000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", type)
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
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

    /** Un mensaje 'chat' tal como lo manda el servidor. */
    fun parse(json: JSONObject): ChatMessage {
        val viewerId = json.optString("viewerId")
        return ChatMessage(
            id = json.optString("id"),
            fromHost = viewerId.isEmpty(),
            name = json.optString("name", "Invitado"),
            text = json.optString("text", ""),
            ts = json.optLong("ts", System.currentTimeMillis()),
            viewerId = viewerId.ifEmpty { null },
            reply = json.optJSONObject("reply")?.let {
                ChatQuote(it.optString("id"), !it.has("viewerId"), it.optString("name", "Invitado"), it.optString("text"))
            },
            image = json.optJSONObject("image")?.let {
                ChatImage(it.optString("url"), it.optInt("width", 1), it.optInt("height", 1))
            },
            audio = json.optJSONObject("audio")?.let { ChatAudio(it.optString("url"), it.optInt("duration", 1)) },
        )
    }

    fun parsePreview(json: JSONObject): ChatPreview? = json.optJSONObject("preview")?.let {
        ChatPreview(it.optString("url"), it.optString("site"), it.optString("title"), it.optString("description"), it.optString("image"))
    }?.takeIf { it.url.startsWith("https://") || it.url.startsWith("http://") }

    fun parseReactions(json: JSONObject): List<ChatReaction> {
        val arr = json.optJSONArray("reactions") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { ChatReaction(it.optString("emoji"), it.optInt("count")) }
        }
    }
}
