package com.quickstream.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.quickstream.app.databinding.ViewChatPanelBinding
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** La conversación con un amigo, con el mismo chat que el del directo ([ChatPanel]). */
class FriendChatActivity : AppCompatActivity() {
    private lateinit var friendId: String
    private lateinit var chat: ChatPanel
    private lateinit var binding: ViewChatPanelBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Friends.init(this)
        binding = ViewChatPanelBinding.inflate(layoutInflater)
        friendId = intent.getStringExtra(EXTRA_FRIEND).orEmpty()
        val backend = FriendChat(applicationContext, friendId)
        chat = ChatPanel(this, binding, backend, onClose = { finish() }, camera = true)
        setContentView(binding.root)
        val name = Friends.nameOf(friendId)
        if (name == null) { finish(); return } // ya no está en tu lista
        window.setBackgroundDrawableResource(R.color.bg)
        binding.txtChatTitle.text = "💬 $name"
        binding.btnChatProfile.visibility = android.view.View.VISIBLE
        binding.btnChatProfile.setOnClickListener { FriendsDialog.showStats(this, friendId, name) }
        binding.txtChatEmpty.text = "Aún no os habéis escrito. Si no está conectado, le llegará en cuanto lo esté.\n\n🔒 Lo que os escribáis va cifrado de extremo a extremo: solo lo podéis leer vosotros."
        // A pantalla completa: los mensajes ocupan todo lo que deja libre el teclado.
        (binding.chatScroll.layoutParams as LinearLayout.LayoutParams).apply { height = 0; weight = 1f }
        binding.inputChatMessage.apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            isSingleLine = false
            maxLines = 4
            filters = arrayOf(InputFilter.LengthFilter(Friends.MAX_TEXT))
        }
        chat.setOpen(true)
        // Si te quita de su lista con la conversación abierta, se cierra.
        lifecycleScope.launch { Friends.friends.collect { list -> if (list.none { it.id == friendId }) finish() } }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Friends.messagesVersion.collect {
                    backend.refresh()
                    Friends.markRead(friendId)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Friends.openChat = friendId
        Friends.acquire(PodcastCall.serverUrl(this))
        Friends.fetchFiles(friendId)
    }

    override fun onStop() {
        chat.onStop()
        if (Friends.openChat == friendId) Friends.openChat = null
        Friends.release()
        super.onStop()
    }

    override fun onDestroy() {
        chat.onDestroy()
        super.onDestroy()
    }

    /** Aviso del mensaje de otro amigo con esta conversación abierta: se cambia a la suya. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra(EXTRA_FRIEND) == friendId) return
        setIntent(intent)
        binding.inputChatMessage.setText("")
        recreate()
    }

    /** Abierta desde un aviso con la app cerrada, al salir se va a la pantalla principal. */
    override fun finish() {
        if (isTaskRoot) startActivity(Intent(this, MainActivity::class.java))
        super.finish()
    }

    companion object {
        private const val EXTRA_FRIEND = "friend"
        fun intent(context: Context, friendId: String): Intent =
            Intent(context, FriendChatActivity::class.java).putExtra(EXTRA_FRIEND, friendId)
    }
}

/** La conversación con un amigo ([Friends]), tal como la necesita [ChatPanel]. */
private class FriendChat(private val context: Context, private val friendId: String) : ChatBackend {
    private val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val chatMessages: StateFlow<List<ChatMessage>> = messages
    private val name get() = Friends.nameOf(friendId) ?: "Amigo"
    private val time = SimpleDateFormat("d MMM HH:mm", Locale("es", "ES"))

    override val live = true // sin conexión también se puede escribir: sale al volver
    override val canEdit = false
    override val micHeardLive: Boolean get() = GuestCall.isMicEnabled ||
        BroadcastEngine.stateFlow.value.let { it.isRunning && it.micEnabled && !it.paused }

    fun refresh() { messages.value = Friends.messages(friendId).takeLast(200).map { show(it) } }

    private fun show(m: FriendMessage): ChatMessage {
        val file = m.file
        val path = if (file == null || file.pending) "" else FriendFiles.localUrl(context, file.id)
        val tick = if (!m.mine) "" else when (m.status) {
            "delivered" -> " ✓"; "queued" -> " ⏳"; "sending" -> " …"; "waiting" -> " 🔑 saldrá cuando $name abra QuickStream 1.61 o posterior"; "failed" -> " ⚠ no se ha enviado"; else -> ""
        }
        return ChatMessage(
            id = m.msgId, fromHost = false, name = name, text = m.text, ts = m.at,
            viewerId = if (m.mine) ME else friendId,
            reply = m.reply?.let { ChatQuote(it.id, it.mine, name, it.text) },
            reactions = listOf(m.myReaction, m.theirReaction).filter { it.isNotEmpty() }
                .groupingBy { it }.eachCount().map { ChatReaction(it.key, it.value) },
            myReaction = m.myReaction.ifEmpty { null },
            image = file?.takeIf { it.isImage }?.let { ChatImage(path, it.width, it.height) },
            audio = file?.takeIf { !it.isImage }?.let { ChatAudio(path, it.seconds) },
            footer = time.format(Date(m.at)) + tick + (if (file?.pending == true) " · descargando…" else "") + if (m.plain) " · sin cifrar" else "",
        )
    }

    override fun isMine(m: ChatMessage) = m.viewerId == ME
    override fun friendIdOf(m: ChatMessage) = friendId
    override fun displayName(m: ChatMessage) = if (isMine(m)) "Tú" else name
    override fun quoteName(q: ChatQuote) = if (q.fromHost) "Tú" else name // aquí, fromHost: lo escribiste tú

    override fun sendChat(text: String, replyTo: ChatMessage?, image: ChatImage?, audio: ChatAudio?) {
        val friend = Friends.friends.value.firstOrNull { it.id == friendId } ?: return
        val file = when {
            image != null -> FriendFile(image.path.substringAfterLast('/'), true, image.width, image.height)
            audio != null -> FriendFile(audio.path.substringAfterLast('/'), false, seconds = audio.seconds)
            else -> null
        }
        Friends.sendMessage(friend, text, file, replyTo?.let { FriendReply(it.id, isMine(it), it.quoteText) })
    }

    override fun reactToChat(message: ChatMessage, emoji: String) =
        Friends.react(friendId, message.id, if (message.myReaction == emoji) "" else emoji)

    override fun editChat(message: ChatMessage, text: String) {}

    override suspend fun uploadChatImage(image: OutgoingImage) =
        ChatImage(Friends.uploadFile(friendId, image.jpeg, "la foto"), image.width, image.height)

    override suspend fun uploadChatAudio(m4a: ByteArray, seconds: Int) =
        ChatAudio(Friends.uploadFile(friendId, m4a, "el audio"), seconds)

    override fun chatAudioUrl(audio: ChatAudio) = audio.path.ifEmpty { null }
    override fun chatImageUrl(image: ChatImage) = image.path.ifEmpty { null }
    override fun previewImageUrl(preview: ChatPreview): String? = null

    private companion object { const val ME = "yo" }
}
