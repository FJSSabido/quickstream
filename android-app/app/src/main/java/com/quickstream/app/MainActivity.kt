package com.quickstream.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.quickstream.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File


// Servidor que se rellena por defecto la primera vez (o si el campo se guardó vacío).
private const val DEFAULT_SERVER_URL = "https://camstream-9ynp.onrender.com"

/** Fotos que se pueden mandar al chat de una vez. */
private const val MAX_CHAT_PHOTOS = 10
/** La última versión publicada (la misma del QR del README). */
private val APP_DOWNLOAD_URL =
    if (BuildConfig.PLAY) "https://play.google.com/store/apps/details?id=com.quickstream.app"
    else "https://github.com/FJSSabido/quickstream/releases/latest/download/QuickStream.apk"

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences

    // Configuración "pendiente": la que se usará para ARRANCAR la emisión. Una vez en
    // marcha, el estado real vive en BroadcastEngine.stateFlow y estos campos dejan de
    // consultarse (ver currentSource/currentMic).
    // Se guardan fuera porque la notificación también los enseña y los cambia.
    private var pendingSource: VideoSource
        get() = ControlsNotification.selection.value.source
        set(value) { ControlsNotification.selection.value = ControlsNotification.selection.value.copy(source = value) }
    private var pendingMicEnabled: Boolean
        get() = ControlsNotification.selection.value.micEnabled
        set(value) { ControlsNotification.selection.value = ControlsNotification.selection.value.copy(micEnabled = value) }
    // Cámara en el círculo sobre la pantalla, elegida antes de empezar (se recuerda).
    private var pendingOverlay = OverlayCamera.NONE
    private var pendingStart = false
    // Emisión arrancada desde esta pantalla: al quedar en directo se baja hasta el enlace.
    // Al abrir la app con una emisión ya en marcha no: la pantalla se queda arriba.
    private var scrollToShareWhenLive = false
    // Botón «Pantalla» de la notificación: toda la pantalla, y al empezar se vuelve a lo que
    // se estuviera viendo. Guarda la fuente elegida antes, por si no se da el permiso.
    private var sourceBeforeScreen: VideoSource? = null

    companion object {
        const val EXTRA_START_TOKEN = "startToken"
        const val EXTRA_SHARE_SCREEN = "shareScreen"
    }

    /** Para qué se está pidiendo permiso de captura de pantalla ahora mismo. */
    private enum class ScreenPermissionPurpose { START, SWITCH_SOURCE }
    private var awaitingScreenPermissionFor: ScreenPermissionPurpose? = null

    // Foto de la galería para el chat. El selector del sistema no necesita permisos:
    // la app solo ve la foto elegida.
    private val chatPhotoPicker = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_CHAT_PHOTOS)
    ) { uris -> attachChatPhotos(uris) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            proceedAfterPermissions()
        } else {
            restoreSourceBeforeScreen()
            Toast.makeText(this, "Hacen falta los permisos para poder emitir", Toast.LENGTH_LONG).show()
        }
    }

    // «Grabar podcast»: basta el micrófono (y, en Android 13+, poder poner la notificación).
    /** Sin este permiso, los avisos de amigos (peticiones, mensajes, llamadas) no salen con la app cerrada. */
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private fun askNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33 || FriendsDialog.notificationsOn(this)) return
        val prefs = getSharedPreferences("quickstream_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("notificationsAsked", false)) return
        prefs.edit().putBoolean("notificationsAsked", true).apply()
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private val podcastPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            showPodcastConsent()
        } else {
            Toast.makeText(this, "Hace falta el micrófono para grabar el podcast", Toast.LENGTH_LONG).show()
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val purpose = awaitingScreenPermissionFor
        awaitingScreenPermissionFor = null

        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            restoreSourceBeforeScreen()
            Toast.makeText(this, "No se concedió permiso para capturar la pantalla", Toast.LENGTH_LONG).show()
            updateSourceButtonStates()
            updateAudioButtonStates()
            return@registerForActivityResult
        }

        when (purpose) {
            ScreenPermissionPurpose.START -> {
                pendingSource = VideoSource.SCREEN
                launchBroadcastService(result.data)
            }
            ScreenPermissionPurpose.SWITCH_SOURCE -> {
                pendingSource = VideoSource.SCREEN
                switchSourceLive(VideoSource.SCREEN, result.data)
            }
            null -> { /* nada que hacer */ }
        }
        if (sourceBeforeScreen != null) {
            sourceBeforeScreen = null
            moveTaskToBack(true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
        Friends.init(this)
        restorePrefs()
        savePrefs() // la notificación arranca con lo guardado: que sea lo mismo que se ve aquí

        // El nombre de la sala sale del secreto de dueño (ver RoomIds): no se
        // escribe a mano, solo se cambia con «Nuevo».
        binding.inputRoomId.keyListener = null
        binding.inputRoomId.isFocusable = false
        binding.btnRegenRoom.setOnClickListener {
            binding.inputRoomId.setText(RoomIds.newRoom(prefs))
        }
        binding.btnNewLink.setOnClickListener {
            if (BroadcastEngine.stateFlow.value.isRunning || pendingStart) return@setOnClickListener
            binding.inputRoomId.setText(RoomIds.newRoom(prefs))
            savePrefs()
            showPreviewLink()
            Toast.makeText(this, "Enlace nuevo creado", Toast.LENGTH_SHORT).show()
        }

        binding.btnSourceFront.setOnClickListener { onSourceButtonClicked(VideoSource.FRONT_CAMERA) }
        binding.btnSourceBack.setOnClickListener { onSourceButtonClicked(VideoSource.BACK_CAMERA) }
        binding.btnSourceScreen.setOnClickListener { onSourceButtonClicked(VideoSource.SCREEN) }

        binding.btnToggleMic.setOnClickListener { onMicButtonClicked() }
        binding.btnPodcast.setOnClickListener { onPodcastClicked() }
        binding.btnPodcastPause.setOnClickListener {
            PodcastService.send(this,
                if (PodcastRecorder.state.value.status == PodcastStatus.PAUSED) PodcastService.ACTION_RESUME
                else PodcastService.ACTION_PAUSE)
        }
        binding.btnPodcastFinish.setOnClickListener { PodcastService.send(this, PodcastService.ACTION_FINISH) }
        binding.btnPodcastEpisodes.setOnClickListener { startActivity(Intent(this, PodcastActivity::class.java)) }

        Restreamer.init(this)
        mapOf(binding.btnYoutube to StreamPlatform.YOUTUBE, binding.btnTwitch to StreamPlatform.TWITCH)
            .forEach { (button, platform) ->
                button.setOnClickListener { onPlatformClicked(platform) }
                button.setOnLongClickListener { showStreamKeyDialog(platform); true }
            }
        // El logo de cada plataforma abre su configuración (clave y canal).
        binding.headerYoutube.setOnClickListener { showStreamKeyDialog(StreamPlatform.YOUTUBE) }
        binding.headerTwitch.setOnClickListener { showStreamKeyDialog(StreamPlatform.TWITCH) }
        binding.btnCopyYoutube.setOnClickListener { copyPlatformLink(StreamPlatform.YOUTUBE) }
        binding.btnCopyTwitch.setOnClickListener { copyPlatformLink(StreamPlatform.TWITCH) }
        binding.btnShareQrYoutube.setOnClickListener { sharePlatformQr(StreamPlatform.YOUTUBE) }
        binding.btnShareQrTwitch.setOnClickListener { sharePlatformQr(StreamPlatform.TWITCH) }

        binding.sliderZoom.addOnChangeListener { _, value, fromUser ->
            binding.txtZoom.text = formatZoom(value)
            if (fromUser) BroadcastEngine.setBackZoom(value)
        }
        pendingOverlay = try {
            OverlayCamera.valueOf(prefs.getString("screenOverlay", null) ?: "NONE")
        } catch (e: Exception) { OverlayCamera.NONE }
        binding.btnScreenCamFront.setOnClickListener { toggleScreenOverlay(OverlayCamera.FRONT) }
        binding.btnScreenCamBack.setOnClickListener { toggleScreenOverlay(OverlayCamera.BACK) }
        val toggleTorch = android.view.View.OnClickListener {
            BroadcastEngine.setTorch(!BroadcastEngine.stateFlow.value.torchOn)
        }
        val toggleMacro = android.view.View.OnClickListener {
            BroadcastEngine.setBackMacro(!BroadcastEngine.stateFlow.value.backMacro)
        }
        binding.btnTorch.setOnClickListener(toggleTorch)
        binding.btnMacro.setOnClickListener(toggleMacro)
        // Mandos flotantes de la pantalla completa: hacen lo mismo que los de abajo.
        binding.fsFront.setOnClickListener { onSourceButtonClicked(VideoSource.FRONT_CAMERA) }
        binding.fsBack.setOnClickListener { onSourceButtonClicked(VideoSource.BACK_CAMERA) }
        binding.fsScreen.setOnClickListener { onSourceButtonClicked(VideoSource.SCREEN) }
        binding.fsMic.setOnClickListener { onMicButtonClicked() }
        binding.fsFrontTorch.setOnClickListener(toggleTorch)
        binding.fsBackTorch.setOnClickListener(toggleTorch)
        binding.fsMacro.setOnClickListener(toggleMacro)
        binding.fsScreenFront.setOnClickListener { toggleScreenOverlay(OverlayCamera.FRONT) }
        binding.fsScreenBack.setOnClickListener { toggleScreenOverlay(OverlayCamera.BACK) }
        binding.fsZoom.setOnClickListener { resetZoom() }
        binding.fsPause.setOnClickListener {
            BroadcastEngine.setPaused(!BroadcastEngine.stateFlow.value.paused)
        }
        binding.fsStop.setOnClickListener { confirmStopFromFullscreen() }
        binding.fsQr.setOnClickListener { showQrDialog() }
        fsLeftHanded = prefs.getBoolean("fsLeftHanded", true)
        binding.fsSide.setOnClickListener {
            fsLeftHanded = !fsLeftHanded
            prefs.edit().putBoolean("fsLeftHanded", fsLeftHanded).apply()
            layoutFullscreenArc()
            fitChatToOrientation()
        }
        binding.fsHide.setOnClickListener {
            fsControlsHidden = !fsControlsHidden
            updateFullscreenControls()
        }
        binding.fsCall.setOnClickListener { FriendsDialog.showCall(this, serverUrl()) }
        binding.fsPrivate.setOnClickListener {
            val on = !BroadcastEngine.stateFlow.value.privateCall
            BroadcastEngine.setPrivateCall(on)
            Toast.makeText(this,
                if (on) "🔒 Llamada privada: solo os veis tú y tus invitados. Quien mira ve un aviso."
                else "📡 En el directo: tus invitados salen en la cuadrícula que ven todos.",
                Toast.LENGTH_LONG).show()
        }
        observeGuests()
        // El giro del móvil solo se vigila con la app a la vista.
        lifecycle.addObserver(androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START ->
                    if (rotationListener.canDetectOrientation()) rotationListener.enable()
                Lifecycle.Event.ON_STOP -> rotationListener.disable()
                else -> {}
            }
        })
        binding.fsOverlay.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) layoutFullscreenArc()
        }
        setupPreviewGestures()
        previewHidden = prefs.getBoolean("previewHidden", false)
        binding.btnHidePreview.setOnClickListener { setPreviewHidden(true) }
        binding.btnShowPreview.setOnClickListener { setPreviewHidden(false) }
        binding.btnPreviewFullscreen.setOnClickListener { setPreviewFullscreen(!previewFullscreen) }
        onBackPressedDispatcher.addCallback(this, previewBackCallback)
        binding.sliderFocus.addOnChangeListener { _, value, fromUser ->
            if (fromUser) BroadcastEngine.setMacroFocusPosition(value)
        }

        binding.txtZoom.setOnClickListener { resetZoom() }

        // Sin emitir: empieza la emisión y lleva a la pantalla completa, donde están todos
        // los mandos. Emitiendo: vuelve a la pantalla completa (se detiene desde ⏹ o
        // desde la notificación).
        binding.btnStartStop.setOnClickListener {
            if (BroadcastEngine.stateFlow.value.isRunning || pendingStart) {
                setPreviewFullscreen(true)
            } else {
                startBroadcastFlow()
            }
        }

        binding.btnCopyUrl.setOnClickListener { copyToClipboard(currentLink(), "Enlace copiado") }

        binding.btnShareUrl.setOnClickListener {
            val url = currentLink()
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, url)
            }
            startActivity(Intent.createChooser(intent, "Compartir enlace"))
        }

        binding.btnShareQr.setOnClickListener { shareQrImage(currentLink(), "Escanea para ver el directo", R.mipmap.ic_launcher) }

        binding.btnConversation.setOnClickListener { showConversationDialog() }
        binding.btnEndConversation.setOnClickListener { BroadcastEngine.stopConversation() }
        binding.btnRemoteMute.setOnClickListener {
            BroadcastEngine.setConversationMuted(!BroadcastEngine.conversationState.value.remoteMuted)
        }
        binding.btnRemoteFullscreen.setOnClickListener { setConversationFullscreen(!conversationFullscreen) }
        onBackPressedDispatcher.addCallback(this, fullscreenBackCallback)

        binding.btnChatHide.setOnClickListener { setChatHidden(true) }
        binding.btnChatShow.setOnClickListener { setChatHidden(false) }
        // Deja siempre sitio debajo del contenido para el chat flotante (o su
        // burbuja), así nada queda tapado: se puede bajar hasta el final igual.
        binding.cardChat.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateScrollPadding() }

        binding.btnSendChat.setOnClickListener { if (sendButtonRecords()) startChatVoice() else sendChatFromInput() }
        binding.inputChatMessage.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = updateSendButton()
        })
        updateSendButton()
        binding.btnChatVoiceCancel.setOnClickListener { if (voiceStep != VoiceStep.SENDING) cancelChatVoice() }
        binding.btnChatPhoto.setOnClickListener {
            chatPhotoPicker.launch(
                androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        binding.btnChatPhotoCancel.setOnClickListener { clearChatPhotos() }
        // Imágenes pegadas (menú «Pegar» o el portapapeles del teclado). El texto se pega como siempre.
        androidx.core.view.ViewCompat.setOnReceiveContentListener(
            binding.inputChatMessage, arrayOf("image/*")
        ) { _, payload ->
            val parts = payload.partition { it.uri != null }
            parts.first?.let { p -> attachChatPhotos((0 until p.clip.itemCount).mapNotNull { p.clip.getItemAt(it).uri }, p) }
            parts.second
        }
        binding.btnChatReplyCancel.setOnClickListener { setChatReply(null) }
        binding.inputChatMessage.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendChatFromInput()
                true
            } else {
                false
            }
        }

        updateSourceButtonStates()
        updateAudioButtonStates()
        if (!BroadcastEngine.stateFlow.value.isRunning) showPreviewLink()
        observeState()
        observeControlsNotification()
        observeChat()
        observeChatAudio()
        observeConversation()
        observeLocalPreview()
        observeRestream()
        observePodcast()
        PodcastService.recoverOrphans(this)
        handleStartIntent(intent)
        handleFriendLink(intent)
        observePodcastCalls()
        binding.btnFriends.setOnClickListener { FriendsDialog.showManage(this, serverUrl()) { f -> callFromFriends(f) } }
        binding.btnProfile.setOnClickListener { FriendsDialog.showProfile(this) }
        binding.guestGrid.onExpel = { t -> FriendsDialog.confirmExpel(this, t) { BroadcastEngine.expelGuest(t.identity) } }
        binding.btnPodcastInvite.setOnClickListener {
            if (PodcastCall.open.value) startActivity(Intent(this, PodcastCallActivity::class.java))
            else FriendsDialog.showManage(this, serverUrl()) { f -> callFromFriends(f) }
        }
        if (BuildConfig.PLAY) {
            binding.txtAppVersion.text = "QuickStream ${Updater.installedVersion(this)} · Privacidad y seguridad"
            binding.txtAppVersion.setOnClickListener { FriendsDialog.showSafety(this, serverUrl()) }
            if (!Safety.termsAccepted) FriendsDialog.showTerms(this, serverUrl())
        } else {
            binding.txtAppVersion.text = "QuickStream ${Updater.installedVersion(this)} · Buscar actualizaciones"
            binding.txtAppVersion.setOnClickListener { checkForUpdate(force = true) }
        }
        binding.btnShareApp.setOnClickListener { showShareAppDialog() }
    }

    // ---- Actualizaciones (ver Updater) ----

    private var updateDialogOpen = false

    /** Mira si hay versión nueva. Emitiendo o grabando, nunca: instalar lo cortaría. */
    private fun checkForUpdate(force: Boolean, startNow: Boolean = false) {
        if (BroadcastEngine.stateFlow.value.isRunning || updateDialogOpen) {
            if (force) Toast.makeText(this, "Termina la emisión para actualizar", Toast.LENGTH_SHORT).show()
            return
        }
        if (PodcastRecorder.state.value.status != PodcastStatus.IDLE) {
            if (force) Toast.makeText(this, "Termina el podcast para actualizar", Toast.LENGTH_SHORT).show()
            return
        }
        if (force) Toast.makeText(this, if (startNow) "Permiso activado: sigue la actualización" else "Buscando actualizaciones…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val update = Updater.check(this@MainActivity, force)
            when {
                update != null -> if (!BroadcastEngine.stateFlow.value.isRunning && !updateDialogOpen &&
                    PodcastRecorder.state.value.status == PodcastStatus.IDLE) showUpdateDialog(update, startNow)
                startNow ->
                    Toast.makeText(this@MainActivity, "No se pudo seguir. Toca «Buscar actualizaciones», abajo del todo.", Toast.LENGTH_LONG).show()
                force && update == null ->
                    Toast.makeText(this@MainActivity, "Ya tienes la última versión", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Antes del aviso del móvil (en algunos, un «Peligro» en rojo), explica con palabras
     * sencillas por qué hace falta el permiso y qué tocar. Al volver, sigue sola (onStart).
     */
    private fun showInstallPermissionDialog() {
        val d = com.quickstream.app.databinding.DialogPodcastConfirmBinding.inflate(layoutInflater)
        val xiaomi = listOf(android.os.Build.MANUFACTURER, android.os.Build.BRAND)
            .any { it.lowercase() in listOf("xiaomi", "redmi", "poco") }
        d.txtConfirmTitle.text = "Falta un permiso"
        d.txtConfirmMessage.gravity = android.view.Gravity.START
        d.txtConfirmMessage.text = "QuickStream no está en Play Store: se actualiza sola desde su página de GitHub. " +
            "Por eso tu móvil te pide permiso y te avisa de los riesgos. Es un aviso general, no significa que haya encontrado un virus.\n\n" +
            (if (xiaomi) "1. Activa «Permitir de esta fuente».\n2. Si sale «Peligro», léelo, marca el círculo de abajo y pulsa OK (puede tardar unos segundos en encenderse).\n3. Vuelve atrás: la actualización sigue sola."
             else "1. Activa «Permitir de esta fuente» (o «Confiar en esta fuente»).\n2. Vuelve atrás: la actualización sigue sola.") +
            "\n\nEl permiso vale solo para QuickStream y lo puedes quitar cuando quieras en los ajustes. Android te preguntará antes de instalar."
        d.btnConfirmCancel.text = "Ahora no"
        d.btnConfirmOk.text = "Ir al permiso"
        // En un móvil pequeño o con la letra grande no cabe entera: se desplaza.
        val dialog = styledDialog(android.widget.ScrollView(this).apply { addView(d.root) })
        updateDialogOpen = true
        dialog.setOnDismissListener { updateDialogOpen = false }
        d.btnConfirmCancel.setOnClickListener { dialog.dismiss() }
        d.btnConfirmOk.setOnClickListener {
            dialog.dismiss()
            Updater.openInstallPermission(this)
        }
        dialog.show()
    }

    private fun showUpdateDialog(update: AppUpdate, startNow: Boolean = false) {
        val d = com.quickstream.app.databinding.DialogPodcastConfirmBinding.inflate(layoutInflater)
        d.txtConfirmTitle.text = "Nueva versión ${update.version}"
        val notes = update.notes.lines().filter { it.isNotBlank() && !it.startsWith("Nota:") }.take(8).joinToString("\n")
        d.txtConfirmMessage.text = (if (notes.isNotEmpty()) "$notes\n\n" else "") +
            "Se descarga aquí mismo y se instala encima: no pierdes nada."
        d.btnConfirmCancel.text = "Ahora no"
        d.btnConfirmOk.text = "Actualizar"
        val dialog = styledDialog(d.root)
        dialog.setCancelable(false)
        updateDialogOpen = true
        dialog.setOnDismissListener { updateDialogOpen = false }
        d.btnConfirmCancel.setOnClickListener {
            Updater.skip(this, update.version)
            dialog.dismiss()
        }
        d.btnConfirmOk.setOnClickListener {
            if (!Updater.canInstall(this)) {
                dialog.dismiss()
                showInstallPermissionDialog()
                return@setOnClickListener
            }
            d.btnConfirmOk.isEnabled = false
            d.btnConfirmCancel.isEnabled = false
            d.btnConfirmOk.text = "Descargando…"
            lifecycleScope.launch {
                val apk = Updater.download(this@MainActivity, update) { pct ->
                    if (pct >= 0) d.btnConfirmOk.text = "Descargando… $pct %"
                }
                if (apk == null) {
                    Toast.makeText(this@MainActivity, "No se pudo descargar. Inténtalo con mejor conexión.", Toast.LENGTH_LONG).show()
                    d.btnConfirmOk.isEnabled = true
                    d.btnConfirmCancel.isEnabled = true
                    d.btnConfirmOk.text = "Reintentar"
                    return@launch
                }
                dialog.dismiss()
                Updater.install(this@MainActivity, apk)
            }
        }
        dialog.show()
        if (startNow) d.btnConfirmOk.performClick()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleStartIntent(intent)
        handleFriendLink(intent)
    }

    /**
     * Tocar a un amigo en 👥 Amigos: emitiendo, sale contigo en el directo (y en el podcast,
     * si lo estás grabando); solo grabando un podcast, entra a hablar en él; sin nada en marcha, empieza el directo
     * y la llamada sale en cuanto estés en directo.
     */
    private fun callFromFriends(f: Friend) {
        if (Friends.myName.isEmpty()) {
            Toast.makeText(this, "Consejo: pon tu nombre en 👥 Amigos para que sepan quién llama", Toast.LENGTH_LONG).show()
        }
        val podcast = PodcastRecorder.state.value.status
        val live = BroadcastEngine.stateFlow.value.isRunning || pendingStart
        if (!live && (podcast == PodcastStatus.RECORDING || podcast == PodcastStatus.PAUSED)) {
            val err = PodcastCall.callFriend(this, f)
            Toast.makeText(this, err ?: "🎙️ Llamando a ${f.name} a tu podcast…", Toast.LENGTH_SHORT).show()
            if (err == null) startActivity(Intent(this, PodcastCallActivity::class.java))
            return
        }
        val s = BroadcastEngine.stateFlow.value
        if (s.isRunning) {
            if (s.activeSource == VideoSource.SCREEN && !s.guestMode) {
                Toast.makeText(this, "Compartiendo pantalla no se puede llamar: pasa a una cámara", Toast.LENGTH_LONG).show()
                return
            }
            setPreviewFullscreen(true)
            Toast.makeText(this, "Llamando a ${f.name}…", Toast.LENGTH_SHORT).show()
            BroadcastEngine.callFriend(f)
            return
        }
        if (pendingStart) { BroadcastEngine.callFriendWhenLive(f); return }
        BroadcastEngine.callFriendWhenLive(f)
        Toast.makeText(this, "Empezando el directo para llamar a ${f.name}…", Toast.LENGTH_SHORT).show()
        startBroadcastFlow()
    }

    private fun serverUrl(): String =
        binding.inputServerUrl.text?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SERVER_URL

    private var friendRequestOpen = false

    private fun showNextFriendRequest() {
        if (friendRequestOpen || isFinishing || BroadcastEngine.stateFlow.value.isRunning) return
        val r = Friends.nextRequest() ?: return
        friendRequestOpen = true
        FriendsDialog.showRequest(this, r) {
            friendRequestOpen = false
            if (!isDestroyed) showNextFriendRequest()
        }
    }

    // Con la app a la vista, conectado para ver qué amigos están y recibir llamadas.
    override fun onStart() {
        super.onStart()
        Friends.acquire(serverUrl())
        askNotificationsOnce()
        // De vuelta de los ajustes, con el permiso dado: la actualización sigue sola.
        val asked = Updater.takePermissionRequest(this)
        when {
            !asked -> checkForUpdate(force = false)
            Updater.canInstall(this) -> checkForUpdate(force = true, startNow = true)
            else -> Toast.makeText(this, "Sin el permiso no se puede actualizar. Puedes intentarlo otra vez en «Buscar actualizaciones», abajo del todo.", Toast.LENGTH_LONG).show()
        }
    }

    /** Enlace de amigo (página /amigo → quickstream://amigo?id=…&n=…): pregunta si añadirlo. */
    private fun handleFriendLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "quickstream" || data.host != "amigo") return
        intent.data = null
        FriendsDialog.confirmAdd(this, data.getQueryParameter("id").orEmpty(), data.getQueryParameter("n").orEmpty())
    }

    /** «Iniciar» desde la notificación cuando hacía falta abrir la app (permisos o pantalla). */
    private fun handleStartIntent(intent: Intent?) {
        if (intent?.getStringExtra(EXTRA_START_TOKEN) != ControlsNotification.startToken) return
        intent.removeExtra(EXTRA_START_TOKEN)
        if (intent.getBooleanExtra(EXTRA_SHARE_SCREEN, false)) {
            intent.removeExtra(EXTRA_SHARE_SCREEN)
            shareWholeScreen()
            return
        }
        if (!BroadcastEngine.stateFlow.value.isRunning && !pendingStart) startBroadcastFlow()
    }

    // ---- Emitir también en YouTube / Twitch ----

    private fun onPlatformClicked(platform: StreamPlatform) {
        val dest = Restreamer.state.value[platform] ?: return
        when {
            dest.enabled -> Restreamer.setEnabled(platform, false)
            !Restreamer.hasKey(platform) -> showStreamKeyDialog(platform)
            else -> {
                Restreamer.setEnabled(platform, true)
                if (!BroadcastEngine.stateFlow.value.isRunning) {
                    Toast.makeText(this, "${platform.label} se conectará al iniciar la transmisión", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun copyToClipboard(text: String, toast: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("URL", text))
        Toast.makeText(this, toast, Toast.LENGTH_SHORT).show()
    }

    /**
     * Copia el enlace público del directo en YouTube/Twitch. La clave no dice de qué
     * canal es: si aún no se ha indicado, se pide una vez y luego se copia.
     */
    private fun copyPlatformLink(platform: StreamPlatform) {
        val url = Restreamer.channelUrl(platform)
        if (url != null) {
            copyToClipboard(url, "Enlace de ${platform.label} copiado")
        } else {
            showStreamKeyDialog(platform, forChannel = true)
        }
    }

    /** Comparte como imagen el QR del directo en YouTube/Twitch (pide el canal si falta). */
    private fun sharePlatformQr(platform: StreamPlatform) {
        val url = Restreamer.channelUrl(platform)
        if (url != null) {
            shareQrImage(url, "Escanea para ver el directo en ${platform.label}", platformLogo(platform))
        } else {
            showStreamKeyDialog(platform, forChannel = true, channelAction = ChannelAction.SHARE_QR)
        }
    }

    private fun platformLogo(platform: StreamPlatform): Int = when (platform) {
        StreamPlatform.YOUTUBE -> R.drawable.ic_youtube
        StreamPlatform.TWITCH -> R.drawable.ic_twitch
    }

    /** Qué hacer con el enlace del canal tras indicarlo en el diálogo. */
    private enum class ChannelAction { COPY, SHARE_QR }

    /**
     * Pide (o deja cambiar) la clave de retransmisión y el canal de la plataforma.
     * Con [forChannel] se abre para indicar el canal y copiar su enlace (o compartir
     * su QR, según [channelAction]): no enciende la plataforma y la clave puede quedarse vacía.
     */
    private fun showStreamKeyDialog(
        platform: StreamPlatform,
        forChannel: Boolean = false,
        channelAction: ChannelAction = ChannelAction.COPY,
    ) {
        val d = com.quickstream.app.databinding.DialogStreamKeyBinding.inflate(layoutInflater)
        d.txtKeyTitle.text = "Conectar con ${platform.label}"
        d.txtKeyExplain.text = when (platform) {
            StreamPlatform.YOUTUBE ->
                "Copia la «Clave de transmisión» de YouTube Studio (Emitir en directo → Emisión) y pégala aquí. " +
                    "La primera vez, YouTube puede tardar hasta 24 h en activar los directos de tu canal."
            StreamPlatform.TWITCH ->
                "Copia tu «Clave principal de transmisión» del panel de Twitch (Configuración → Transmisión) y pégala aquí."
        }
        val saved = Restreamer.streamKey(platform)
        if (saved != null) {
            d.inputStreamKey.setText(saved)
            d.btnRemoveKey.visibility = android.view.View.VISIBLE
        }
        d.inputChannel.hint = when (platform) {
            StreamPlatform.YOUTUBE -> "@tucanal"
            StreamPlatform.TWITCH -> "Tu usuario de Twitch"
        }
        Restreamer.channelInput(platform)?.let { d.inputChannel.setText(it) }
        if (forChannel) {
            // Solo el canal: la clave ni se enseña (no hace falta para copiar el enlace).
            d.txtKeyTitle.text = "Enlace de ${platform.label}"
            val sharing = channelAction == ChannelAction.SHARE_QR
            d.txtKeyExplain.text = when (platform) {
                StreamPlatform.YOUTUBE -> "Escribe tu @canal (o pega el enlace de tu canal). " +
                    if (sharing) "Se compartirá el QR que lleva a tu directo." else "Se copiará el enlace que lleva a tu directo."
                StreamPlatform.TWITCH -> "Escribe tu nombre de usuario de Twitch. " +
                    if (sharing) "Se compartirá el QR de tu canal, donde se ve el directo." else "Se copiará el enlace de tu canal, donde se ve el directo."
            }
            listOf(d.btnOpenKeyPage, d.inputStreamKey, d.txtKeyNote, d.btnRemoveKey)
                .forEach { it.visibility = android.view.View.GONE }
            d.btnKeySave.text = if (sharing) "Compartir" else "Copiar"
            d.inputChannel.requestFocus()
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(d.root).create()
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT), dp(20)
            )
        )
        d.btnOpenKeyPage.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(platform.keyHelpUrl)))
            } catch (e: Exception) {
                Toast.makeText(this, "No hay navegador para abrir la página", Toast.LENGTH_SHORT).show()
            }
        }
        d.btnRemoveKey.setOnClickListener {
            Restreamer.saveKey(platform, null)
            Toast.makeText(this, "Clave de ${platform.label} borrada", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        d.btnKeyCancel.setOnClickListener { dialog.dismiss() }
        // Guardar o quitar la clave cambia el botón (⚙️ Configurar ↔ 📡 Emitir aquí)
        // aunque no cambie el estado de la emisión.
        dialog.setOnDismissListener { renderRestream(Restreamer.state.value) }
        d.btnKeySave.setOnClickListener {
            val key = d.inputStreamKey.text?.toString()?.trim().orEmpty()
            val channel = d.inputChannel.text?.toString()?.trim().orEmpty()
            val keyNeeded = !forChannel
            if (keyNeeded && (key.length < 8 || key.contains(' ') || (key.contains("://") && key.count { it == '/' } < 4))) {
                d.inputStreamKey.error = "Eso no parece una clave de ${platform.label}"
                return@setOnClickListener
            }
            if (forChannel && channel.isEmpty()) {
                d.inputChannel.error = "Escribe tu canal para poder copiar el enlace"
                return@setOnClickListener
            }
            if (platform.publicUrl(channel) == null && channel.isNotEmpty()) {
                d.inputChannel.error = when (platform) {
                    StreamPlatform.YOUTUBE -> "Escribe tu @canal o pega el enlace de tu canal"
                    StreamPlatform.TWITCH -> "Escribe solo tu nombre de usuario"
                }
                return@setOnClickListener
            }
            Restreamer.saveChannel(platform, channel)
            if (keyNeeded) Restreamer.saveKey(platform, key)
            if (forChannel) {
                Restreamer.channelUrl(platform)?.let {
                    when (channelAction) {
                        ChannelAction.COPY -> copyToClipboard(it, "Enlace de ${platform.label} copiado")
                        ChannelAction.SHARE_QR -> shareQrImage(it, "Escanea para ver el directo en ${platform.label}", platformLogo(platform))
                    }
                }
            } else {
                Restreamer.setEnabled(platform, true)
            }
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun observeRestream() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Restreamer.state.collect { renderRestream(it) }
            }
        }
    }

    private fun renderRestream(states: Map<StreamPlatform, RestreamDestination>) {
        val lines = mutableListOf<String>()
        mapOf(StreamPlatform.YOUTUBE to binding.btnYoutube, StreamPlatform.TWITCH to binding.btnTwitch)
            .forEach { (platform, button) ->
                val d = states[platform] ?: RestreamDestination()
                tintButton(button, d.enabled)
                // Sin clave: configurar. Con clave: apagado / preparado / en directo.
                button.text = when {
                    !Restreamer.hasKey(platform) -> "⚙️ Configurar"
                    d.status == RestreamStatus.LIVE -> "🔴 En directo"
                    d.status == RestreamStatus.CONNECTING -> "⏳ Conectando…"
                    d.status == RestreamStatus.RETRYING -> "🔄 Reconectando…"
                    d.status == RestreamStatus.READY -> "✅ Preparado"
                    else -> "📡 Emitir aquí"
                }
                when (d.status) {
                    RestreamStatus.ERROR, RestreamStatus.RETRYING ->
                        d.message?.let { lines.add("${platform.label}: $it") }
                    else -> {}
                }
            }
        binding.txtRestreamStatus.text = lines.joinToString("\n")
        binding.txtRestreamStatus.visibility =
            if (lines.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }

    // ---- Vista previa de la emisión (lo que ven los espectadores) ----

    private var localRendererReady = false
    // Contexto gráfico con el que se preparó la vista previa. Cada emisión crea uno
    // nuevo y libera el anterior: si no se vuelve a preparar, la imagen sale en negro.
    private var localRendererEgl: org.webrtc.EglBase.Context? = null
    private var localAttached: org.webrtc.VideoTrack? = null
    // Oculta a mano: no se pinta nada (ahorra batería y calor), la emisión no cambia.
    // Se recuerda para la próxima vez.
    private var previewHidden = false

    private fun setPreviewHidden(hidden: Boolean) {
        previewHidden = hidden
        prefs.edit().putBoolean("previewHidden", hidden).apply()
        renderLocalPreview(BroadcastEngine.localPreview.value)
    }

    private fun observeLocalPreview() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BroadcastEngine.localPreview.collect { renderLocalPreview(it) }
            }
        }
    }

    /**
     * Pinta la imagen que sale en directo. Solo con cámara: con la pantalla compartida
     * se vería la propia app dentro de sí misma, sin ninguna utilidad.
     */
    private fun renderLocalPreview(preview: LocalPreview) {
        val available = if (preview.isCamera) preview.track else null
        val track = if (previewHidden) null else available
        closePreviewFullscreenIfGone(preview)
        // Ampliada se queda aunque no haya imagen (pantalla compartida, solo audio): así
        // siguen a mano sus mandos y el botón de salir.
        binding.localPreviewFrame.visibility =
            if (track != null || previewFullscreen) android.view.View.VISIBLE else android.view.View.GONE
        updateFullscreenNoVideo()
        binding.btnShowPreview.visibility =
            if (available != null && previewHidden) android.view.View.VISIBLE else android.view.View.GONE
        if (track === localAttached) return
        detachLocalPreview()
        if (track == null) return
        val egl = BroadcastEngine.eglContext() ?: return
        if (localRendererReady && localRendererEgl !== egl) {
            binding.localRenderer.release()
            localRendererReady = false
        }
        if (!localRendererReady) {
            binding.localRenderer.init(egl, null)
            localRendererEgl = egl
            binding.localRenderer.setScalingType(org.webrtc.RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            binding.localRenderer.setEnableHardwareScaler(true)
            localRendererReady = true
        }
        try {
            track.addSink(binding.localRenderer)
            localAttached = track
        } catch (e: Exception) { /* pista ya liberada: llegará la nueva */ }
    }

    // ---- Vista previa a pantalla completa, con el chat flotando encima ----

    private var previewFullscreen = false
    // Sitio de la vista previa en su tarjeta, para devolverla igual que estaba.
    private var previewCardParams: android.view.ViewGroup.LayoutParams? = null
    private var chatHiddenBeforePreview = true
    private var previewGoneJob: kotlinx.coroutines.Job? = null
    private val previewBackCallback = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (!binding.guestGrid.unfocus()) setPreviewFullscreen(false)
        }
    }

    /**
     * Amplía lo que se está emitiendo. Como en [setConversationFullscreen], la misma caja
     * pasa de la tarjeta a una capa sobre toda la app, pero por debajo del chat: este se
     * abre solo, translúcido, y se puede plegar en su burbuja como siempre.
     */
    private fun setPreviewFullscreen(on: Boolean) {
        if (on == previewFullscreen) return
        previewFullscreen = on
        previewBackCallback.isEnabled = on
        previewGoneJob?.cancel()
        previewGoneJob = null
        val gone = android.view.View.GONE
        val visible = android.view.View.VISIBLE
        val fill = android.view.ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        val frame = binding.localPreviewFrame
        val bars = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        if (on) previewCardParams = frame.layoutParams
        (frame.parent as? android.view.ViewGroup)?.removeView(frame)
        if (on) {
            // Debajo de todo: los mandos flotantes y el aviso quedan por encima de la imagen.
            binding.previewFullscreen.addView(frame, 0, android.widget.FrameLayout.LayoutParams(fill, fill))
            // Con el tamaño justo de la imagen: ocupando toda la capa se recortaría, y aquí
            // interesa ver exactamente lo que se emite.
            binding.localRenderer.layoutParams =
                android.widget.FrameLayout.LayoutParams(wrap, wrap, android.view.Gravity.CENTER)
            bars.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            // El chat sigue como estaba (plegado en su burbuja si lo estaba): no se abre
            // solo encima de la imagen. Se abre tocando 💬.
            chatHiddenBeforePreview = !chatLive || chatHidden
        } else {
            // Al salir (✕, atrás, fin de la emisión), la app vuelve a su vertical de siempre.
            fullscreenByRotation = false
            backToPortrait()
            val card = binding.btnShowPreview.parent as android.view.ViewGroup
            card.addView(frame, card.indexOfChild(binding.btnShowPreview), previewCardParams)
            binding.localRenderer.layoutParams = android.widget.FrameLayout.LayoutParams(fill, fill)
            bars.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            if (chatLive && chatHiddenBeforePreview) setChatHidden(true)
        }
        binding.previewFullscreen.visibility = if (on) visible else gone
        binding.fsOverlay.visibility = if (on) visible else gone
        // Ampliada, la burbuja del chat se coloca junto a 🙈 (ver layoutFullscreenArc);
        // fuera, vuelve a su esquina de abajo a la derecha.
        binding.chatFab.layoutParams =
            (binding.chatFab.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
                gravity = if (on) android.view.Gravity.TOP or android.view.Gravity.START
                    else android.view.Gravity.BOTTOM or android.view.Gravity.END
                setMargins(if (on) 0 else dp(16), if (on) 0 else dp(16), if (on) 0 else dp(16), if (on) 0 else dp(16))
            }
        if (!on) {
            binding.chatFab.translationX = 0f
            binding.chatFab.translationY = 0f
        }
        fitChatToOrientation()
        // Las dos imágenes se pintan en la misma capa del sistema: sin esto, la de la
        // conversación podría asomar por encima de la ampliada.
        binding.remoteRenderer.visibility = if (on) android.view.View.INVISIBLE else visible
        binding.btnHidePreview.visibility = if (on) gone else visible
        // Abajo está el chat: ampliada, el botón y la ayuda pasan arriba.
        binding.btnPreviewFullscreen.text = if (on) "✕" else "⛶"
        binding.btnPreviewFullscreen.contentDescription =
            if (on) "Salir de pantalla completa" else "Ver a pantalla completa"
        setPreviewGravity(
            binding.btnPreviewFullscreen,
            (if (on) android.view.Gravity.TOP else android.view.Gravity.BOTTOM) or android.view.Gravity.END
        )
        setPreviewGravity(
            binding.txtPreviewHint,
            (if (on) android.view.Gravity.TOP else android.view.Gravity.BOTTOM) or android.view.Gravity.CENTER_HORIZONTAL,
            topMargin = if (on) dp(56) else 0
        )
        // Translúcido y sin sombra (se transparentaría) solo mientras flota sobre la imagen.
        binding.cardChat.setBackgroundResource(if (on) R.drawable.bg_chat_float_video else R.drawable.bg_chat_float)
        binding.cardChat.elevation = if (on) 0f else dp(10).toFloat()
        // Fuera de la pantalla completa, sin imagen, la caja vuelve a ocultarse.
        renderLocalPreview(BroadcastEngine.localPreview.value)
        updateFullscreenControls()
    }

    /** Sin imagen de cámara en pantalla completa: un texto que explica por qué. */
    private fun updateFullscreenNoVideo() {
        val preview = BroadcastEngine.localPreview.value
        val noVideo = previewFullscreen && !(preview.isCamera && preview.track != null)
        binding.txtFullscreenNoVideo.visibility = if (noVideo) android.view.View.VISIBLE else android.view.View.GONE
        if (!noVideo) return
        binding.txtFullscreenNoVideo.text = when (currentSource()) {
            VideoSource.SCREEN -> "🖥️ Compartiendo la pantalla\n\nAquí no se ve para no meter la app dentro de sí misma"
            VideoSource.NONE -> "🎙️ Solo audio\n\nElige una cámara o la pantalla con los botones"
            else -> "Abriendo la cámara…"
        }
    }

    /**
     * Mandos flotantes de la pantalla completa: las tres fuentes y el micro, y debajo de
     * la fuente activa sus botones pequeños (flash si la cámara tiene, macro y zoom en la
     * trasera, cámara encima con la pantalla). Mismos colores que los de abajo.
     */
    private fun updateFullscreenControls() {
        if (!previewFullscreen) return
        val state = BroadcastEngine.stateFlow.value
        val src = currentSource()
        val running = state.isRunning
        fun show(view: android.view.View, on: Boolean) {
            view.visibility = if (on) android.view.View.VISIBLE else android.view.View.GONE
        }
        tintButton(binding.fsFront, src == VideoSource.FRONT_CAMERA)
        tintButton(binding.fsBack, src == VideoSource.BACK_CAMERA)
        // Con invitados la cámara la lleva LiveKit: sin pausa, flash, macro ni zoom.
        val guest = state.guestMode
        tintButton(binding.fsScreen, src == VideoSource.SCREEN)
        tintButton(binding.fsMic, currentMic())
        binding.fsMic.text = if (currentMic()) "🎙️" else "🔇"
        // En pausa se resalta (amarillo) con ▶ para reanudar.
        tintButton(binding.fsPause, state.paused, enabled = running && !guest)
        binding.fsPause.text = if (state.paused) "▶" else "⏸"
        binding.fsPause.contentDescription = if (state.paused) "Reanudar la emisión" else "Pausar la emisión"
        tintButton(binding.fsStop, false, enabled = running)
        tintButton(binding.fsQr, false, enabled = state.viewerUrl != null)
        // Sin contarte a ti (tu propio visor abierto, p. ej. en el ordenador).
        val others = maxOf(0, state.viewerCount - 1)
        binding.fsViewers.text = if (state.paused) "⏸ En pausa · 👁 $others" else "👁 $others"
        binding.fsViewers.contentDescription =
            if (others == 1) "1 espectador" else "$others espectadores"

        val torch = running && !guest && BroadcastEngine.hasTorch()
        show(binding.fsFrontTorch, torch && src == VideoSource.FRONT_CAMERA)
        show(binding.fsBackTorch, torch && src == VideoSource.BACK_CAMERA)
        tintButton(binding.fsFrontTorch, state.torchOn)
        tintButton(binding.fsBackTorch, state.torchOn)

        val back = backCameraLive() && !guest
        show(binding.fsMacro, back)
        tintButton(binding.fsMacro, state.backMacro)
        val range = BroadcastEngine.backZoomRange()
        show(binding.fsZoom, back && range.endInclusive > range.start)
        binding.fsZoom.text = formatZoom(BroadcastEngine.backZoom())

        // La primera llamada, solo con cámara (o sin imagen): la pantalla ya compartida no pasa a
        // LiveKit. Con invitados dentro, se puede compartir y seguir llamando.
        tintButton(binding.fsCall, guest, enabled = running && (guest || src != VideoSource.SCREEN))
        renderPrivateButton()

        val screen = src == VideoSource.SCREEN && !guest
        show(binding.fsScreenFront, screen)
        show(binding.fsScreenBack, screen)
        if (screen) {
            val o = currentOverlay()
            tintButton(binding.fsScreenFront, o == OverlayCamera.FRONT)
            tintButton(binding.fsScreenBack, o == OverlayCamera.BACK)
        }
        updateFullscreenNoVideo()
        applyFullscreenControlsHidden()
        layoutFullscreenArc()
    }

    // Mandos de la pantalla completa a la izquierda (zurdo) o a la derecha (diestro).
    private var fsLeftHanded = true
    // Mandos escondidos con 🙈 para ver la imagen limpia; solo queda el botón de sacarlos.
    private var fsControlsHidden = false

    /** Esconde (o vuelve a sacar) todos los mandos de la pantalla completa menos 🙈. */
    private fun applyFullscreenControlsHidden() {
        val all = listOf(
            binding.fsFront, binding.fsBack, binding.fsMic, binding.fsScreen,
            binding.fsPause, binding.fsStop, binding.fsQr, binding.fsSide, binding.fsCall
        )
        renderPrivateButton()
        val subs = listOf(
            binding.fsFrontTorch, binding.fsBackTorch, binding.fsMacro, binding.fsZoom,
            binding.fsScreenFront, binding.fsScreenBack
        )
        val gone = android.view.View.GONE
        // Los grandes siempre están; los pequeños ya los ha decidido updateFullscreenControls.
        all.forEach { it.visibility = if (fsControlsHidden) gone else android.view.View.VISIBLE }
        if (fsControlsHidden) subs.forEach { it.visibility = gone }
        binding.fsHide.text = if (fsControlsHidden) "🎛️" else "🙈"
        binding.fsHide.contentDescription = if (fsControlsHidden) "Mostrar los mandos" else "Ocultar los mandos"
        // Siempre morado: es un interruptor de la vista, no algo que se emita.
        tintButton(binding.fsHide, false)
    }

    // ---- Girar el móvil: la vista previa pasa a pantalla completa, en horizontal ----

    // Cuadrante del móvil: 0 vertical, 1 girado con la parte de arriba a la derecha,
    // 2 boca abajo, 3 con la parte de arriba a la izquierda.
    private var deviceQuadrant = 0
    // La pantalla completa la ha abierto el giro (y el giro la cierra al volver a vertical).
    private var fullscreenByRotation = false

    private val rotationListener by lazy {
        object : android.view.OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                // Plano sobre una mesa: no se sabe hacia dónde mira, se deja como estaba.
                if (orientation == ORIENTATION_UNKNOWN) return
                // Margen de 60° (como CameraOrientationFixer) para no dar saltos a medio girar.
                var diff = Math.abs(orientation - deviceQuadrant * 90)
                if (diff > 180) diff = 360 - diff
                if (diff <= 60) return
                val quadrant = ((orientation + 45) / 90) % 4
                if (quadrant == deviceQuadrant) return
                deviceQuadrant = quadrant
                onDeviceRotated(quadrant)
            }
        }
    }

    /**
     * Al tumbar el móvil con la imagen de la cámara a la vista, se amplía y la pantalla
     * gira en el mismo sentido que el móvil. Al volver a vertical, se deshace (si lo abrió
     * el giro). Boca abajo no cambia nada. Quien mira no nota nada: CameraOrientationFixer
     * ya tiene en cuenta el giro de la pantalla.
     */
    private fun onDeviceRotated(quadrant: Int) {
        if (conversationFullscreen) return
        when (quadrant) {
            1, 3 -> {
                if (!previewFullscreen) {
                    if (localAttached == null) return // sin imagen de cámara a la vista
                    fullscreenByRotation = true
                    setPreviewFullscreen(true)
                }
                requestedOrientation =
                    if (quadrant == 1) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                    else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            0 -> {
                val close = fullscreenByRotation && previewFullscreen
                fullscreenByRotation = false
                if (close) setPreviewFullscreen(false) else backToPortrait()
            }
        }
    }

    private fun backToPortrait() {
        if (requestedOrientation != android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        fitChatToOrientation()
    }

    /**
     * En horizontal y a pantalla completa, el chat ocupa solo media pantalla, en el lado
     * contrario a los mandos (a todo lo ancho taparía casi toda la imagen).
     */
    private fun fitChatToOrientation() {
        val landscape = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val params = binding.cardChat.layoutParams as android.widget.FrameLayout.LayoutParams
        if (landscape && previewFullscreen) {
            params.width = minOf(resources.displayMetrics.widthPixels / 2, dp(440))
            params.gravity = android.view.Gravity.BOTTOM or
                (if (fsLeftHanded) android.view.Gravity.END else android.view.Gravity.START)
        } else {
            params.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            params.gravity = android.view.Gravity.BOTTOM
        }
        binding.cardChat.layoutParams = params
    }

    /**
     * Coloca los mandos como en el dibujo del usuario: cuatro círculos que salen de la
     * mitad del lateral y bajan curvándose, como el recorrido del pulgar, hasta casi la
     * mitad del ancho a un 78 % de la altura (por encima de la burbuja del chat). Ahí van
     * las fuentes y el micro; en otro más pequeño, por dentro y más cerca de la mano,
     * pausa, detener y QR. Los botones pequeños de cada fuente salen hacia el centro de
     * la pantalla, en fila. Para diestros, todo se refleja al otro lado.
     */
    private fun layoutFullscreenArc() {
        val overlay = binding.fsOverlay
        val w = overlay.width.toFloat()
        val h = overlay.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val outer = listOf(binding.fsFront, binding.fsBack, binding.fsMic, binding.fsScreen)
        val inner = listOf(binding.fsPause, binding.fsStop, binding.fsQr)
        val subs = mapOf<android.view.View, List<android.view.View>>(
            binding.fsFront to listOf(binding.fsFrontTorch),
            binding.fsBack to listOf(binding.fsBackTorch, binding.fsMacro, binding.fsZoom),
            binding.fsScreen to listOf(binding.fsScreenFront, binding.fsScreenBack),
        )
        val r = dp(26).toFloat()
        // Los cuatro círculos del dibujo, en fracción del ancho y del alto (lado zurdo).
        val marks = listOf(0.143f to 0.520f, 0.297f to 0.608f, 0.414f to 0.694f, 0.456f to 0.784f)
            .map { (fx, fy) -> Pair(fx * w, fy * h) }
        // Giro del pulgar: a la altura del último círculo, en la vertical del primero.
        val pivotX = marks.first().first
        val pivotY = marks.last().second
        // Curva suave (Catmull-Rom) que pasa por los cuatro círculos; [k] < 1 la encoge
        // hacia el punto de giro (arco interior). u va de 0 (primer círculo) a 1 (último).
        fun point(u: Double, k: Float): Pair<Float, Float> {
            val seg = minOf((u * 3).toInt(), 2)
            val f = (u * 3 - seg).toFloat()
            fun m(i: Int) = marks[i.coerceIn(0, 3)]
            val p0 = m(seg - 1); val p1 = m(seg); val p2 = m(seg + 1); val p3 = m(seg + 2)
            fun cr(a0: Float, a1: Float, a2: Float, a3: Float) = 0.5f * (2 * a1 + (-a0 + a2) * f +
                (2 * a0 - 5 * a1 + 4 * a2 - a3) * f * f + (-a0 + 3 * a1 - 3 * a2 + a3) * f * f * f)
            val x = cr(p0.first, p1.first, p2.first, p3.first)
            val y = cr(p0.second, p1.second, p2.second, p3.second)
            return Pair(pivotX + k * (x - pivotX), pivotY + k * (y - pivotY))
        }
        fun mirror(x: Float) = if (fsLeftHanded) x else w - x
        fun place(v: android.view.View, cx: Float, cy: Float) {
            val vw = (if (v.width > 0) v.width else v.layoutParams.width).toFloat()
            val vh = (if (v.height > 0) v.height else v.layoutParams.height).toFloat()
            v.translationX = (cx - vw / 2).coerceIn(0f, maxOf(0f, w - vw))
            v.translationY = (cy - vh / 2).coerceIn(0f, maxOf(0f, h - vh))
        }
        // Reparte [views] a la misma distancia recorrida a lo largo del arco [k].
        fun spread(views: List<android.view.View>, k: Float, withSubs: Boolean) {
            val steps = 240
            val lengths = FloatArray(steps + 1)
            var prev = point(0.0, k)
            for (i in 1..steps) {
                val p = point(i.toDouble() / steps, k)
                lengths[i] = lengths[i - 1] +
                    Math.hypot((p.first - prev.first).toDouble(), (p.second - prev.second).toDouble()).toFloat()
                prev = p
            }
            views.forEachIndexed { i, v ->
                val target = lengths[steps] * i / maxOf(1, views.size - 1)
                var j = 0
                while (j < steps && lengths[j] < target) j++
                val (x, y) = point(j.toDouble() / steps, k)
                place(v, mirror(x), y)
                if (!withSubs) return@forEachIndexed
                // Hacia fuera, alejándose del punto de giro.
                val dx = (x - pivotX).toDouble()
                val dy = (y - pivotY).toDouble()
                val len = Math.hypot(dx, dy).takeIf { it > 0 } ?: 1.0
                var dist = r + dp(8)
                subs[v].orEmpty().filter { it.visibility == android.view.View.VISIBLE }.forEach { s ->
                    val half = maxOf(s.layoutParams.width, s.layoutParams.height) / 2f
                    dist += half
                    place(s, mirror((x + dx / len * dist).toFloat()), (y + dy / len * dist).toFloat())
                    dist += half + dp(6)
                }
            }
        }
        spread(outer, 1f, withSubs = true)
        spread(inner, 0.45f, withSubs = false)
        // Ocultar / mostrar, en el hueco del centro: el punto alrededor del que giran los
        // arcos, que es lo que más lejos queda de todos los botones.
        place(binding.fsHide, mirror(pivotX), pivotY)
        // La burbuja del chat, abajo a la derecha de 🙈, siguiendo la curva: a 65° bajo la
        // horizontal (más en diagonal chocaría con el final del arco interior).
        if (previewFullscreen) {
            val angle = Math.toRadians(65.0)
            val dist = dp(60)
            val cx = mirror((pivotX + dist * Math.cos(angle)).toFloat())
            val cy = (pivotY + dist * Math.sin(angle)).toFloat()
            // El círculo de 58 dp va abajo a la izquierda de su caja de 66 dp (arriba a la
            // derecha queda el contador): su centro está a 29 dp del borde izquierdo y a
            // 37 dp del de arriba.
            val fab = binding.chatFab
            fab.translationX = (cx - dp(29)).coerceIn(0f, maxOf(0f, w - dp(66)))
            fab.translationY = (cy - dp(37)).coerceIn(0f, maxOf(0f, h - dp(66)))
            // 📞 al otro lado de 🙈, abajo, cerrando el arco 📞 · 🙈 · 💬 (a 120°, lo
            // justo para no rozar la burbuja).
            val callAngle = Math.toRadians(120.0)
            place(
                binding.fsCall,
                mirror((pivotX + dist * Math.cos(callAngle)).toFloat()),
                (pivotY + dist * Math.sin(callAngle)).toFloat()
            )
            // 🔒/📡 junto a 📞, hacia el borde.
            val privAngle = Math.toRadians(170.0)
            place(
                binding.fsPrivate,
                mirror((pivotX + dist * Math.cos(privAngle)).toFloat()),
                (pivotY + dist * Math.sin(privAngle)).toFloat()
            )
        }
        // El cambio de lado, discreto, justo encima del primer botón.
        val (sx, sy) = point(0.0, 1f)
        place(binding.fsSide, mirror(sx + dp(14)), sy - r - dp(26))
        binding.fsSide.text = if (fsLeftHanded) "⇄ diestro" else "⇄ zurdo"
        binding.fsSide.contentDescription =
            if (fsLeftHanded) "Pasar los mandos a la derecha" else "Pasar los mandos a la izquierda"
    }

    // ---- Directo con invitados: la cuadrícula (ver GuestCall) ----

    private fun observeGuests() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                GuestCall.state.collect { renderGuestGrid(it) }
            }
        }
        // Quién entra o sale de la llamada y, si se corta, por qué.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                GuestCall.notices.collect {
                    if (BroadcastEngine.stateFlow.value.isRunning) Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show()
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BroadcastEngine.guestInvites.collect { shareGuestInvite(it) }
            }
        }
        // Cómo va la llamada a un amigo.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BroadcastEngine.callStatus.collect { (to, status) ->
                    val name = Friends.nameOf(to) ?: "Tu amigo"
                    val text = when (status) {
                        "calling" -> "📞 Llamando a $name…"
                        "ringing" -> "📞 Sonando en el móvil de $name…"
                        "accepted" -> "✅ $name se está uniendo al directo"
                        "declined" -> "$name no puede ahora"
                        else -> "$name no está disponible ahora. Prueba con un enlace de invitación."
                    }
                    Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Hoja de compartir del sistema con el enlace de invitación (WhatsApp, Telegram…). */
    private fun shareGuestInvite(link: String) {
        val text = "📞 Únete a mi directo en QuickStream: $link"
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        try {
            startActivity(Intent.createChooser(send, "Invitar al directo"))
        } catch (e: Exception) {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("Invitación", link))
            Toast.makeText(this, "Enlace de invitación copiado", Toast.LENGTH_SHORT).show()
        }
    }

    /** 🔒 / 📡: solo con la sala de invitados abierta (llamando o con invitados). */
    private fun renderPrivateButton() {
        val st = BroadcastEngine.stateFlow.value
        val inRoom = st.isRunning && (GuestCall.currentRoom != null || st.privateCall)
        binding.fsPrivate.visibility =
            if (inRoom && !fsControlsHidden) android.view.View.VISIBLE else android.view.View.GONE
        binding.fsPrivate.text = if (st.privateCall) "🔒" else "📡"
        binding.fsPrivate.contentDescription =
            if (st.privateCall) "Llamada privada: tócalo para salir en el directo" else "En el directo: tócalo para hacerla privada"
        tintButton(binding.fsPrivate, st.privateCall)
    }

    private fun renderGuestGrid(s: GuestCallState) {
        renderPrivateButton()
        val show = s.publishing && s.tiles.isNotEmpty() && GuestCall.currentRoom != null &&
            BroadcastEngine.stateFlow.value.guestMode
        // Al llegar el primer invitado, la cuadrícula se ve a pantalla completa.
        if (show && !previewFullscreen && BroadcastEngine.stateFlow.value.isRunning) setPreviewFullscreen(true)
        binding.guestGrid.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
        binding.guestGrid.render(if (show) s.tiles else emptyList())
        updateFullscreenControls()
    }

    /**
     * Aviso con el aspecto de la app (el mismo de «Mis episodios»: fondo morado redondeado,
     * título en cursiva, botones en píldora). Sin el fondo del sistema, que lo taparía.
     */
    private fun styledDialog(view: android.view.View): androidx.appcompat.app.AlertDialog =
        androidx.appcompat.app.AlertDialog.Builder(this).setView(view).create().apply {
            window?.setBackgroundDrawable(
                android.graphics.drawable.InsetDrawable(
                    android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT), dp(20)
                )
            )
        }

    /** Detener desde la pantalla completa pide confirmación: el botón queda muy a mano. */
    private fun confirmStopFromFullscreen() {
        if (!BroadcastEngine.stateFlow.value.isRunning) return
        val d = com.quickstream.app.databinding.DialogPodcastConfirmBinding.inflate(layoutInflater)
        d.txtConfirmTitle.text = "¿Detener la emisión?"
        d.txtConfirmMessage.text = "Quien esté mirando dejará de verte."
        d.btnConfirmCancel.text = "Seguir emitiendo"
        d.btnConfirmOk.text = "Detener"
        // En rojo, como los demás avisos que no tienen vuelta atrás.
        d.btnConfirmOk.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.off_red))
        d.btnConfirmOk.setTextColor(ContextCompat.getColor(this, R.color.state_on_text))
        val dlg = styledDialog(d.root)
        d.btnConfirmCancel.setOnClickListener { dlg.dismiss() }
        d.btnConfirmOk.setOnClickListener { dlg.dismiss(); stopBroadcast() }
        dlg.show()
    }

    /** El QR del enlace de la emisión, en grande, para que lo escaneen desde otro móvil. */
    private fun showQrDialog() {
        val url = BroadcastEngine.stateFlow.value.viewerUrl ?: return
        val d = com.quickstream.app.databinding.DialogPodcastConfirmBinding.inflate(layoutInflater)
        d.txtConfirmTitle.text = "Escanea para ver el directo"
        // El enlace va debajo del QR, en pequeño (el mensaje del aviso, movido de sitio).
        d.txtConfirmMessage.text = url
        d.txtConfirmMessage.textSize = 13f
        val size = minOf(resources.displayMetrics.widthPixels - dp(120), dp(300))
        // Igual que el QR de la tarjeta de compartir: fondo blanco redondeado (bg_qr).
        val image = android.widget.ImageView(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(size, size).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                topMargin = dp(16)
            }
            setBackgroundResource(R.drawable.bg_qr)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            contentDescription = "Código QR del enlace de la emisión"
            binding.imgQr.drawable?.let { setImageDrawable(it.constantState?.newDrawable() ?: it) }
        }
        val root = d.root as android.widget.LinearLayout
        root.addView(image, root.indexOfChild(d.txtConfirmMessage))
        if (binding.imgQr.drawable == null) {
            lifecycleScope.launch { QrUtils.qrBitmap(url)?.let { image.setImageBitmap(it) } }
        }
        d.btnConfirmCancel.text = "Copiar enlace"
        d.btnConfirmOk.text = "Cerrar"
        val dlg = styledDialog(d.root)
        d.btnConfirmCancel.setOnClickListener { copyToClipboard(url, "Enlace copiado") }
        d.btnConfirmOk.setOnClickListener { dlg.dismiss() }
        dlg.show()
    }

    /** QR para descargar la app (la última versión publicada), con botón para compartirlo. */
    private fun showShareAppDialog() {
        val url = APP_DOWNLOAD_URL
        val d = com.quickstream.app.databinding.DialogPodcastConfirmBinding.inflate(layoutInflater)
        d.txtConfirmTitle.text = "Descarga QuickStream"
        d.txtConfirmMessage.text = "Escanea el código con la cámara del móvil para descargar la app (Android). También puedes mandar el QR o el enlace."
        d.txtConfirmMessage.textSize = 13f
        val size = minOf(resources.displayMetrics.widthPixels - dp(120), dp(300))
        val image = android.widget.ImageView(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(size, size).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                topMargin = dp(16)
            }
            setBackgroundResource(R.drawable.bg_qr)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            contentDescription = "Código QR para descargar QuickStream"
        }
        val root = d.root as android.widget.LinearLayout
        root.addView(image, root.indexOfChild(d.txtConfirmMessage))
        lifecycleScope.launch { QrUtils.qrBitmap(url)?.let { image.setImageBitmap(it) } }
        d.btnConfirmCancel.text = "Cerrar"
        d.btnConfirmOk.text = "Compartir QR"
        val dlg = styledDialog(d.root)
        d.btnConfirmCancel.setOnClickListener { dlg.dismiss() }
        d.btnConfirmOk.setOnClickListener {
            dlg.dismiss()
            shareQrImage(url, "Escanea para descargar QuickStream", R.mipmap.ic_launcher)
        }
        dlg.show()
    }

    /** Vuelve el zoom de la trasera a 1× (o al mínimo, si la cámara no llega a 1×). */
    private fun resetZoom() {
        val one = 1f.coerceIn(BroadcastEngine.backZoomRange())
        BroadcastEngine.setBackZoom(one)
        updateBackCameraControls()
    }

    private fun setPreviewGravity(view: android.view.View, gravity: Int, topMargin: Int? = null) {
        view.layoutParams = (view.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
            this.gravity = gravity
            if (topMargin != null) this.topMargin = topMargin
        }
    }

    /**
     * La pantalla completa sigue abierta aunque falte la imagen (pantalla compartida, solo
     * audio), para poder volver a una cámara con sus mandos. Solo se cierra si la emisión
     * se ha parado; se espera un poco por si es un instante de cambio de fuente.
     */
    private fun closePreviewFullscreenIfGone(preview: LocalPreview) {
        previewGoneJob?.cancel()
        previewGoneJob = null
        if (!previewFullscreen || preview.track != null) return
        previewGoneJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(2000)
            previewGoneJob = null
            if (!BroadcastEngine.stateFlow.value.isRunning) setPreviewFullscreen(false)
        }
    }

    private fun detachLocalPreview() {
        val track = localAttached ?: return
        localAttached = null
        // Si la cámara ya cambió, la pista vieja puede estar liberada: no pasa nada.
        try { track.removeSink(binding.localRenderer) } catch (e: Exception) { /* ignorar */ }
        if (localRendererReady) binding.localRenderer.clearImage()
    }

    private fun backCameraLive(): Boolean {
        val state = BroadcastEngine.stateFlow.value
        return state.isRunning && state.activeSource == VideoSource.BACK_CAMERA
    }

    /** Sobre la vista previa: pellizcar = zoom (trasera); tocar = enfocar (modo macro). */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupPreviewGestures() {
        val pinch = android.view.ScaleGestureDetector(this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                    if (!backCameraLive()) return false
                    BroadcastEngine.setBackZoom(BroadcastEngine.backZoom() * detector.scaleFactor)
                    updateBackCameraControls()
                    return true
                }
            })
        val tap = android.view.GestureDetector(this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: android.view.MotionEvent) = true
                override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
                    if (backCameraLive()) BroadcastEngine.triggerFocus()
                    return true
                }
            })
        val touch = android.view.View.OnTouchListener { v, event ->
            pinch.onTouchEvent(event)
            tap.onTouchEvent(event)
            // Con dos dedos, que la pantalla no se desplace mientras se pellizca.
            if (event.pointerCount > 1 || pinch.isInProgress) {
                v.parent?.requestDisallowInterceptTouchEvent(true)
            }
            true
        }
        binding.localRenderer.setOnTouchListener(touch)
        // Ampliada, la imagen no llena la pantalla: se pellizca en cualquier parte,
        // también en las franjas negras (en modo macro igual: el zoom es el suyo).
        binding.previewFullscreen.setOnTouchListener(touch)
    }

    // ---- Modo conversación (ver y oír a otra persona aquí, sin acople) ----

    private var rendererReady = false
    private var rendererEgl: org.webrtc.EglBase.Context? = null
    private var attachedTrack: org.webrtc.VideoTrack? = null
    private var conversationFullscreen = false
    // Con la imagen maximizada, «atrás» la devuelve a su sitio en vez de salir.
    private val fullscreenBackCallback = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = setConversationFullscreen(false)
    }

    /**
     * Maximiza la imagen de la otra persona: la misma caja (imagen + botones) pasa de
     * la tarjeta a una capa que cubre toda la app, sin barras del sistema. Se mueve en
     * vez de duplicarse para que siga habiendo un único sitio donde se pinta.
     */
    private fun setConversationFullscreen(on: Boolean) {
        if (on == conversationFullscreen) return
        conversationFullscreen = on
        fullscreenBackCallback.isEnabled = on
        val frame = binding.remoteVideoFrame
        val bars = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        val density = resources.displayMetrics.density
        (frame.parent as? android.view.ViewGroup)?.removeView(frame)
        if (on) {
            binding.conversationFullscreen.addView(
                frame,
                android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            binding.conversationFullscreen.visibility = android.view.View.VISIBLE
            bars.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            binding.btnRemoteFullscreen.text = "✕"
            binding.btnRemoteFullscreen.contentDescription = "Salir de pantalla completa"
        } else {
            binding.conversationFullscreen.visibility = android.view.View.GONE
            // Vuelve a su sitio en la tarjeta: debajo del estado, encima de «Terminar».
            binding.cardConversation.addView(
                frame,
                binding.cardConversation.indexOfChild(binding.btnEndConversation),
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    (300 * density).toInt()
                ).apply { topMargin = (10 * density).toInt() }
            )
            bars.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            binding.btnRemoteFullscreen.text = "⛶"
            binding.btnRemoteFullscreen.contentDescription = "Ver a pantalla completa"
        }
    }

    /** Cuadro propio (dialog_conversation.xml) con la paleta y la letra de la app. */
    private fun showConversationDialog() {
        val dialogBinding = com.quickstream.app.databinding.DialogConversationBinding.inflate(layoutInflater)
        // Si ya tienes copiado un enlace de QuickStream que no es el tuyo, se rellena solo.
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (clip != null && clip.contains("/watch/") && clip != currentLink()) {
            dialogBinding.inputConversationLink.setText(clip)
            dialogBinding.inputConversationLink.setSelection(clip.length)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setView(dialogBinding.root)
            .create()
        // Sin el marco blanco del diálogo estándar: solo se ve nuestra tarjeta.
        // El margen deja ver el fondo a los lados, como las tarjetas de la pantalla.
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT), dp(20)
            )
        )
        dialogBinding.btnConversationCancel.setOnClickListener { dialog.dismiss() }
        dialogBinding.btnConversationConnect.setOnClickListener {
            val error = BroadcastEngine.startConversation(dialogBinding.inputConversationLink.text?.toString().orEmpty())
            if (error != null) {
                dialogBinding.inputConversationLink.error = error
            } else {
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    // --- Grabar podcast ---------------------------------------------------------

    private fun onPodcastClicked() {
        if (PodcastRecorder.state.value.status != PodcastStatus.IDLE) return
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) showPodcastConsent() else podcastPermissionLauncher.launch(missing.toTypedArray())
    }

    /** Antes de cada grabación: que conste que quien habla sabe que es para un podcast. */
    private fun showPodcastConsent() {
        val d = com.quickstream.app.databinding.DialogPodcastConsentBinding.inflate(layoutInflater)
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(d.root).create()
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT), dp(20)
            )
        )
        fun paint() {
            d.btnConsentStart.isEnabled = d.checkConsent.isChecked
            d.btnConsentStart.alpha = if (d.checkConsent.isChecked) 1f else 0.45f
        }
        paint()
        d.checkConsent.setOnCheckedChangeListener { _, _ -> paint() }
        d.btnConsentCancel.setOnClickListener { dialog.dismiss() }
        d.btnConsentStart.setOnClickListener {
            dialog.dismiss()
            PodcastService.send(this, PodcastService.ACTION_START)
        }
        dialog.show()
    }

    private fun observePodcast() {
        // Peticiones de amistad: en grande y de una en una, pero nunca encima de un directo.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                kotlinx.coroutines.flow.combine(Friends.requests, BroadcastEngine.stateFlow) { _, _ -> }
                    .collect {
                        // Burbuja en 👥 Amigos: cuántos te han añadido y esperan respuesta.
                        val n = Friends.requests.value.size
                        binding.txtFriendsBadge.text = n.toString()
                        binding.txtFriendsBadge.visibility = if (n > 0) android.view.View.VISIBLE else android.view.View.GONE
                        binding.btnFriends.contentDescription = if (n > 0) "Amigos: $n peticiones de amistad" else "Amigos"
                        showNextFriendRequest()
                    }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Friends.accepted.collect {
                    Toast.makeText(this@MainActivity, "🎉 $it ha aceptado: ya os podéis llamar", Toast.LENGTH_LONG).show()
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PodcastRecorder.state.collect { renderPodcast(it) }
            }
        }
        // Con amigos en el podcast, el mismo botón vuelve a la pantalla de la llamada.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PodcastCall.open.collect {
                    binding.btnPodcastInvite.text = if (it) "📞 Volver a la llamada del podcast" else "👥 Invitar amigos al podcast"
                }
            }
        }
        // Cronómetro mientras se graba.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    if (PodcastRecorder.state.value.status == PodcastStatus.RECORDING) {
                        binding.txtPodcastTime.text = "● " + formatDuration(PodcastRecorder.elapsedMs())
                    }
                    kotlinx.coroutines.delay(500)
                }
            }
        }
    }

    /** Cómo van las llamadas a amigos para el podcast. */
    private fun observePodcastCalls() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PodcastCall.callStatus.collect { (to, status) ->
                    Toast.makeText(this@MainActivity, PodcastCall.statusText(to, status), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun renderPodcast(s: PodcastState) {
        val busy = s.status != PodcastStatus.IDLE
        binding.btnPodcast.isEnabled = !busy
        binding.btnPodcast.text = if (busy) "🔴 Grabando podcast" else "🎙️ Grabar podcast"
        binding.podcastRow.visibility = if (busy) android.view.View.VISIBLE else android.view.View.GONE
        binding.btnPodcastInvite.visibility = if (s.status == PodcastStatus.RECORDING || s.status == PodcastStatus.PAUSED)
            android.view.View.VISIBLE else android.view.View.GONE
        tintButton(binding.btnPodcast, on = false)
        val saving = s.status == PodcastStatus.SAVING
        binding.btnPodcastPause.visibility = if (saving) android.view.View.GONE else android.view.View.VISIBLE
        binding.btnPodcastFinish.visibility = binding.btnPodcastPause.visibility
        binding.btnPodcastPause.text = if (s.status == PodcastStatus.PAUSED) "▶ Seguir" else "❙❙ Pausar"
        binding.txtPodcastTime.setTextColor(ContextCompat.getColor(this,
            if (s.status == PodcastStatus.RECORDING) R.color.off_red else R.color.text_secondary))
        binding.txtPodcastTime.text = when (s.status) {
            PodcastStatus.RECORDING -> "● " + formatDuration(PodcastRecorder.elapsedMs())
            PodcastStatus.PAUSED -> formatDuration(s.elapsedMs) + " en pausa"
            PodcastStatus.SAVING -> "Preparando… ${(s.progress * 100).toInt()} %"
            PodcastStatus.IDLE -> ""
        }
    }

    private fun observeConversation() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BroadcastEngine.conversationState.collect { conv -> renderConversation(conv) }
            }
        }
    }

    private fun renderConversation(conv: ConversationState) {
        val live = BroadcastEngine.stateFlow.value.isLive
        binding.btnConversation.visibility =
            if (live && !conv.active) android.view.View.VISIBLE else android.view.View.GONE
        binding.cardConversation.visibility =
            if (conv.active) android.view.View.VISIBLE else android.view.View.GONE
        binding.txtConversationStatus.text = conv.status

        if (!conv.active) {
            setConversationFullscreen(false)
            detachRemoteVideo()
            if (rendererReady) {
                binding.remoteRenderer.release()
                rendererReady = false
            }
            volumeControlStream = android.media.AudioManager.USE_DEFAULT_STREAM_TYPE
            return
        }

        // Las teclas de volumen regulan cómo se oye a la otra persona.
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        val egl = BroadcastEngine.eglContext() ?: return
        if (rendererReady && rendererEgl !== egl) {
            detachRemoteVideo()
            binding.remoteRenderer.release()
            rendererReady = false
        }
        if (!rendererReady) {
            binding.remoteRenderer.init(egl, null)
            rendererEgl = egl
            binding.remoteRenderer.setScalingType(org.webrtc.RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            binding.remoteRenderer.setEnableHardwareScaler(true)
            rendererReady = true
        }
        if (conv.remoteVideo !== attachedTrack) {
            detachRemoteVideo()
            conv.remoteVideo?.let {
                try { it.addSink(binding.remoteRenderer); attachedTrack = it } catch (e: Exception) { /* pista ya liberada */ }
            }
        }
        binding.btnRemoteMute.text = if (conv.remoteMuted) "🔇" else "🔊"
        binding.btnRemoteMute.contentDescription =
            if (conv.remoteMuted) "Volver a oír a la otra persona" else "Silenciar a la otra persona"
        val showImage = attachedTrack != null && conv.remoteHasVideo
        binding.txtRemoteAudioOnly.visibility = if (showImage) android.view.View.GONE else android.view.View.VISIBLE
        binding.txtRemoteAudioOnly.text = when {
            !conv.connected -> "⏳\nEsperando a la otra persona"
            !conv.remoteHasAudio && !conv.remoteHasVideo -> "🎙️\nEn pausa"
            else -> "🎙️\nSolo sonido"
        }
    }

    private fun detachRemoteVideo() {
        val track = attachedTrack ?: return
        attachedTrack = null
        // La pista puede estar ya liberada si la conexión se cerró: no pasa nada.
        try { track.removeSink(binding.remoteRenderer) } catch (e: Exception) { /* ignorar */ }
        if (rendererReady) binding.remoteRenderer.clearImage()
    }

    override fun onStop() {
        super.onStop()
        Friends.release()
        stopChatVoice() // lo grabado hasta aquí queda listo para enviarlo al volver
        ChatAudioPlayer.pause()
        detachLocalPreview()
        // Sin pantalla no se pinta nada; al volver, renderConversation la engancha otra vez.
        detachRemoteVideo()
    }

    // ---- Chat compartido (anfitrión + todos los espectadores ven lo mismo) ----

    private fun sendChatFromInput() {
        val text = binding.inputChatMessage.text?.toString()?.trim().orEmpty()
        if (chatPhotoSending) return
        if (voiceStep != VoiceStep.NONE) { sendChatVoice(); return }
        chatEditing?.let {
            if (text.isEmpty() && it.image == null) return
            BroadcastEngine.editChat(it, text)
            stopChatEdit()
            return
        }
        if (chatPhotosPreparing > 0) return
        if (chatPhotos.isNotEmpty()) { sendChatPhotos(); return }
        if (text.isEmpty()) return
        BroadcastEngine.sendChat(text, chatReplyTo)
        binding.inputChatMessage.setText("")
        setChatReply(null)
    }

    // ---- Fotos del chat: elegidas de la galería o pegadas ----

    private val chatPhotos = mutableListOf<OutgoingImage>()
    private var chatPhotosPreparing = 0 // elegidas que aún se están reduciendo
    private var chatPhotoSending = false
    private var chatPhotoTurn = 0 // para descartar las que se estén preparando si se quitan

    /**
     * Añade fotos a las que ya haya elegidas, hasta [MAX_CHAT_PHOTOS]. [source] se conserva
     * mientras se leen, porque de él depende el permiso para leerlas.
     */
    private fun attachChatPhotos(uris: List<android.net.Uri>, source: Any? = null) {
        if (uris.isEmpty() || !chatLive || chatPhotoSending || voiceStep != VoiceStep.NONE) return
        stopChatEdit()
        val turn = chatPhotoTurn
        val chosen = uris.take((MAX_CHAT_PHOTOS - chatPhotos.size - chatPhotosPreparing).coerceAtLeast(0))
        if (chosen.size < uris.size) {
            Toast.makeText(this, "Como mucho $MAX_CHAT_PHOTOS fotos de una vez.", Toast.LENGTH_LONG).show()
        }
        chatPhotosPreparing += chosen.size
        showChatPhotos()
        lifecycleScope.launch {
            var failed = 0
            for (uri in chosen) {
                val photo = ChatImages.prepare(applicationContext, uri)
                if (turn != chatPhotoTurn) return@launch // las han quitado mientras tanto
                chatPhotosPreparing--
                if (photo == null) failed++ else chatPhotos += photo
                showChatPhotos()
            }
            source.hashCode() // mantiene vivo el permiso hasta aquí
            if (failed > 0) {
                val notice = if (uris.size == 1) "No se puede usar esa imagen. Prueba con otra." else "Alguna imagen no se puede usar."
                Toast.makeText(this@MainActivity, notice, Toast.LENGTH_LONG).show()
            }
            if (chatPhotos.isNotEmpty()) focusChatInput()
        }
    }

    private fun clearChatPhotos() {
        if (chatPhotoSending) return
        chatPhotoTurn++
        chatPhotos.clear()
        chatPhotosPreparing = 0
        showChatPhotos()
    }

    /** Pinta las fotos elegidas sobre el campo de texto; al tocar una, se quita. */
    private fun showChatPhotos() {
        updateSendButton()
        val strip = binding.chatPhotoThumbs
        strip.removeAllViews()
        for (photo in chatPhotos) {
            val item = android.widget.FrameLayout(this)
            item.contentDescription = "Quitar esta foto"
            item.setOnClickListener {
                if (!chatPhotoSending && chatPhotos.remove(photo)) showChatPhotos()
            }
            val thumb = android.widget.ImageView(this)
            thumb.setBackgroundResource(R.drawable.bg_chat_preview)
            thumb.clipToOutline = true
            thumb.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            thumb.setImageBitmap(photo.thumb)
            item.addView(thumb, android.widget.FrameLayout.LayoutParams(dp(52), dp(52), Gravity.BOTTOM or Gravity.START))
            val remove = TextView(this).apply {
                text = "✕"
                textSize = 10f
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTextColor(ContextCompat.getColor(context, R.color.state_on_text))
                setBackgroundResource(R.drawable.bg_play_round)
            }
            item.addView(remove, android.widget.FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END))
            strip.addView(item, android.widget.LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginEnd = dp(4) })
        }
        // Se ven tres; el resto, deslizando.
        binding.chatPhotoScroll.layoutParams = binding.chatPhotoScroll.layoutParams.apply { width = dp(62) * chatPhotos.size.coerceAtMost(3) }
        val n = chatPhotos.size
        binding.txtChatPhoto.text = when {
            chatPhotosPreparing > 1 -> "Preparando las fotos…"
            chatPhotosPreparing == 1 -> "Preparando la foto…"
            n == 1 -> "Foto lista. Puedes añadir un texto."
            else -> "$n fotos listas. Puedes añadir un texto."
        }
        binding.chatPhotoBar.visibility =
            if (n == 0 && chatPhotosPreparing == 0) android.view.View.GONE else android.view.View.VISIBLE
    }

    /**
     * Manda las fotos elegidas, cada una en su mensaje. El texto y la cita van con la
     * primera. Si una falla, esa y las que falten se quedan para reintentarlo.
     */
    private fun sendChatPhotos() {
        fun setSending(sending: Boolean) {
            chatPhotoSending = sending
            binding.btnSendChat.isEnabled = !sending
            binding.btnSendChat.alpha = if (binding.btnSendChat.isEnabled) 1f else 0.4f
            binding.btnChatPhoto.isEnabled = !sending
            binding.btnChatPhoto.alpha = if (binding.btnChatPhoto.isEnabled) 1f else 0.4f
            binding.inputChatMessage.isEnabled = !sending
        }
        val total = chatPhotos.size
        setSending(true)
        lifecycleScope.launch {
            try {
                while (chatPhotos.isNotEmpty() && chatLive) {
                    binding.txtChatPhoto.text =
                        if (total == 1) "Enviando la foto…" else "Enviando ${total - chatPhotos.size + 1} de $total…"
                    val image = BroadcastEngine.uploadChatImage(chatPhotos.first())
                    if (!chatLive) break
                    BroadcastEngine.sendChat(binding.inputChatMessage.text?.toString()?.trim().orEmpty(), chatReplyTo, image)
                    binding.inputChatMessage.setText("")
                    setChatReply(null)
                    chatPhotos.removeAt(0)
                    showChatPhotos()
                }
                setSending(false)
                clearChatPhotos()
            } catch (e: ChatUploadException) {
                setSending(false)
                if (chatLive) showChatPhotos() else clearChatPhotos()
                Toast.makeText(this@MainActivity, e.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---- Audios del chat ----

    private enum class VoiceStep { NONE, RECORDING, READY, SENDING }
    private var voiceStep = VoiceStep.NONE
    private var voiceFile: java.io.File? = null
    private var voiceSeconds = 0
    private var voiceTicker: kotlinx.coroutines.Job? = null

    /** Sin nada que enviar, el botón de enviar es el de grabar un audio (como en WhatsApp). */
    private fun sendButtonRecords() = voiceStep == VoiceStep.NONE && chatPhotos.isEmpty() && chatPhotosPreparing == 0 && chatEditing == null &&
        binding.inputChatMessage.text.isNullOrBlank()

    private fun updateSendButton() {
        val records = sendButtonRecords()
        binding.btnSendChat.setIconResource(if (records) R.drawable.ic_mic else R.drawable.ic_send)
        binding.btnSendChat.contentDescription = if (records) "Grabar un audio" else "Enviar mensaje"
    }

    private fun setVoiceStep(step: VoiceStep) {
        voiceStep = step
        val idle = step == VoiceStep.NONE
        binding.chatVoiceBar.visibility = if (idle) android.view.View.GONE else android.view.View.VISIBLE
        binding.inputChatMessage.isEnabled = idle
        binding.btnChatPhoto.isEnabled = idle
        binding.btnChatPhoto.alpha = if (binding.btnChatPhoto.isEnabled) 1f else 0.4f
        binding.btnSendChat.isEnabled = step != VoiceStep.SENDING
        binding.btnSendChat.alpha = if (binding.btnSendChat.isEnabled) 1f else 0.4f
        when (step) {
            VoiceStep.READY -> binding.txtChatVoice.text = "Audio de ${audioTime(voiceSeconds)} listo para enviar"
            VoiceStep.SENDING -> binding.txtChatVoice.text = "Enviando el audio…"
            else -> {}
        }
        updateSendButton()
    }

    private fun startChatVoice() {
        if (!chatLive || chatPhotoSending) return
        ChatAudioPlayer.pause() // que no se cuele en la grabación
        if (!ChatVoiceRecorder.start(this)) {
            Toast.makeText(this, "No se puede grabar ahora mismo.", Toast.LENGTH_LONG).show()
            return
        }
        hideKeyboard()
        setVoiceStep(VoiceStep.RECORDING)
        voiceTicker = lifecycleScope.launch {
            var waited = 0
            while (true) {
                val ms = ChatVoiceRecorder.elapsedMs()
                // El micrófono ya está abierto por la emisión: si se oye en directo, conviene saberlo.
                val live = if (BroadcastEngine.stateFlow.value.micEnabled) "\nTambién se te oye en directo" else ""
                binding.txtChatVoice.text = "● Grabando ${audioTime((ms / 1000).toInt())}$live"
                if (ms >= ChatVoiceRecorder.MAX_MS) { stopChatVoice(); break }
                if (ms == 0L && ++waited > 20) {
                    cancelChatVoice()
                    Toast.makeText(this@MainActivity, "No llega sonido del micrófono.", Toast.LENGTH_LONG).show()
                    break
                }
                kotlinx.coroutines.delay(200)
            }
        }
    }

    /** Deja de grabar; el audio queda listo para enviarlo o descartarlo. */
    private fun stopChatVoice() {
        if (voiceStep != VoiceStep.RECORDING) return
        voiceTicker?.cancel()
        val ms = ChatVoiceRecorder.elapsedMs()
        voiceFile = ChatVoiceRecorder.stop()
        if (voiceFile == null || ms < 700) {
            cancelChatVoice()
            Toast.makeText(this, "El audio es demasiado corto.", Toast.LENGTH_SHORT).show()
            return
        }
        voiceSeconds = Math.round(ms / 1000f).coerceAtLeast(1)
        setVoiceStep(VoiceStep.READY)
    }

    private fun cancelChatVoice() {
        voiceTicker?.cancel()
        val file = ChatVoiceRecorder.stop() ?: voiceFile
        file?.delete()
        voiceFile = null
        if (voiceStep != VoiceStep.NONE) setVoiceStep(VoiceStep.NONE)
    }

    private fun sendChatVoice() {
        stopChatVoice()
        val file = voiceFile ?: return
        if (voiceStep != VoiceStep.READY) return
        val replyTo = chatReplyTo
        setVoiceStep(VoiceStep.SENDING)
        lifecycleScope.launch {
            val error = try {
                val audio = BroadcastEngine.uploadChatAudio(ChatVoiceRecorder.encode(file), voiceSeconds)
                if (chatLive) {
                    BroadcastEngine.sendChat("", replyTo, audio = audio)
                    setChatReply(null)
                }
                cancelChatVoice()
                return@launch
            } catch (e: ChatUploadException) {
                e.message
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) { // el codificador del móvil puede fallar de varias maneras
                "No se pudo preparar el audio."
            }
            // Se queda para poder reintentarlo, salvo que la emisión haya terminado.
            if (voiceStep == VoiceStep.SENDING) setVoiceStep(VoiceStep.READY)
            Toast.makeText(this@MainActivity, error, Toast.LENGTH_LONG).show()
        }
    }

    // Reproductores en pantalla, por dirección del audio.
    private val chatAudioRows =
        mutableMapOf<String, Pair<ChatAudio, com.quickstream.app.databinding.ItemChatAudioBinding>>()

    private fun buildChatAudio(audio: ChatAudio): android.view.View {
        val row = com.quickstream.app.databinding.ItemChatAudioBinding.inflate(layoutInflater)
        row.root.layoutParams = android.widget.LinearLayout.LayoutParams(
            dp(230), android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) }
        row.txtAudioTime.text = audioTime(audio.seconds)
        val url = BroadcastEngine.chatAudioUrl(audio) ?: return row.root
        chatAudioRows[url] = audio to row
        row.btnAudioPlay.setOnClickListener {
            if (voiceStep != VoiceStep.RECORDING) ChatAudioPlayer.toggle(this, url)
        }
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
        val (audio, row) = chatAudioRows[url] ?: return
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

    private fun observeChatAudio() {
        lifecycleScope.launch {
            var last: String? = null
            ChatAudioPlayer.state.collect { state ->
                last?.takeIf { it != state.url }?.let { showAudioState(it, state) }
                state.url?.let { showAudioState(it, state) }
                last = state.url
            }
        }
    }

    /** Miniatura de la foto de un mensaje; al tocarla se ve a pantalla completa. */
    private fun buildChatPhoto(image: ChatImage): android.view.View {
        val view = android.widget.ImageView(this)
        val ratio = (image.width.toFloat() / image.height.coerceAtLeast(1)).coerceIn(0.5f, 2.5f)
        var width = dp(220)
        var height = (width / ratio).toInt()
        if (height > dp(130)) { height = dp(130); width = (height * ratio).toInt() }
        view.layoutParams = android.widget.LinearLayout.LayoutParams(width, height)
            .apply { topMargin = dp(4); bottomMargin = dp(4) }
        view.setBackgroundResource(R.drawable.bg_chat_preview)
        view.clipToOutline = true
        view.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        view.contentDescription = "Foto. Toca para verla grande."
        val url = BroadcastEngine.chatImageUrl(image) ?: return view
        view.setOnClickListener { showChatPhoto(url) }
        val ready = ChatImages.cached(url)
        if (ready != null) view.setImageBitmap(ready)
        else lifecycleScope.launch {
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
    private fun showChatPhoto(first: String) {
        var url = first
        fun photos() = BroadcastEngine.chatMessages.value.mapNotNull { m -> m.image?.let { BroadcastEngine.chatImageUrl(it) } }
        // Si la abierta ya salió del chat por antigua (-1), la siguiente es la primera que quede.
        fun photoAt(step: Int): String? = photos().let { it.getOrNull(it.indexOf(url) + step) }

        val dialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val count = TextView(this).apply {
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setBackgroundResource(R.drawable.bg_chat_hide)
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        var failed = false
        fun showCount() {
            val all = photos()
            val i = all.indexOf(url)
            val parts = listOfNotNull(
                if (i >= 0 && all.size > 1) "${i + 1} / ${all.size}" else null,
                if (failed) "Foto no disponible" else null
            )
            count.text = parts.joinToString(" · ")
            count.visibility = if (parts.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        }
        lateinit var view: ZoomImageView
        var loading: kotlinx.coroutines.Job? = null
        fun open(target: String) {
            url = target
            failed = false
            loading?.cancel()
            view.setImageBitmap(ChatImages.cached(target)) // mientras llega la grande
            showCount()
            loading = lifecycleScope.launch {
                val full = ChatImages.loadFull(target)
                if (full != null) view.setImageBitmap(full)
                else if (ChatImages.cached(target) == null) { failed = true; showCount() }
            }
        }
        view = ZoomImageView(
            this,
            canSwipe = { step -> photoAt(step) != null },
            onSwipe = { step -> photoAt(step)?.let { open(it) } },
            onTap = { dialog.dismiss() }
        )
        view.setBackgroundColor(android.graphics.Color.BLACK)
        view.contentDescription =
            "Foto. Desliza para ver las demás, pellizca o toca dos veces para ampliarla y toca una vez para cerrarla."
        val frame = android.widget.FrameLayout(this)
        frame.addView(view, android.widget.FrameLayout.LayoutParams(-1, -1))
        frame.addView(count, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(40) })
        dialog.setContentView(frame)
        open(first)
        dialog.show()
        val watching = lifecycleScope.launch { BroadcastEngine.chatMessages.collect { showCount() } }
        dialog.setOnDismissListener { loading?.cancel(); watching.cancel() }
    }

    /** Un mensaje ya pintado, con su vista, para cambiarla solo si el mensaje cambia. */
    private class RenderedChat(val message: ChatMessage, val view: android.view.View)
    private val renderedChat = mutableListOf<RenderedChat>()

    // Mensaje al que se está respondiendo (se enseña encima del campo de texto).
    private var chatReplyTo: ChatMessage? = null

    private fun setChatReply(message: ChatMessage?) {
        stopChatEdit()
        chatReplyTo = message
        binding.chatReplyBar.visibility = if (message == null) android.view.View.GONE else android.view.View.VISIBLE
        if (message == null) return
        binding.txtChatReply.text = chatQuoteText(message.fromHost, message.name, message.quoteText)
        focusChatInput()
    }

    // Mensaje propio que se está editando, en el mismo campo de texto. Lo que hubiera a
    // medio escribir se guarda y vuelve al terminar o cancelar.
    private var chatEditing: ChatMessage? = null
    private var draftBeforeEdit = ""

    private fun startChatEdit(message: ChatMessage) {
        if (voiceStep != VoiceStep.NONE) return
        setChatReply(null)
        clearChatPhotos()
        chatEditing = message
        updateSendButton()
        draftBeforeEdit = binding.inputChatMessage.text?.toString().orEmpty()
        binding.inputChatMessage.setText(message.text)
        binding.inputChatMessage.setSelection(binding.inputChatMessage.text?.length ?: 0)
        binding.txtChatReply.text = chatQuoteText("✎ Editando mensaje", message.quoteText)
        binding.chatReplyBar.visibility = android.view.View.VISIBLE
        focusChatInput()
    }

    private fun stopChatEdit() {
        if (chatEditing == null) return
        chatEditing = null
        binding.inputChatMessage.setText(draftBeforeEdit)
        binding.inputChatMessage.setSelection(binding.inputChatMessage.text?.length ?: 0)
        binding.chatReplyBar.visibility = android.view.View.GONE
        updateSendButton()
    }

    private fun focusChatInput() {
        binding.inputChatMessage.requestFocus()
        // Con retraso: el teclado no sale mientras se está cerrando el menú del mensaje.
        binding.inputChatMessage.postDelayed({
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(binding.inputChatMessage, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }, 200)
    }

    private fun clearRenderedChat() {
        binding.chatMessagesContainer.removeAllViews()
        renderedChat.clear()
        chatAudioRows.clear()
        setChatReply(null)
    }

    // ---- Chat flotante: visible encima de la pantalla o plegado en una burbuja ----

    private var chatLive = false
    private var chatHidden = false
    private var unreadCount = 0

    private fun setChatHidden(hidden: Boolean) {
        chatHidden = hidden
        if (!hidden) {
            unreadCount = 0
            scrollChatToBottom()
        } else {
            hideKeyboard()
        }
        updateChatVisibility()
    }

    private fun updateChatVisibility() {
        val gone = android.view.View.GONE
        val visible = android.view.View.VISIBLE
        binding.cardChat.visibility = if (chatLive && !chatHidden) visible else gone
        binding.chatFab.visibility = if (chatLive && chatHidden) visible else gone
        binding.txtChatUnread.visibility = if (chatLive && chatHidden && unreadCount > 0) visible else gone
        binding.txtChatUnread.text = if (unreadCount > 99) "99+" else unreadCount.toString()
        updateScrollPadding()
    }

    private fun updateScrollPadding() {
        val bottom = when {
            binding.cardChat.visibility == android.view.View.VISIBLE -> binding.cardChat.height + dp(24)
            binding.chatFab.visibility == android.view.View.VISIBLE -> dp(96)
            else -> 0
        }
        if (binding.scrollMain.paddingBottom != bottom) {
            binding.scrollMain.post { binding.scrollMain.setPadding(0, 0, 0, bottom) }
        }
    }

    private fun scrollChatToBottom() {
        // scrollTo y no fullScroll(): fullScroll mueve el foco al ScrollView y Android le
        // pinta un resaltado gris de foco encima de los mensajes.
        binding.chatScroll.post {
            val bottom = binding.chatScroll.getChildAt(0)?.height ?: 0
            binding.chatScroll.smoothScrollTo(0, bottom)
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(binding.inputChatMessage.windowToken, 0)
        binding.inputChatMessage.clearFocus()
    }

    private fun observeChat() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BroadcastEngine.chatMessages.collect { messages ->
                    binding.txtChatEmpty.visibility =
                        if (messages.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE

                    val container = binding.chatMessagesContainer
                    if (messages.isEmpty()) clearRenderedChat()
                    // Los más antiguos que ya han salido del historial (límite de mensajes).
                    while (renderedChat.isNotEmpty() && renderedChat[0].message.id != messages[0].id) {
                        container.removeViewAt(0)
                        renderedChat.removeAt(0)
                    }
                    // Solo se rehacen los mensajes que han cambiado (reacciones, previsualización...) y se añaden los
                    // NUEVOS — evita reconstruir toda la lista si el chat lleva un rato activo.
                    val scroll = binding.chatScroll
                    val atBottom = scroll.scrollY + scroll.height >= container.bottom - dp(24)
                    var changed = false
                    for (i in renderedChat.indices) {
                        if (renderedChat[i].message == messages[i]) continue
                        val view = buildChatBubble(messages[i])
                        container.removeViewAt(i)
                        container.addView(view, i)
                        renderedChat[i] = RenderedChat(messages[i], view)
                        changed = true
                    }
                    var newFromOthers = 0
                    val added = messages.size > renderedChat.size
                    for (i in renderedChat.size until messages.size) {
                        val view = buildChatBubble(messages[i])
                        container.addView(view)
                        renderedChat.add(RenderedChat(messages[i], view))
                        if (!messages[i].fromHost) newFromOthers++
                    }
                    // Una previsualización hace crecer el mensaje: si se estaba viendo el final, se sigue ahí.
                    if (added || (changed && atBottom)) scrollChatToBottom()
                    if (chatHidden && newFromOthers > 0) {
                        unreadCount += newFromOthers
                        updateChatVisibility()
                    }
                }
            }
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun buildChatBubble(msg: ChatMessage): android.view.View {
        val bubble = android.widget.LinearLayout(this)
        bubble.orientation = android.widget.LinearLayout.VERTICAL
        bubble.setPadding(dp(12), dp(8), dp(12), dp(8))
        bubble.setBackgroundResource(if (msg.fromHost) R.drawable.bg_chat_bubble_host else R.drawable.bg_chat_bubble)
        bubble.layoutParams = android.widget.LinearLayout.LayoutParams(
            // Con previsualización, a todo el ancho: si no, la tarjeta sería tan
            // estrecha como el texto del mensaje.
            if (msg.preview != null) android.widget.LinearLayout.LayoutParams.MATCH_PARENT
            else android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(6)
            gravity = if (msg.fromHost) Gravity.END else Gravity.START
        }

        fun addLine(content: CharSequence, sizeSp: Float, topMargin: Int = 0): TextView {
            val line = TextView(this)
            line.text = content
            line.textSize = sizeSp
            line.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            line.layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { this.topMargin = topMargin }
            bubble.addView(line)
            return line
        }

        val name = addLine(if (msg.fromHost) "Anfitrión (tú)" else msg.name, 13f)
        name.setTypeface(null, android.graphics.Typeface.BOLD)
        if (msg.fromHost) name.setTextColor(ContextCompat.getColor(this, R.color.state_on))

        msg.reply?.let { quote ->
            val line = addLine(chatQuoteText(quote.fromHost, quote.name, quote.text), 12f, dp(4))
            line.setBackgroundResource(R.drawable.bg_chat_quote)
            line.setPadding(dp(11), dp(5), dp(9), dp(5))
            line.maxLines = 3
            line.ellipsize = android.text.TextUtils.TruncateAt.END
            (line.layoutParams as android.widget.LinearLayout.LayoutParams).bottomMargin = dp(4)
            // Tocar la cita lleva al mensaje original, si sigue en el historial.
            line.setOnClickListener {
                renderedChat.firstOrNull { it.message.id == quote.id }
                    ?.let { binding.chatScroll.smoothScrollTo(0, it.view.top) }
            }
        }

        msg.preview?.let { bubble.addView(buildChatPreview(it)) }

        msg.image?.let { bubble.addView(buildChatPhoto(it)) }

        msg.audio?.let { bubble.addView(buildChatAudio(it)) }

        val body = addLine(linkify(msg.text), 13f)
        if (msg.text.isEmpty()) body.visibility = android.view.View.GONE
        val hasLinks = (body.text as? android.text.Spanned)
            ?.getSpans(0, body.text.length, android.text.style.URLSpan::class.java)?.isNotEmpty() == true
        if (hasLinks) {
            body.setLinkTextColor(ContextCompat.getColor(this, R.color.accent_light))
            body.highlightColor = android.graphics.Color.TRANSPARENT
            body.movementMethod = android.text.method.LinkMovementMethod.getInstance()
        }

        if (msg.edited) {
            val mark = addLine("editado", 11f)
            mark.setTypeface(null, android.graphics.Typeface.ITALIC)
            mark.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        if (msg.reactions.isNotEmpty()) {
            val summary = android.text.SpannableStringBuilder()
            for (reaction in msg.reactions) {
                if (summary.isNotEmpty()) summary.append("   ")
                val start = summary.length
                summary.append(reaction.emoji).append("\u00A0").append(reaction.count.toString())
                // La tuya, en amarillo.
                if (reaction.emoji == msg.myReaction) {
                    summary.setSpan(
                        android.text.style.ForegroundColorSpan(ContextCompat.getColor(this, R.color.state_on)),
                        start, summary.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
            addLine(summary, 13f, dp(5))
        }

        // Tocar (o mantener pulsado) el mensaje: reaccionar, responder, copiar o editar.
        bubble.setOnClickListener { showChatActions(msg.id) }
        bubble.setOnLongClickListener { showChatActions(msg.id); true }
        if (hasLinks) {
            // El texto con enlaces se queda los toques: si cae en un enlace lo abre él
            // (LinkMovementMethod lo deja seleccionado) y si no, abre el menú.
            body.setOnClickListener { if (body.selectionStart < 0) showChatActions(msg.id) }
            body.setOnLongClickListener {
                if (body.selectionStart >= 0) false else { showChatActions(msg.id); true }
            }
        }
        return bubble
    }

    /** Tarjeta de un enlace: miniatura a la izquierda; título, descripción y dominio a la derecha. */
    private fun buildChatPreview(preview: ChatPreview): android.view.View {
        val card = com.quickstream.app.databinding.ItemChatPreviewBinding.inflate(layoutInflater)
        fun show(view: TextView, text: String) {
            view.text = text
            view.visibility = if (text.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        }
        show(card.txtPreviewTitle, preview.title)
        show(card.txtPreviewDescription, preview.description)
        show(card.txtPreviewSite, preview.site)
        card.root.clipToOutline = true
        card.root.layoutParams = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4); bottomMargin = dp(4) }
        card.root.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(preview.url)))
            } catch (e: android.content.ActivityNotFoundException) {
                Toast.makeText(this, "No hay ninguna app para abrir el enlace", Toast.LENGTH_SHORT).show()
            }
        }

        val imageUrl = BroadcastEngine.previewImageUrl(preview)
        val ready = imageUrl?.let { ChatImages.cached(it) }
        when {
            imageUrl == null -> card.imgPreview.visibility = android.view.View.GONE
            ready != null -> card.imgPreview.setImageBitmap(ready)
            else -> lifecycleScope.launch {
                val bitmap = ChatImages.load(imageUrl)
                if (bitmap != null) card.imgPreview.setImageBitmap(bitmap)
                else card.imgPreview.visibility = android.view.View.GONE
            }
        }
        return card.root
    }

    /** "Nombre" en amarillo y debajo el texto citado. */
    private fun chatQuoteText(fromHost: Boolean, name: String, text: String): CharSequence =
        chatQuoteText(if (fromHost) "Tú" else name, text)

    private fun chatQuoteText(who: String, text: String): CharSequence {
        val content = android.text.SpannableString("$who\n$text")
        content.setSpan(
            android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
            0, who.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        content.setSpan(
            android.text.style.ForegroundColorSpan(ContextCompat.getColor(this, R.color.state_on)),
            0, who.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return content
    }

    /** Hace pulsables los enlaces de un mensaje (solo http/https). */
    private fun linkify(text: String): CharSequence {
        val content = android.text.SpannableString(text)
        for (link in ChatLinks.find(text)) {
            content.setSpan(
                android.text.style.URLSpan(link.url),
                link.start, link.end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return content
    }

    /** Menú de un mensaje: emojis para reaccionar, responder citándolo y copiar el texto. */
    private fun showChatActions(messageId: String) {
        val msg = BroadcastEngine.chatMessages.value.firstOrNull { it.id == messageId } ?: return
        if (!chatLive) return
        val d = com.quickstream.app.databinding.DialogChatActionsBinding.inflate(layoutInflater)
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setView(d.root).create()
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT), dp(20)
            )
        )
        d.txtActionMessage.text = chatQuoteText(msg.fromHost, msg.name, msg.quoteText)
        for (row in CHAT_REACTIONS.chunked(6)) {
            val rowView = android.widget.LinearLayout(this)
            for (emoji in row) {
                val button = TextView(this)
                button.text = emoji
                button.textSize = 24f
                button.gravity = Gravity.CENTER
                button.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                button.contentDescription = "Reaccionar con $emoji"
                if (emoji == msg.myReaction) button.setBackgroundResource(R.drawable.bg_chat_hide)
                button.setOnClickListener {
                    BroadcastEngine.reactToChat(msg, emoji)
                    dialog.dismiss()
                }
                rowView.addView(button, android.widget.LinearLayout.LayoutParams(0, dp(48), 1f))
            }
            d.actionEmojis.addView(rowView)
        }
        d.btnActionReply.setOnClickListener {
            dialog.dismiss()
            setChatReply(msg)
        }
        if (BuildConfig.PLAY && !msg.fromHost) {
            d.btnActionReport.visibility = android.view.View.VISIBLE
            d.btnActionReport.setOnClickListener {
                dialog.dismiss()
                FriendsDialog.showReport(this, "", msg.name, msg.quoteText) { msg.viewerId?.let { BroadcastEngine.hideChatAuthor(it) } }
            }
        }
        if (msg.fromHost && msg.audio == null) d.btnActionEdit.visibility = android.view.View.VISIBLE
        d.btnActionEdit.setOnClickListener {
            dialog.dismiss()
            startChatEdit(msg)
        }
        if (msg.text.isEmpty()) d.btnActionCopy.visibility = android.view.View.GONE
        d.btnActionCopy.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Mensaje", msg.text))
            Toast.makeText(this, "Mensaje copiado", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun restorePrefs() {
        binding.inputServerUrl.setText(
            prefs.getString("serverUrl", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL
        )
        binding.inputRoomId.setText(RoomIds.currentRoom(prefs))
        binding.inputPassword.setText(prefs.getString("password", ""))
    }

    private fun savePrefs() {
        prefs.edit()
            .putString("serverUrl", binding.inputServerUrl.text?.toString()?.trim())
            .putString("room", binding.inputRoomId.text?.toString()?.trim())
            .putString("password", binding.inputPassword.text?.toString())
            .apply()
    }

    /** Enlace que verán los espectadores: el de la emisión en marcha o, si no
     *  hay ninguna, el que tendrá la próxima (servidor + sala guardados). */
    private fun currentLink(): String =
        BroadcastEngine.stateFlow.value.viewerUrl ?: BroadcastEngine.buildViewerUrl(
            binding.inputServerUrl.text?.toString()?.trim().orEmpty(),
            binding.inputRoomId.text?.toString()?.trim().orEmpty()
        )

    /** Muestra, antes de emitir, el enlace y el QR de la próxima transmisión. */
    private fun showPreviewLink() {
        val url = currentLink()
        binding.cardShare.visibility = android.view.View.GONE // el enlace y el QR están en 🔳
        binding.btnNewLink.visibility = android.view.View.VISIBLE
        binding.btnNewLink.isEnabled = true
        binding.btnNewLink.alpha = 1f
        binding.btnNewLink.text = "🎲  Enlace nuevo"
        binding.txtViewerUrl.text = url
        binding.txtViewerCount.text = ""
        loadQrIfNeeded(url)
    }

    /** https siempre; http solo para pruebas en casa (localhost o red local). */
    private fun isSecureServerUrl(url: String): Boolean {
        val uri = android.net.Uri.parse(url)
        if (uri.scheme.equals("https", ignoreCase = true)) return true
        if (!uri.scheme.equals("http", ignoreCase = true)) return false
        val host = uri.host ?: return false
        return host == "localhost" || host == "127.0.0.1" || host.startsWith("10.") ||
            host.startsWith("192.168.") || Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(host)
    }

    // ---- Fuente de vídeo (cámara frontal/trasera/pantalla) ----

    /**
     * El vídeo es opcional, igual que el micrófono: tocar la fuente que YA está
     * activa la apaga (deja la emisión solo con audio) en vez de volver a pedir
     * permiso o quedarse sin hacer nada — así los tres botones de fuente pueden
     * estar los tres apagados a la vez, cosa que antes no era posible (siempre
     * había una cámara/pantalla obligatoriamente encendida).
     */
    private fun onSourceButtonClicked(source: VideoSource) {
        val running = BroadcastEngine.stateFlow.value.isRunning
        val turningOff = currentSource() == source

        if (turningOff) {
            pendingSource = VideoSource.NONE
            if (running) {
                switchSourceLive(VideoSource.NONE)
            } else {
                updateSourceButtonStates()
                updateAudioButtonStates()
            }
            return
        }

        if (source == VideoSource.SCREEN) {
            requestScreenPermission(
                if (running) ScreenPermissionPurpose.SWITCH_SOURCE else ScreenPermissionPurpose.START
            )
            return
        }
        pendingSource = source
        if (running) {
            switchSourceLive(source)
        } else {
            updateSourceButtonStates()
            updateAudioButtonStates()
        }
    }

    /** Cambia de fuente con la emisión YA en marcha, sin cortarla. */
    private fun switchSourceLive(source: VideoSource, data: Intent? = null) {
        val intent = Intent(this, BroadcastService::class.java).apply {
            action = BroadcastService.ACTION_SWITCH_SOURCE
            putExtra(BroadcastService.EXTRA_SOURCE, source.name)
            putExtra(BroadcastService.EXTRA_PROJECTION_DATA, data)
            putExtra(BroadcastService.EXTRA_OVERLAY, pendingOverlay.name)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun currentOverlay(): OverlayCamera {
        val s = BroadcastEngine.stateFlow.value
        return if (s.isRunning && s.activeSource == VideoSource.SCREEN) s.screenOverlay else pendingOverlay
    }

    /**
     * Pone o quita [camera] en el círculo sobre la pantalla. Solo cabe una: poner la
     * frontal con la trasera puesta las cambia.
     */
    private fun toggleScreenOverlay(camera: OverlayCamera) {
        val next = if (currentOverlay() == camera) OverlayCamera.NONE else camera
        pendingOverlay = next
        prefs.edit().putString("screenOverlay", next.name).apply()
        val s = BroadcastEngine.stateFlow.value
        if (s.isRunning && s.activeSource == VideoSource.SCREEN) {
            val intent = Intent(this, BroadcastService::class.java).apply {
                action = BroadcastService.ACTION_SET_OVERLAY
                putExtra(BroadcastService.EXTRA_OVERLAY, next.name)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            updateSourceButtonStates()
        }
    }

    private fun shareWholeScreen() {
        if (pendingStart || awaitingScreenPermissionFor != null || currentSource() == VideoSource.SCREEN) return
        sourceBeforeScreen = pendingSource
        if (BroadcastEngine.stateFlow.value.isRunning) {
            requestScreenPermission(ScreenPermissionPurpose.SWITCH_SOURCE)
        } else {
            pendingSource = VideoSource.SCREEN
            startBroadcastFlow()
        }
    }

    private fun restoreSourceBeforeScreen() {
        sourceBeforeScreen?.let { pendingSource = it }
        sourceBeforeScreen = null
    }

    private fun requestScreenPermission(purpose: ScreenPermissionPurpose) {
        awaitingScreenPermissionFor = purpose
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Desde la notificación se comparte toda la pantalla; desde la app, Android deja
        // elegir entre la pantalla entera y una sola app (Android 14+).
        val whole = sourceBeforeScreen != null && Build.VERSION.SDK_INT >= 34
        screenCaptureLauncher.launch(
            if (whole) manager.createScreenCaptureIntent(
                android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()
            ) else manager.createScreenCaptureIntent()
        )
    }

    // ---- Audio: micrófono ----

    private fun onMicButtonClicked() {
        if (BroadcastEngine.stateFlow.value.isRunning) {
            BroadcastEngine.setMicEnabled(!BroadcastEngine.stateFlow.value.micEnabled)
        } else {
            pendingMicEnabled = !pendingMicEnabled
            updateAudioButtonStates()
        }
    }

    // ---- Arranque de la emisión ----

    private fun startBroadcastFlow() {
        if (PodcastCall.active.value) {
            Toast.makeText(this, "Termina antes el podcast con tus amigos", Toast.LENGTH_LONG).show()
            BroadcastEngine.cancelQueuedCall()
            return
        }
        // Se empieza siempre con una cámara y el micro: lo demás se cambia en la
        // pantalla completa.
        if (pendingSource != VideoSource.BACK_CAMERA) pendingSource = VideoSource.FRONT_CAMERA
        pendingMicEnabled = true
        previewHidden = false
        val serverUrl = binding.inputServerUrl.text?.toString()?.trim().orEmpty()
        val room = binding.inputRoomId.text?.toString()?.trim().orEmpty()

        if (serverUrl.isEmpty()) {
            binding.inputServerUrl.error = "Indica la URL de tu servidor"
            return
        }
        if (room.isEmpty()) {
            binding.inputRoomId.error = "Indica un nombre de sala"
            return
        }
        if (!isSecureServerUrl(serverUrl)) {
            // Sin https, la contraseña y el chat viajarían sin cifrar.
            binding.inputServerUrl.error = "La dirección tiene que empezar por https://"
            return
        }

        savePrefs()

        // Se piden cámara y micrófono siempre, sea cual sea la fuente inicial elegida:
        // así, cambiar a cámara EN CALIENTE más adelante (p. ej. mientras se comparte
        // pantalla) nunca choca con un permiso que falte a mitad de emisión.
        val needed = mutableListOf<String>()
        needed.add(Manifest.permission.RECORD_AUDIO)
        needed.add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }

        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            proceedAfterPermissions()
        }
    }

    /**
     * La emisión sigue en segundo plano hasta que se detiene a mano, pero algunos
     * móviles (OnePlus, OPPO, Xiaomi…) cierran igualmente las apps "que gastan
     * batería" al rato. Se pide una vez al sistema que no la optimice.
     */
    private fun askToIgnoreBatteryOptimizationsOnce() {
        if (BuildConfig.PLAY) return // Google Play no admite ese permiso en esta app
        if (prefs.getBoolean("askedBattery", false)) return
        prefs.edit().putBoolean("askedBattery", true).apply()
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        try {
            startActivity(
                Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(android.net.Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) { /* sin ese ajuste, seguimos igual */ }
    }

    private fun proceedAfterPermissions() {
        askToIgnoreBatteryOptimizationsOnce()
        if (pendingSource == VideoSource.SCREEN) {
            requestScreenPermission(ScreenPermissionPurpose.START)
        } else {
            launchBroadcastService(null)
        }
    }

    private fun launchBroadcastService(projectionData: Intent?) {
        pendingStart = true
        scrollToShareWhenLive = true
        binding.btnStartStop.text = "⛶ Volver\nal directo"
        tintStartButton(running = true)
        binding.txtStatus.text = "Conectando…"

        val intent = Intent(this, BroadcastService::class.java).apply {
            action = BroadcastService.ACTION_START
            putExtra(BroadcastService.EXTRA_SERVER_URL, binding.inputServerUrl.text?.toString()?.trim())
            putExtra(BroadcastService.EXTRA_ROOM, binding.inputRoomId.text?.toString()?.trim())
            putExtra(BroadcastService.EXTRA_PASSWORD, binding.inputPassword.text?.toString().orEmpty())
            putExtra(BroadcastService.EXTRA_SOURCE, pendingSource.name)
            putExtra(BroadcastService.EXTRA_MIC_ENABLED, pendingMicEnabled)
            putExtra(BroadcastService.EXTRA_OVERLAY, pendingOverlay.name)
            putExtra(BroadcastService.EXTRA_PROJECTION_DATA, projectionData)
        }
        ContextCompat.startForegroundService(this, intent)

        setInputsEnabled(false)
    }

    private fun stopBroadcast() {
        pendingStart = false
        val intent = Intent(this, BroadcastService::class.java).apply {
            action = BroadcastService.ACTION_STOP
        }
        startService(intent)
        setInputsEnabled(true)
        binding.btnStartStop.text = "▶ Iniciar\ntransmisión"
        tintStartButton(running = false)
        showPreviewLink()
    }

    private fun setInputsEnabled(enabled: Boolean) {
        binding.inputServerUrl.isEnabled = enabled
        binding.inputRoomId.isEnabled = enabled
        binding.btnRegenRoom.isEnabled = enabled
        binding.inputPassword.isEnabled = enabled
        // Los botones de fuente/audio se quedan SIEMPRE activos: antes de arrancar
        // sirven para elegir con qué fuente empezar, y con la emisión ya en marcha
        // sirven para cambiar en caliente sin cortar nada.
    }

    // ---- Pintado de los botones grandes de fuente/audio ----

    private fun currentSource(): VideoSource {
        val state = BroadcastEngine.stateFlow.value
        return if (state.isRunning) state.activeSource else pendingSource
    }

    private fun currentMic(): Boolean {
        val state = BroadcastEngine.stateFlow.value
        return if (state.isRunning) state.micEnabled else pendingMicEnabled
    }

    // Encendido = amarillo, apagado = morado — así se ve de un vistazo qué fuente/
    // audio está activo ahora mismo sin tener que leer texto.
    private fun tintButton(button: MaterialButton, on: Boolean, enabled: Boolean = true) {
        val bgColorRes = if (on) R.color.state_on else R.color.state_off
        val textColorRes = if (on) R.color.state_on_text else R.color.state_off_text
        button.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgColorRes))
        button.setTextColor(ContextCompat.getColor(this, textColorRes))
        // Apagado: ciruela con un borde violeta fino, para que se distinga bien
        // de la tarjeta; encendido: amarillo liso.
        button.strokeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent))
        button.strokeWidth = if (on) 0 else dp(1) + dp(1) / 2
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.45f
    }

    /** Iniciar = violeta; emitiendo ("Detener") = amarillo, como lo encendido. */
    private fun tintStartButton(running: Boolean) {
        tintButton(binding.btnStartStop, on = running)
        if (!running) {
            binding.btnStartStop.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent))
            binding.btnStartStop.setTextColor(ContextCompat.getColor(this, R.color.on_accent))
            binding.btnStartStop.strokeWidth = 0
        }
    }

    private fun updateSourceButtonStates() {
        val src = currentSource()
        tintButton(binding.btnSourceFront, src == VideoSource.FRONT_CAMERA)
        tintButton(binding.btnSourceBack, src == VideoSource.BACK_CAMERA)
        tintButton(binding.btnSourceScreen, src == VideoSource.SCREEN)
        val screen = src == VideoSource.SCREEN
        binding.screenCamRow.visibility = if (screen) android.view.View.VISIBLE else android.view.View.GONE
        if (screen) {
            val o = currentOverlay()
            tintButton(binding.btnScreenCamFront, o == OverlayCamera.FRONT)
            tintButton(binding.btnScreenCamBack, o == OverlayCamera.BACK)
        }
        updateFullscreenControls()
    }

    /**
     * Controles de la cámara trasera (flash, macro y zoom), solo con la emisión en marcha y
     * la trasera activa. El deslizador va del zoom mínimo real (0,5x si hay gran
     * angular) al máximo; el móvil cambia de lente solo al pasar por cada una.
     */
    private fun updateBackCameraControls() {
        val state = BroadcastEngine.stateFlow.value
        val back = backCameraLive()
        val gone = android.view.View.GONE
        val visible = android.view.View.VISIBLE

        binding.btnMacro.visibility = if (back) visible else gone
        // El flash sale con cualquier cámara que lo tenga (la frontal casi nunca).
        val cameraLive = state.isRunning &&
            (state.activeSource == VideoSource.BACK_CAMERA || state.activeSource == VideoSource.FRONT_CAMERA)
        val torch = cameraLive && BroadcastEngine.hasTorch()
        binding.btnTorch.visibility = if (torch) visible else gone
        if (torch) {
            tintButton(binding.btnTorch, state.torchOn)
            binding.btnTorch.text = if (state.torchOn) "🔦 Flash encendido" else "🔦 Flash apagado"
        }
        val macroFocusMode = back && state.backMacro && !BroadcastEngine.macroUsesLens()
        if (back) {
            tintButton(binding.btnMacro, state.backMacro)
            binding.btnMacro.text = when {
                !state.backMacro -> "🌼 Macro"
                BroadcastEngine.macroUsesLens() -> "🌼 Macro · lente macro"
                else -> "🌼 Macro · enfoque cercano"
            }
        }
        val manualFocus = macroFocusMode && BroadcastEngine.macroManualFocus()
        binding.focusRow.visibility = if (manualFocus) visible else gone
        if (manualFocus) {
            val f = BroadcastEngine.macroFocusPosition()
            if (binding.sliderFocus.value != f) binding.sliderFocus.value = f
        }
        binding.txtPreviewHint.visibility = if (back) visible else gone
        binding.txtPreviewHint.text = when {
            manualFocus -> "Acércate a unos 10 cm · afina con el enfoque"
            macroFocusMode -> "Toca para enfocar · pellizca para zoom"
            else -> "Pellizca para hacer zoom"
        }

        updateFullscreenControls()
        val range = BroadcastEngine.backZoomRange()
        val show = back && range.endInclusive > range.start
        binding.zoomRow.visibility = if (show) visible else gone
        if (!show) return
        val slider = binding.sliderZoom
        val z = BroadcastEngine.backZoom().coerceIn(range)
        if (slider.valueFrom != range.start || slider.valueTo != range.endInclusive) {
            // Primero un valor que quepa en ambos rangos, para que el Slider no se queje.
            slider.value = slider.value.coerceIn(range)
            slider.valueFrom = range.start
            slider.valueTo = range.endInclusive
        }
        if (slider.value != z) slider.value = z
        binding.txtZoom.text = formatZoom(z)
    }

    private fun formatZoom(value: Float): String =
        String.format(java.util.Locale.US, "%.1f×", value)

    private fun updateAudioButtonStates() {
        tintButton(binding.btnToggleMic, currentMic())
        updateFullscreenControls()
    }

    // ---- Notificación con los mandos ----

    /**
     * Mientras la app esté abierta (también en segundo plano o con el móvil bloqueado) y
     * no se emita, su notificación está puesta; emitiendo, la sustituye la del servicio.
     */
    private fun observeControlsNotification() {
        ControlsNotification.appOpen = true
        lifecycleScope.launch {
            combine(BroadcastEngine.stateFlow, ControlsNotification.selection) { state, selection ->
                if (state.isRunning) null else selection
            }.distinctUntilChanged().collect { selection ->
                if (selection == null) ControlsNotification.cancelIdle(this@MainActivity)
                else ControlsNotification.showIdle(this@MainActivity)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ControlsNotification.selection.collect {
                    updateSourceButtonStates()
                    updateAudioButtonStates()
                }
            }
        }
    }

    // ---- Observar el estado de la emisión ----

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BroadcastEngine.stateFlow.collect { state ->
                    pendingStart = false
                    // "isRunning" es true desde que la cámara/micrófono ya están encendidos,
                    // aunque todavía no se haya confirmado la conexión con el servidor
                    // (fase "Conectando…"). Así el botón dice "Detener" durante todo el
                    // tiempo real que algo está grabando, no solo cuando ya hay espectadores.
                    binding.btnStartStop.text = if (state.isRunning) "⛶ Volver\nal directo" else "▶ Iniciar\ntransmisión"
                    tintStartButton(running = state.isRunning)
                    binding.txtStatus.text = state.error ?: state.statusText

                    if (state.isLive && state.viewerUrl != null) {
                        binding.cardShare.visibility = android.view.View.GONE // el enlace y el QR están en 🔳
                        // En directo no se puede cambiar de sala (quien ya mira se quedaría
                        // fuera), pero el botón sigue a la vista para que se sepa que existe.
                        binding.btnNewLink.visibility = android.view.View.VISIBLE
                        binding.btnNewLink.isEnabled = false
                        binding.btnNewLink.alpha = 0.5f
                        binding.btnNewLink.text = "🎲  Enlace nuevo (al terminar la emisión)"
                        binding.txtViewerUrl.text = state.viewerUrl
                        // Uno menos que los conectados: no cuenta tu propio visor.
                        val others = maxOf(0, state.viewerCount - 1)
                        binding.txtViewerCount.text = when (others) {
                            0 -> "Nadie está viendo la transmisión todavía"
                            1 -> "1 persona viendo"
                            else -> "$others personas viendo"
                        }
                        loadQrIfNeeded(state.viewerUrl)
                        // El chat solo tiene sentido con la emisión ya en directo de verdad
                        // (señalización confirmada) — antes de eso no hay a quién mandarle nada.
                        if (!chatLive) {
                            chatLive = true
                            // El chat empieza plegado en su burbuja 💬: así no tapa los
                            // botones (Detener incluido). Avisa de mensajes nuevos con el
                            // contador y se abre con un toque. También con la vista previa
                            // ampliada: así no tapa la imagen.
                            chatHidden = true
                            updateChatVisibility()
                            // Recién arrancada aquí con una cámara: directamente a pantalla
                            // completa (el QR sigue a mano en su botón 🔳). Sin cámara (pantalla
                            // compartida, solo audio) o con la vista previa oculta no hay imagen
                            // que ampliar: se baja al enlace/QR para compartirlo.
                            // Al abrir la app con la emisión ya en marcha, se queda arriba.
                            if (scrollToShareWhenLive) {
                                scrollToShareWhenLive = false
                                val camera = state.activeSource == VideoSource.FRONT_CAMERA ||
                                    state.activeSource == VideoSource.BACK_CAMERA
                                if (camera || state.activeSource == VideoSource.SCREEN) {
                                    setPreviewFullscreen(true)
                                } else {
                                    binding.scrollMain.postDelayed({
                                        binding.scrollMain.smoothScrollTo(0, binding.cardShare.top - dp(12))
                                    }, 700)
                                }
                            }
                        }
                    } else if (!state.isRunning) {
                        if (!pendingStart) showPreviewLink()
                        setPreviewFullscreen(false)
                        chatLive = false
                        chatHidden = false
                        unreadCount = 0
                        updateChatVisibility()
                        clearRenderedChat()
                        clearChatPhotos()
                        cancelChatVoice()
                        ChatAudioPlayer.clear(this@MainActivity)
                        setInputsEnabled(true)
                    }

                    updateSourceButtonStates()
                    updateAudioButtonStates()
                    updateBackCameraControls()
                    renderConversation(BroadcastEngine.conversationState.value)
                }
            }
        }
    }

    private var lastQrUrl: String? = null
    private fun loadQrIfNeeded(url: String) {
        if (url == lastQrUrl) return
        lastQrUrl = url
        lifecycleScope.launch {
            val bitmap = QrUtils.qrBitmap(url)
            if (url != lastQrUrl) return@launch // ya se pidió otro enlace
            if (bitmap != null) {
                binding.imgQr.setImageBitmap(bitmap)
                binding.imgQr.visibility = android.view.View.VISIBLE
            } else {
                binding.imgQr.visibility = android.view.View.GONE
            }
        }
    }

    /** Comparte el QR como imagen (con el enlace también en texto) para que se pueda escanear. */
    private fun shareQrImage(url: String, title: String, @androidx.annotation.DrawableRes logoRes: Int) {
        lifecycleScope.launch {
            // Se pide aparte, con corrección alta: el logo del centro tapa parte del código.
            val qr = QrUtils.qrBitmap(url, QrUtils.SHARE_QR_PX, ecc = com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.H)
            if (qr == null) {
                Toast.makeText(this@MainActivity, "No se pudo generar el QR. Revisa la conexión.", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val uri = withContext(Dispatchers.IO) {
                val dir = File(cacheDir, "shared").apply { mkdirs() }
                val file = File(dir, "quickstream_qr.png")
                file.outputStream().use { QrUtils.buildShareImage(this@MainActivity, qr, url, title, logoRes).compress(Bitmap.CompressFormat.PNG, 100, it) }
                FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", file)
            }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, url)
                clipData = ClipData.newRawUri("QR", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Compartir QR"))
        }
    }

    override fun onDestroy() {
        cancelChatVoice()
        ChatAudioPlayer.stop()
        if (!isChangingConfigurations) {
            ControlsNotification.appOpen = false
            ControlsNotification.cancelIdle(this)
        }
        detachLocalPreview()
        if (localRendererReady) {
            binding.localRenderer.release()
            localRendererReady = false
        }
        detachRemoteVideo()
        if (rendererReady) {
            binding.remoteRenderer.release()
            rendererReady = false
        }
        super.onDestroy()
        // La emisión sigue viva en el Service aunque se cierre la Activity;
        // solo se detiene si el usuario pulsa "Detener".
    }
}
