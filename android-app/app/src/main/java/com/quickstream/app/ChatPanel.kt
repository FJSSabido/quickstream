package com.quickstream.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.quickstream.app.databinding.ViewChatPanelBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * El chat completo (como el de quien emite y el de la web): fotos de la galería o
 * pegadas, audios grabados con el botón del micro, responder citando, reaccionar con
 * emojis, editar lo tuyo, copiar, enlaces con previsualización y fotos a pantalla
 * completa. Funciona con cualquier [ChatBackend]. Hay que crearlo en onCreate (registra
 * el selector de fotos).
 */
class ChatPanel(
    private val activity: AppCompatActivity,
    private val b: ViewChatPanelBinding,
    private val backend: ChatBackend,
    /** Mensajes nuevos de otros mientras el panel está cerrado. */
    private val onUnread: (Int) -> Unit = {},
    private val onClose: () -> Unit = {},
    /** El botón de las fotos también deja hacer una con la cámara. */
    private val camera: Boolean = false,
) {
    private val ctx: Context get() = activity
    private val scope get() = activity.lifecycleScope

    var isOpen = false
        private set
    private var unread = 0

    private val photoPicker = activity.registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_PHOTOS)
    ) { uris -> attachPhotos(uris) }

    // La cámara deja la foto siempre en el mismo archivo: si Android cierra la app mientras
    // se hace la foto, al volver se sabe dónde está. Se borra en cuanto está preparada.
    private val cameraFile get() = java.io.File(java.io.File(ctx.cacheDir, "shared").apply { mkdirs() }, "chat-camara.jpg")
    private val cameraUri get() =
        androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", cameraFile)
    private val cameraShot = activity.registerForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        if (taken) attachPhotos(listOf(cameraUri)) { cameraFile.delete() } else cameraFile.delete()
    }
    private val cameraPermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) takePhoto() else toast("Para hacer fotos hay que dar permiso a la cámara.")
    }
    private val micPermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) toast("Para grabar audios hay que dar permiso al micrófono.")
        else toast("Ya puedes grabar: toca otra vez el micrófono.", long = false)
    }

    init {
        b.btnChatClose.setOnClickListener { onClose() }
        b.btnSendChat.setOnClickListener { if (sendButtonRecords()) startVoice() else sendFromInput() }
        b.inputChatMessage.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = updateSendButton()
        })
        b.btnChatVoiceCancel.setOnClickListener { if (voiceStep != VoiceStep.SENDING) cancelVoice() }
        b.btnChatPhoto.setOnClickListener {
            if (!camera) { pickPhotos(); return@setOnClickListener }
            hideKeyboard()
            android.widget.PopupMenu(ctx, it).apply {
                menu.add("📷  Hacer una foto").setOnMenuItemClickListener { takePhoto(); true }
                menu.add("🖼️  Elegir de la galería").setOnMenuItemClickListener { pickPhotos(); true }
                show()
            }
        }
        b.btnChatPhotoCancel.setOnClickListener { clearPhotos() }
        // Imágenes pegadas (menú «Pegar» o el portapapeles del teclado). El texto se pega como siempre.
        androidx.core.view.ViewCompat.setOnReceiveContentListener(b.inputChatMessage, arrayOf("image/*")) { _, payload ->
            val parts = payload.partition { it.uri != null }
            parts.first?.let { p -> attachPhotos((0 until p.clip.itemCount).mapNotNull { p.clip.getItemAt(it).uri }, p) }
            parts.second
        }
        b.btnChatReplyCancel.setOnClickListener { setReply(null) }
        b.inputChatMessage.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) { sendFromInput(); true } else false
        }
    }

    fun setOpen(open: Boolean) {
        isOpen = open
        b.root.visibility = if (open) View.VISIBLE else View.GONE
        if (open) {
            unread = 0
            onUnread(0)
            scrollToBottom()
        } else hideKeyboard()
    }

    /** Al irse la pantalla: lo grabado hasta aquí queda listo para enviarlo al volver. */
    fun onStop() {
        stopVoice()
        ChatAudioPlayer.pause()
    }

    fun onDestroy() {
        cancelVoice()
        ChatAudioPlayer.stop()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()
    private fun color(id: Int) = ContextCompat.getColor(ctx, id)
    private fun toast(text: String?, long: Boolean = true) {
        if (text != null) Toast.makeText(ctx, text, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    // ---- Enviar ----

    private fun sendFromInput() {
        val text = b.inputChatMessage.text?.toString()?.trim().orEmpty()
        if (photoSending) return
        if (voiceStep != VoiceStep.NONE) { sendVoice(); return }
        editing?.let {
            if (text.isEmpty() && it.image == null) return
            backend.editChat(it, text)
            stopEdit()
            return
        }
        if (photosPreparing > 0) return
        if (photos.isNotEmpty()) { sendPhotos(); return }
        if (text.isEmpty()) return
        if (!backend.live) { toast("Conectando con el chat… Prueba en un momento."); return }
        backend.sendChat(text, replyTo)
        b.inputChatMessage.setText("")
        setReply(null)
    }

    // ---- Fotos para enviar ----

    private val photos = mutableListOf<OutgoingImage>()
    private var photosPreparing = 0
    private var photoSending = false
    private var photoTurn = 0 // para descartar las que se estén preparando si se quitan

    private fun pickPhotos() =
        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))

    private fun hasPermission(name: String) =
        ContextCompat.checkSelfPermission(ctx, name) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun takePhoto() {
        // La app de la cámara se la quitaría a la emisión o a la llamada.
        if (BroadcastEngine.stateFlow.value.isRunning || GuestCall.currentRoom != null) {
            toast("La cámara está ocupada con el directo o la llamada. Puedes mandar una de la galería.")
            return
        }
        if (photosPreparing > 0) return
        if (!hasPermission(android.Manifest.permission.CAMERA)) {
            cameraPermission.launch(android.Manifest.permission.CAMERA)
            return
        }
        try { cameraShot.launch(cameraUri) } catch (e: android.content.ActivityNotFoundException) {
            toast("No hay ninguna app de cámara.")
        }
    }

    private fun attachPhotos(uris: List<android.net.Uri>, source: Any? = null, onDone: () -> Unit = {}) {
        if (uris.isEmpty() || photoSending || voiceStep != VoiceStep.NONE) return
        stopEdit()
        val turn = photoTurn
        val chosen = uris.take((MAX_PHOTOS - photos.size - photosPreparing).coerceAtLeast(0))
        if (chosen.size < uris.size) toast("Como mucho $MAX_PHOTOS fotos de una vez.")
        photosPreparing += chosen.size
        showPhotos()
        scope.launch {
            var failed = 0
            for (uri in chosen) {
                val photo = ChatImages.prepare(ctx.applicationContext, uri)
                if (turn != photoTurn) { onDone(); return@launch }
                photosPreparing--
                if (photo == null) failed++ else photos += photo
                showPhotos()
            }
            onDone()
            source.hashCode() // mantiene vivo el permiso de lectura hasta aquí
            if (failed > 0) toast(if (uris.size == 1) "No se puede usar esa imagen. Prueba con otra." else "Alguna imagen no se puede usar.")
            if (photos.isNotEmpty()) focusInput()
        }
    }

    private fun clearPhotos() {
        if (photoSending) return
        photoTurn++
        photos.clear()
        photosPreparing = 0
        showPhotos()
    }

    /** Pinta las fotos elegidas sobre el campo de texto; al tocar una, se quita. */
    private fun showPhotos() {
        updateSendButton()
        val strip = b.chatPhotoThumbs
        strip.removeAllViews()
        for (photo in photos) {
            val item = android.widget.FrameLayout(ctx)
            item.contentDescription = "Quitar esta foto"
            item.setOnClickListener { if (!photoSending && photos.remove(photo)) showPhotos() }
            val thumb = android.widget.ImageView(ctx)
            thumb.setBackgroundResource(R.drawable.bg_chat_preview)
            thumb.clipToOutline = true
            thumb.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            thumb.setImageBitmap(photo.thumb)
            item.addView(thumb, android.widget.FrameLayout.LayoutParams(dp(52), dp(52), Gravity.BOTTOM or Gravity.START))
            val remove = TextView(ctx).apply {
                text = "✕"
                textSize = 10f
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTextColor(color(R.color.state_on_text))
                setBackgroundResource(R.drawable.bg_play_round)
            }
            item.addView(remove, android.widget.FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END))
            strip.addView(item, LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginEnd = dp(4) })
        }
        b.chatPhotoScroll.layoutParams = b.chatPhotoScroll.layoutParams.apply { width = dp(62) * photos.size.coerceAtMost(3) }
        val n = photos.size
        b.txtChatPhoto.text = when {
            photosPreparing > 1 -> "Preparando las fotos…"
            photosPreparing == 1 -> "Preparando la foto…"
            n == 1 -> "Foto lista. Puedes añadir un texto."
            else -> "$n fotos listas. Puedes añadir un texto."
        }
        b.chatPhotoBar.visibility = if (n == 0 && photosPreparing == 0) View.GONE else View.VISIBLE
    }

    /** Cada foto en su mensaje; el texto y la cita van con la primera. */
    private fun sendPhotos() {
        fun setSending(sending: Boolean) {
            photoSending = sending
            b.btnSendChat.isEnabled = !sending
            b.btnSendChat.alpha = if (sending) 0.4f else 1f
            b.btnChatPhoto.isEnabled = !sending
            b.btnChatPhoto.alpha = if (sending) 0.4f else 1f
            b.inputChatMessage.isEnabled = !sending
        }
        val total = photos.size
        setSending(true)
        scope.launch {
            try {
                while (photos.isNotEmpty() && backend.live) {
                    b.txtChatPhoto.text = if (total == 1) "Enviando la foto…" else "Enviando ${total - photos.size + 1} de $total…"
                    val image = backend.uploadChatImage(photos.first())
                    backend.sendChat(b.inputChatMessage.text?.toString()?.trim().orEmpty(), replyTo, image)
                    b.inputChatMessage.setText("")
                    setReply(null)
                    photos.removeAt(0)
                    showPhotos()
                }
                setSending(false)
                if (photos.isEmpty()) clearPhotos()
                else { showPhotos(); toast("Sin conexión con el chat. Inténtalo otra vez.") }
            } catch (e: ChatUploadException) {
                setSending(false)
                showPhotos()
                toast(e.message)
            }
        }
    }

    // ---- Audios ----

    private enum class VoiceStep { NONE, RECORDING, READY, SENDING }
    private var voiceStep = VoiceStep.NONE
    private var voiceFile: java.io.File? = null
    private var voiceSeconds = 0
    private var voiceTicker: Job? = null

    /** Sin nada que enviar, el botón de enviar graba un audio (como en WhatsApp). */
    private fun sendButtonRecords() = voiceStep == VoiceStep.NONE && photos.isEmpty() && photosPreparing == 0 &&
        editing == null && b.inputChatMessage.text.isNullOrBlank()

    private fun updateSendButton() {
        val records = sendButtonRecords()
        b.btnSendChat.setIconResource(if (records) R.drawable.ic_mic else R.drawable.ic_send)
        b.btnSendChat.contentDescription = if (records) "Grabar un audio" else "Enviar mensaje"
    }

    private fun setVoiceStep(step: VoiceStep) {
        voiceStep = step
        val idle = step == VoiceStep.NONE
        b.chatVoiceBar.visibility = if (idle) View.GONE else View.VISIBLE
        b.inputChatMessage.isEnabled = idle
        b.btnChatPhoto.isEnabled = idle
        b.btnChatPhoto.alpha = if (idle) 1f else 0.4f
        b.btnSendChat.isEnabled = step != VoiceStep.SENDING
        b.btnSendChat.alpha = if (b.btnSendChat.isEnabled) 1f else 0.4f
        when (step) {
            VoiceStep.READY -> b.txtChatVoice.text = "Audio de ${audioTime(voiceSeconds)} listo para enviar"
            VoiceStep.SENDING -> b.txtChatVoice.text = "Enviando el audio…"
            else -> {}
        }
        updateSendButton()
    }

    private fun startVoice() {
        if (photoSending) return
        if (!hasPermission(android.Manifest.permission.RECORD_AUDIO)) {
            micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
            return
        }
        ChatAudioPlayer.pause() // que no se cuele en la grabación
        if (!ChatVoiceRecorder.start(ctx)) { toast("No se puede grabar ahora mismo."); return }
        hideKeyboard()
        setVoiceStep(VoiceStep.RECORDING)
        voiceTicker = scope.launch {
            var waited = 0
            while (true) {
                val ms = ChatVoiceRecorder.elapsedMs()
                val live = if (backend.micHeardLive) "\nTambién se te oye en directo" else ""
                b.txtChatVoice.text = "● Grabando ${audioTime((ms / 1000).toInt())}$live"
                if (ms >= ChatVoiceRecorder.MAX_MS) { stopVoice(); break }
                if (ms == 0L && ++waited > 20) {
                    cancelVoice()
                    toast("No llega sonido del micrófono.")
                    break
                }
                kotlinx.coroutines.delay(200)
            }
        }
    }

    /** Deja de grabar; el audio queda listo para enviarlo o descartarlo. */
    private fun stopVoice() {
        if (voiceStep != VoiceStep.RECORDING) return
        voiceTicker?.cancel()
        val ms = ChatVoiceRecorder.elapsedMs()
        voiceFile = ChatVoiceRecorder.stop()
        if (voiceFile == null || ms < 700) {
            cancelVoice()
            toast("El audio es demasiado corto.", long = false)
            return
        }
        voiceSeconds = Math.round(ms / 1000f).coerceAtLeast(1)
        setVoiceStep(VoiceStep.READY)
    }

    private fun cancelVoice() {
        voiceTicker?.cancel()
        val file = ChatVoiceRecorder.stop() ?: voiceFile
        file?.delete()
        voiceFile = null
        if (voiceStep != VoiceStep.NONE) setVoiceStep(VoiceStep.NONE)
    }

    private fun sendVoice() {
        stopVoice()
        val file = voiceFile ?: return
        if (voiceStep != VoiceStep.READY) return
        val quoted = replyTo
        setVoiceStep(VoiceStep.SENDING)
        scope.launch {
            val error = try {
                val audio = backend.uploadChatAudio(ChatVoiceRecorder.encode(file), voiceSeconds)
                backend.sendChat("", quoted, audio = audio)
                setReply(null)
                cancelVoice()
                return@launch
            } catch (e: ChatUploadException) {
                e.message
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) { // el codificador del móvil puede fallar de varias maneras
                "No se pudo preparar el audio."
            }
            if (voiceStep == VoiceStep.SENDING) setVoiceStep(VoiceStep.READY)
            toast(error)
        }
    }

    // Reproductores en pantalla, por dirección del audio.
    private val audioRows = mutableMapOf<String, Pair<ChatAudio, com.quickstream.app.databinding.ItemChatAudioBinding>>()

    private fun buildAudio(audio: ChatAudio): View {
        val row = com.quickstream.app.databinding.ItemChatAudioBinding.inflate(activity.layoutInflater)
        row.root.layoutParams = LinearLayout.LayoutParams(dp(230), LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) }
        row.txtAudioTime.text = audioTime(audio.seconds)
        val url = backend.chatAudioUrl(audio) ?: return row.root
        audioRows[url] = audio to row
        row.btnAudioPlay.setOnClickListener { if (voiceStep != VoiceStep.RECORDING) ChatAudioPlayer.toggle(ctx, url) }
        row.seekAudio.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) ChatAudioPlayer.seek(url, progress * audio.seconds)
            }
            override fun onStartTrackingTouch(bar: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(bar: android.widget.SeekBar) {}
        })
        showAudioState(url, ChatAudioPlayer.state.value)
        return row.root
    }

    private fun showAudioState(url: String, state: ChatAudioState) {
        val (audio, row) = audioRows[url] ?: return
        val current = state.url == url
        val playing = current && state.playing
        row.btnAudioPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        row.btnAudioPlay.contentDescription = if (playing) "Pausar audio" else "Escuchar audio"
        val position = if (current) state.positionMs else 0
        row.seekAudio.isEnabled = current
        row.seekAudio.progress = position / audio.seconds
        row.txtAudioTime.text = when {
            current && state.failed -> "Error"
            position > 0 -> audioTime(position / 1000)
            else -> audioTime(audio.seconds)
        }
    }

    // ---- Fotos de los mensajes ----

    /** Miniatura de la foto de un mensaje; al tocarla se ve a pantalla completa. */
    private fun buildPhoto(image: ChatImage): View {
        val view = android.widget.ImageView(ctx)
        val ratio = (image.width.toFloat() / image.height.coerceAtLeast(1)).coerceIn(0.5f, 2.5f)
        var width = dp(220)
        var height = (width / ratio).toInt()
        if (height > dp(130)) { height = dp(130); width = (height * ratio).toInt() }
        view.layoutParams = LinearLayout.LayoutParams(width, height).apply { topMargin = dp(4); bottomMargin = dp(4) }
        view.setBackgroundResource(R.drawable.bg_chat_preview)
        view.clipToOutline = true
        view.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        view.contentDescription = "Foto. Toca para verla grande."
        val url = backend.chatImageUrl(image) ?: return view
        view.setOnClickListener { showPhoto(url) }
        val ready = ChatImages.cached(url)
        if (ready != null) view.setImageBitmap(ready)
        else scope.launch {
            val bitmap = ChatImages.load(url)
            if (bitmap != null) view.setImageBitmap(bitmap)
            else {
                view.scaleType = android.widget.ImageView.ScaleType.CENTER
                view.setImageResource(R.drawable.ic_link_off)
                view.contentDescription = "Foto no disponible"
            }
        }
        return view
    }

    /** Foto a pantalla completa. Deslizando se pasa a las demás fotos del chat. */
    private fun showPhoto(first: String) {
        var url = first
        fun all() = backend.chatMessages.value.mapNotNull { m -> m.image?.let { backend.chatImageUrl(it) } }
        fun photoAt(step: Int): String? = all().let { it.getOrNull(it.indexOf(url) + step) }
        val dialog = android.app.Dialog(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val count = TextView(ctx).apply {
            setTextColor(color(R.color.text_primary))
            setBackgroundResource(R.drawable.bg_chat_hide)
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        var failed = false
        fun showCount() {
            val list = all()
            val i = list.indexOf(url)
            val parts = listOfNotNull(
                if (i >= 0 && list.size > 1) "${i + 1} / ${list.size}" else null,
                if (failed) "Foto no disponible" else null
            )
            count.text = parts.joinToString(" · ")
            count.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
        }
        lateinit var view: ZoomImageView
        var loading: Job? = null
        fun open(target: String) {
            url = target
            failed = false
            loading?.cancel()
            view.setImageBitmap(ChatImages.cached(target)) // mientras llega la grande
            showCount()
            loading = scope.launch {
                val full = ChatImages.loadFull(target)
                if (full != null) view.setImageBitmap(full)
                else if (ChatImages.cached(target) == null) { failed = true; showCount() }
            }
        }
        view = ZoomImageView(
            ctx,
            canSwipe = { step -> photoAt(step) != null },
            onSwipe = { step -> photoAt(step)?.let { open(it) } },
            onTap = { dialog.dismiss() }
        )
        view.setBackgroundColor(android.graphics.Color.BLACK)
        view.contentDescription =
            "Foto. Desliza para ver las demás, pellizca o toca dos veces para ampliarla y toca una vez para cerrarla."
        val frame = android.widget.FrameLayout(ctx)
        frame.addView(view, android.widget.FrameLayout.LayoutParams(-1, -1))
        frame.addView(count, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(40) })
        dialog.setContentView(frame)
        open(first)
        dialog.show()
        val watching = scope.launch { backend.chatMessages.collect { showCount() } }
        dialog.setOnDismissListener { loading?.cancel(); watching.cancel() }
    }

    // ---- Responder y editar ----

    private var replyTo: ChatMessage? = null
    private var editing: ChatMessage? = null
    private var draftBeforeEdit = ""

    private fun setReply(message: ChatMessage?) {
        stopEdit()
        replyTo = message
        b.chatReplyBar.visibility = if (message == null) View.GONE else View.VISIBLE
        if (message == null) return
        b.txtChatReply.text = quoteText(backend.displayName(message), message.quoteText)
        focusInput()
    }

    private fun startEdit(message: ChatMessage) {
        if (voiceStep != VoiceStep.NONE) return
        setReply(null)
        clearPhotos()
        editing = message
        updateSendButton()
        draftBeforeEdit = b.inputChatMessage.text?.toString().orEmpty()
        b.inputChatMessage.setText(message.text)
        b.inputChatMessage.setSelection(b.inputChatMessage.text?.length ?: 0)
        b.txtChatReply.text = quoteText("✎ Editando mensaje", message.quoteText)
        b.chatReplyBar.visibility = View.VISIBLE
        focusInput()
    }

    private fun stopEdit() {
        if (editing == null) return
        editing = null
        b.inputChatMessage.setText(draftBeforeEdit)
        b.inputChatMessage.setSelection(b.inputChatMessage.text?.length ?: 0)
        b.chatReplyBar.visibility = View.GONE
        updateSendButton()
    }

    private fun focusInput() {
        b.inputChatMessage.requestFocus()
        // Con retraso: el teclado no sale mientras se está cerrando el menú del mensaje.
        b.inputChatMessage.postDelayed({
            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(b.inputChatMessage, InputMethodManager.SHOW_IMPLICIT)
        }, 200)
    }

    private fun hideKeyboard() {
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(b.inputChatMessage.windowToken, 0)
        b.inputChatMessage.clearFocus()
    }

    private fun scrollToBottom() {
        // smoothScrollTo y no fullScroll(): fullScroll le pone un resaltado de foco encima.
        b.chatScroll.post { b.chatScroll.smoothScrollTo(0, b.chatScroll.getChildAt(0)?.height ?: 0) }
    }

    // ---- Lista de mensajes ----

    /** Un mensaje ya pintado, con su vista, para cambiarla solo si el mensaje cambia. */
    private class Rendered(val message: ChatMessage, val view: View)
    private val rendered = mutableListOf<Rendered>()

    private fun observe() {
        scope.launch {
            var last: String? = null
            ChatAudioPlayer.state.collect { state ->
                last?.takeIf { it != state.url }?.let { showAudioState(it, state) }
                state.url?.let { showAudioState(it, state) }
                last = state.url
            }
        }
        scope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                backend.chatMessages.collect { render(it) }
            }
        }
    }

    private fun render(messages: List<ChatMessage>) {
        b.txtChatEmpty.visibility = if (messages.isEmpty()) View.VISIBLE else View.GONE
        val container = b.chatMessagesContainer
        if (messages.isEmpty()) {
            container.removeAllViews()
            rendered.clear()
            audioRows.clear()
            replyTo = null
            b.chatReplyBar.visibility = View.GONE
            return
        }
        // Los más antiguos que ya han salido del historial.
        while (rendered.isNotEmpty() && rendered[0].message.id != messages[0].id) {
            container.removeViewAt(0)
            rendered.removeAt(0)
        }
        val scroll = b.chatScroll
        val atBottom = scroll.scrollY + scroll.height >= container.bottom - dp(24)
        var changed = false
        // Solo se rehacen los que han cambiado (reacciones, previsualización...) y se añaden los nuevos.
        for (i in rendered.indices) {
            if (i >= messages.size || rendered[i].message == messages[i]) continue
            val view = bubble(messages[i])
            container.removeViewAt(i)
            container.addView(view, i)
            rendered[i] = Rendered(messages[i], view)
            changed = true
        }
        var fromOthers = 0
        val added = messages.size > rendered.size
        for (i in rendered.size until messages.size) {
            val view = bubble(messages[i])
            container.addView(view)
            rendered.add(Rendered(messages[i], view))
            if (!backend.isMine(messages[i])) fromOthers++
        }
        if (added || (changed && atBottom)) scrollToBottom()
        if (!isOpen && fromOthers > 0) {
            unread += fromOthers
            onUnread(unread)
        }
    }

    private fun bubble(msg: ChatMessage): View {
        val mine = backend.isMine(msg)
        val bubble = LinearLayout(ctx)
        bubble.orientation = LinearLayout.VERTICAL
        bubble.setPadding(dp(12), dp(8), dp(12), dp(8))
        bubble.setBackgroundResource(if (mine) R.drawable.bg_chat_bubble_host else R.drawable.bg_chat_bubble)
        bubble.layoutParams = LinearLayout.LayoutParams(
            // Con previsualización, a todo el ancho: si no, la tarjeta sería tan estrecha como el texto.
            if (msg.preview != null) LinearLayout.LayoutParams.MATCH_PARENT else LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(6)
            gravity = if (mine) Gravity.END else Gravity.START
        }
        fun addLine(content: CharSequence, sizeSp: Float, top: Int = 0): TextView {
            val line = TextView(ctx)
            line.text = content
            line.textSize = sizeSp
            line.setTextColor(color(R.color.text_primary))
            line.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = top }
            bubble.addView(line)
            return line
        }
        val name = addLine(backend.displayName(msg), 13f)
        name.setTypeface(null, android.graphics.Typeface.BOLD)
        if (mine || msg.fromHost) name.setTextColor(color(R.color.state_on))

        msg.reply?.let { quote ->
            val line = addLine(quoteText(backend.quoteName(quote), quote.text), 12f, dp(4))
            line.setBackgroundResource(R.drawable.bg_chat_quote)
            line.setPadding(dp(11), dp(5), dp(9), dp(5))
            line.maxLines = 3
            line.ellipsize = android.text.TextUtils.TruncateAt.END
            (line.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(4)
            // Tocar la cita lleva al mensaje original, si sigue en el historial.
            line.setOnClickListener {
                rendered.firstOrNull { it.message.id == quote.id }?.let { b.chatScroll.smoothScrollTo(0, it.view.top) }
            }
        }
        msg.preview?.let { bubble.addView(buildPreview(it)) }
        msg.image?.let { bubble.addView(buildPhoto(it)) }
        msg.audio?.let { bubble.addView(buildAudio(it)) }

        val body = addLine(linkify(msg.text), 13f)
        if (msg.text.isEmpty()) body.visibility = View.GONE
        val hasLinks = (body.text as? android.text.Spanned)
            ?.getSpans(0, body.text.length, android.text.style.URLSpan::class.java)?.isNotEmpty() == true
        if (hasLinks) {
            body.setLinkTextColor(color(R.color.accent_light))
            body.highlightColor = android.graphics.Color.TRANSPARENT
            body.movementMethod = android.text.method.LinkMovementMethod.getInstance()
        }
        if (msg.edited) {
            val mark = addLine("editado", 11f)
            mark.setTypeface(null, android.graphics.Typeface.ITALIC)
            mark.setTextColor(color(R.color.text_secondary))
        }
        if (msg.footer.isNotEmpty()) {
            addLine(msg.footer, 11f, dp(2)).setTextColor(color(R.color.text_secondary))
        }
        if (msg.reactions.isNotEmpty()) {
            val summary = android.text.SpannableStringBuilder()
            for (r in msg.reactions) {
                if (summary.isNotEmpty()) summary.append("   ")
                val start = summary.length
                summary.append(r.emoji).append(" ").append(r.count.toString())
                // La tuya, en amarillo.
                if (r.emoji == msg.myReaction) summary.setSpan(
                    android.text.style.ForegroundColorSpan(color(R.color.state_on)),
                    start, summary.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            addLine(summary, 13f, dp(5))
        }
        // Tocar (o mantener pulsado) el mensaje: reaccionar, responder, copiar o editar.
        bubble.setOnClickListener { showActions(msg.id) }
        bubble.setOnLongClickListener { showActions(msg.id); true }
        if (hasLinks) {
            body.setOnClickListener { if (body.selectionStart < 0) showActions(msg.id) }
            body.setOnLongClickListener { if (body.selectionStart >= 0) false else { showActions(msg.id); true } }
        }
        return bubble
    }

    /** Tarjeta de un enlace: miniatura a la izquierda; título, descripción y dominio a la derecha. */
    private fun buildPreview(preview: ChatPreview): View {
        val card = com.quickstream.app.databinding.ItemChatPreviewBinding.inflate(activity.layoutInflater)
        fun show(view: TextView, text: String) {
            view.text = text
            view.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        show(card.txtPreviewTitle, preview.title)
        show(card.txtPreviewDescription, preview.description)
        show(card.txtPreviewSite, preview.site)
        card.root.clipToOutline = true
        card.root.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4); bottomMargin = dp(4) }
        card.root.setOnClickListener {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(preview.url)))
            } catch (e: android.content.ActivityNotFoundException) {
                toast("No hay ninguna app para abrir el enlace", long = false)
            }
        }
        val imageUrl = backend.previewImageUrl(preview)
        val ready = imageUrl?.let { ChatImages.cached(it) }
        when {
            imageUrl == null -> card.imgPreview.visibility = View.GONE
            ready != null -> card.imgPreview.setImageBitmap(ready)
            else -> scope.launch {
                val bitmap = ChatImages.load(imageUrl)
                if (bitmap != null) card.imgPreview.setImageBitmap(bitmap) else card.imgPreview.visibility = View.GONE
            }
        }
        return card.root
    }

    /** "Nombre" en amarillo y debajo el texto citado. */
    private fun quoteText(who: String, text: String): CharSequence {
        val content = android.text.SpannableString("$who\n$text")
        content.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, who.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        content.setSpan(android.text.style.ForegroundColorSpan(color(R.color.state_on)), 0, who.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return content
    }

    /** Hace pulsables los enlaces de un mensaje (solo http/https). */
    private fun linkify(text: String): CharSequence {
        val content = android.text.SpannableString(text)
        for (link in ChatLinks.find(text)) {
            content.setSpan(android.text.style.URLSpan(link.url), link.start, link.end,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return content
    }

    /** Menú de un mensaje: reaccionar con un emoji, responder, editar (lo tuyo) o copiar. */
    private fun showActions(messageId: String) {
        val msg = backend.chatMessages.value.firstOrNull { it.id == messageId } ?: return
        if (!backend.live) return
        val d = com.quickstream.app.databinding.DialogChatActionsBinding.inflate(activity.layoutInflater)
        val dialog = androidx.appcompat.app.AlertDialog.Builder(ctx).setView(d.root).create()
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.InsetDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT), dp(20))
        )
        d.txtActionMessage.text = quoteText(backend.displayName(msg), msg.quoteText)
        for (row in CHAT_REACTIONS.chunked(6)) {
            val rowView = LinearLayout(ctx)
            for (emoji in row) {
                val button = TextView(ctx)
                button.text = emoji
                button.textSize = 24f
                button.gravity = Gravity.CENTER
                button.setTextColor(color(R.color.text_primary))
                button.contentDescription = "Reaccionar con $emoji"
                if (emoji == msg.myReaction) button.setBackgroundResource(R.drawable.bg_chat_hide)
                button.setOnClickListener { backend.reactToChat(msg, emoji); dialog.dismiss() }
                rowView.addView(button, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
            d.actionEmojis.addView(rowView)
        }
        d.btnActionReply.setOnClickListener { dialog.dismiss(); setReply(msg) }
        if (BuildConfig.PLAY && !backend.isMine(msg)) {
            d.btnActionReport.visibility = View.VISIBLE
            d.btnActionReport.setOnClickListener {
                dialog.dismiss()
                FriendsDialog.showReport(activity, backend.friendIdOf(msg), backend.displayName(msg), msg.quoteText) { backend.hideAuthor(msg) }
            }
        }
        if (backend.canEdit && backend.isMine(msg) && msg.audio == null) d.btnActionEdit.visibility = View.VISIBLE
        d.btnActionEdit.setOnClickListener { dialog.dismiss(); startEdit(msg) }
        if (msg.text.isEmpty()) d.btnActionCopy.visibility = View.GONE
        d.btnActionCopy.setOnClickListener {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Mensaje", msg.text))
            toast("Mensaje copiado", long = false)
            dialog.dismiss()
        }
        dialog.show()
    }

    // Al final de la clase: usa variables de más arriba, que antes aún no existen (con un
    // audio en pausa, observar el reproductor fallaba).
    init {
        updateSendButton()
        observe()
    }

    companion object {
        private const val MAX_PHOTOS = 10
    }
}
