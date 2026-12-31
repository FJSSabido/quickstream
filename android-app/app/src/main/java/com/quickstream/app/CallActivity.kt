package com.quickstream.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.quickstream.app.databinding.ActivityCallBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pantalla de la llamada de un amigo: suena (aceptar / rechazar) y, al aceptar, este
 * móvil entra como invitado en el directo del amigo, con su cámara y su micro, y ve
 * la cuadrícula con todos. Se abre desde la notificación de la llamada (ver Friends).
 */
class CallActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ACCEPT = "accept"
        const val EXTRA_DECLINE = "decline"
        private const val DEFAULT_SERVER_URL = "https://camstream-9ynp.onrender.com"
    }

    private lateinit var binding: ActivityCallBinding
    private var call: IncomingCall? = null
    private var inCall = false
    /** Permiso del servidor para invitar a tus amigos (vacío con un servidor antiguo). */
    private var inviteToken = ""
    /** Quién eres en esta llamada (lo dice el servidor al entrar). */
    private var myIdentity = ""
    /** Aceptaste disculparte porque el servidor lo pidió (p. ej. tras reinstalar la app). */
    private var apologyAccepted = false
    private var sawHost = false
    private var hostGoneJob: kotlinx.coroutines.Job? = null
    private var micOn = true
    private var camOn = true
    private var paused = false
    private var controlsHidden = false
    private var wasTogether = false
    private var askedNear = false
    private var nearDialog: androidx.appcompat.app.AlertDialog? = null
    private var leftHanded = true

    private val askPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.values.all { it }) joinCall()
        else {
            Toast.makeText(this, if (isPodcast) "Hace falta el micrófono para hablar en el podcast"
                else "Hace falta la cámara y el micrófono para salir en el directo", Toast.LENGTH_LONG).show()
        }
    }

    private val askScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null && inCall) CallScreenService.start(this, data)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Que se vea y encienda la pantalla aunque el móvil esté bloqueado, como una llamada.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityCallBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Friends.init(this)

        binding.btnAccept.setOnClickListener { accept() }
        binding.btnDecline.setOnClickListener { decline() }
        setupControls()
        setupChat()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    chat.isOpen -> showChat(false)
                    binding.callGrid.unfocus() -> {}
                    inCall -> confirmHangUp()
                    else -> decline()
                }
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                GuestCall.state.collect { s ->
                    if (!inCall) return@collect
                    binding.callGrid.render(s.tiles)
                    if (s.expelled) { leaveExpelled(); return@collect }
                    if (s.screen) camOn = false // la cámara se ha soltado: su botón queda apagado
                    if (s.together != wasTogether) { wasTogether = s.together; micOn = GuestCall.micWanted }
                    askIfTogether(s)
                    renderButtons()
                    renderMode(s.privateMode)
                    if (s.tiles.any { it.identity == "host" }) sawHost = true
                    if (!s.connected && s.error != null) {
                        Toast.makeText(this@CallActivity, s.error, Toast.LENGTH_LONG).show()
                        hangUp()
                        return@collect
                    }
                    // Quien emite ha terminado (o se ha ido): se cuelga solo, pero tras un
                    // margen, por si solo ha sido un corte de un momento.
                    val hostGone = sawHost && s.tiles.none { it.identity == "host" }
                    if (hostGone && hostGoneJob == null) {
                        hostGoneJob = launch {
                            kotlinx.coroutines.delay(12_000)
                            if (!inCall) return@launch
                            Toast.makeText(this@CallActivity, if (isPodcast) "El podcast ha terminado" else "El directo ha terminado", Toast.LENGTH_LONG).show()
                            hangUp()
                        }
                    } else if (!hostGone) {
                        hostGoneJob?.cancel()
                        hostGoneJob = null
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                GuestCall.notices.collect { if (inCall) Toast.makeText(this@CallActivity, it, Toast.LENGTH_SHORT).show() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Friends.expelled.collect { if (inCall && it == myIdentity) leaveExpelled() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Friends.guestCallStatus.collect { s ->
                    if (!inCall) return@collect
                    val name = Friends.nameOf(s.to) ?: "Tu amigo"
                    val text = when (s.status) {
                        "ringing" -> "Le está sonando a $name"
                        "accepted" -> "$name ha aceptado: está entrando"
                        "declined" -> "$name no puede ponerse ahora"
                        "error" -> s.message.ifEmpty { "No se pudo llamar a $name" }
                        else -> "$name no está disponible ahora"
                    }
                    Toast.makeText(this@CallActivity, text, Toast.LENGTH_SHORT).show()
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Friends.incoming.collect { c ->
                    // La llamada se ha cancelado mientras sonaba.
                    if (!inCall && c == null && call != null) finish()
                }
            }
        }
        handle(intent)
    }

    // Mientras se ve esta pantalla, conectado: aceptar o rechazar llega al momento.
    override fun onStart() {
        super.onStart()
        val base = getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
            .getString("serverUrl", null)?.trim()?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL
        Friends.acquire(base)
    }

    override fun onStop() {
        chat.onStop()
        Friends.release()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        if (inCall) return
        val c = Friends.incoming.value
        if (c == null) { finish(); return }
        call = c
        binding.txtCaller.text = (Friends.nameOf(c.fromId) ?: c.fromName) + " te llama"
        binding.txtCallInfo.text = when {
            isPodcast && c.fromGuest -> "Te invita a hablar en el podcast en el que está. Se grabará tu voz para el episodio."
            isPodcast -> "Te invita a hablar en su podcast. Se grabará tu voz para el episodio."
            c.priv && c.fromGuest -> "🔒 Te invita a la llamada privada en la que está: solo os veréis y oiréis quienes estéis en ella, hasta que quien emite la haga pública (y te enterarás aquí)."
            c.fromGuest -> "📡 Te invita al directo en el que está: te verán y oirán quienes lo estén mirando, también desde la web."
            c.priv -> "🔒 Te invita a una llamada privada: solo os veréis y oiréis vosotros. Quien mire su directo no os verá hasta que la haga pública (y te enterarás aquí)."
            else -> "📡 Te invita a salir en su directo: te verán y oirán quienes lo estén mirando, también desde la web."
        }
        when {
            intent.getBooleanExtra(EXTRA_DECLINE, false) -> decline()
            intent.getBooleanExtra(EXTRA_ACCEPT, false) -> accept()
        }
    }

    /** Llamada para hablar en un podcast: solo audio, sin cámara. */
    private val isPodcast: Boolean get() = call?.kind == "podcast"

    private fun accept() {
        if (Profile.needsApology && !apologyAccepted) askApology(Profile.stats.value.icon, onNo = { decline() }) { checkPermissionsAndJoin() }
        else checkPermissionsAndJoin()
    }

    /** Expulsado de una llamada anterior: para unirse a otra hay que aceptar disculparse. */
    private fun askApology(icon: String, onNo: () -> Unit, onYes: () -> Unit) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("$icon Antes de entrar")
            .setMessage((if (icon == "🔗") "Saliste de una llamada anterior al expulsar a alguien relacionado contigo." else "Te expulsaron de una llamada anterior.") +
                " Para unirte a esta tienes que pedir disculpas: los demás verán $icon junto a tu nombre durante ${ProfileStats.CLEAN_CALLS} llamadas.")
            .setCancelable(false)
            .setNegativeButton("No entrar") { _, _ -> onNo() }
            .setPositiveButton("Acepto disculparme") { _, _ -> apologyAccepted = true; onYes() }
            .show()
    }

    private fun checkPermissionsAndJoin() {
        val needed = if (isPodcast) listOf(Manifest.permission.RECORD_AUDIO)
            else listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) joinCall() else askPermissions.launch(missing.toTypedArray())
    }

    private fun decline() {
        call?.let { Friends.answer(it, accept = false) }
        finish()
    }

    private fun joinCall() {
        val c = call ?: return
        if (inCall) return
        inCall = true
        Friends.answer(c, accept = true)
        binding.ringButtons.visibility = View.GONE
        binding.txtCallInfo.text = "Entrando en el directo…"
        enter(c)
    }

    private fun enter(c: IncomingCall) {
        lifecycleScope.launch {
            val grant = withContext(Dispatchers.IO) { fetchGuestToken(c) }
            if (grant != null && grant.optBoolean("needApology") && !apologyAccepted) {
                askApology(ProfileStats.icon(grant.optInt("direct"), grant.optInt("proxy")), onNo = { inCall = false; finish() }) { enter(c) }
                return@launch
            }
            if (grant == null || grant.optString("token").isEmpty()) {
                val msg = grant?.optString("error")?.takeIf { it.isNotEmpty() } ?: "No se pudo entrar en el directo."
                Toast.makeText(this@CallActivity, msg, Toast.LENGTH_LONG).show()
                inCall = false
                finish()
                return@launch
            }
            inviteToken = grant.optString("inviteToken")
            myIdentity = grant.optString("identity")
            if (apologyAccepted) Profile.apologise()
            Profile.callJoined()
            binding.ringPanel.visibility = View.GONE
            binding.callGrid.visibility = View.VISIBLE
            binding.callControls.visibility = View.VISIBLE
            GuestCall.connect(this@CallActivity, grant.optString("url"), grant.optString("token"), podcast = isPodcast) {
                GuestCall.publish(front = true, mic = true, camera = !isPodcast)
            }
            val near = grant.optJSONArray("near")
            GuestCall.noteNear((0 until (near?.length() ?: 0)).map { near!!.optString(it) })
            GuestCall.notePrivate(grant.optBoolean("private", c.priv))
            if (!isPodcast) GuestChat.connect(serverBase(), c.room, grant.optString("chatToken"))
            if (isPodcast) {
                camOn = false
                listOf(binding.callFront, binding.callBack, binding.callScreen, binding.callShare)
                    .forEach { it.visibility = View.GONE }
            }
            layoutControls()
            renderButtons()
        }
    }

    /** Una vez por llamada, si hay alguien en tu misma red: puede que estéis en la misma habitación. */
    private fun askIfTogether(s: GuestCallState) {
        if (askedNear || !s.publishing) return
        val near = GuestCall.nearTiles()
        if (near.isEmpty()) return
        askedNear = true
        if (!s.together) nearDialog = TogetherButton.ask(this, near, isPodcast)
    }

    private fun fetchGuestToken(c: IncomingCall): JSONObject? = postJson("${serverBase()}/livekit/guest-token",
        JSONObject().put("room", c.room).put("code", c.code).put("name", Friends.myName.ifEmpty { "Invitado" })
            .put("apology", apologyAccepted || Profile.apologised)
            .put("before", marksJson(sorry = true)).put("pending", marksJson(sorry = false)))

    private fun postJson(url: String, body: JSONObject): JSONObject? = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val ok = conn.responseCode in 200..299
        val text = (if (ok) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: "{}"
        JSONObject(text)
    } catch (e: Exception) {
        null
    }

    // ---- Mandos del invitado: los mismos arcos que los de quien emite (ver FsArc) ----

    private fun setupControls() {
        val prefs = getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
        leftHanded = prefs.getBoolean("fsLeftHanded", true)
        val b = binding
        b.callFront.setOnClickListener { chooseCamera(front = true) }
        b.callBack.setOnClickListener { chooseCamera(front = false) }
        b.callMic.setOnClickListener {
            if (paused) return@setOnClickListener
            micOn = !micOn
            GuestCall.setMicEnabled(micOn)
            renderButtons()
        }
        b.callScreen.setOnClickListener {
            if (paused) return@setOnClickListener
            if (GuestCall.state.value.screen) GuestCall.stopScreen()
            else askScreen.launch((getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as android.media.projection.MediaProjectionManager).createScreenCaptureIntent())
        }
        // Pausa: los demás dejan de verte y oírte, pero sigues en el directo.
        b.callPause.setOnClickListener {
            paused = !paused
            GuestCall.setHeld(paused)
            if (!isPodcast) GuestCall.setImageHeld(paused, camera = camOn)
            renderButtons()
        }
        b.callGrid.onExpel = { t -> FriendsDialog.confirmExpel(this, t) { expel(t) } }
        b.callHangUp.setOnClickListener { confirmHangUp() }
        b.callInvite.setOnClickListener { showInvite() }
        b.callShare.setOnClickListener { showShareDialog() }
        b.callHide.setOnClickListener {
            controlsHidden = !controlsHidden
            renderButtons()
        }
        b.callSide.setOnClickListener {
            leftHanded = !leftHanded
            prefs.edit().putBoolean("fsLeftHanded", leftHanded).apply()
            layoutControls()
        }
        b.callControls.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutControls() }
    }

    /** Elegir la cámara que ya está encendida la apaga; la otra, cambia a ella. */
    private fun chooseCamera(front: Boolean) {
        if (paused) return
        if (camOn && GuestCall.isFrontCamera == front) {
            camOn = false
            GuestCall.setCameraEnabled(false)
        } else {
            GuestCall.showCamera(front)
            camOn = true
        }
        renderButtons()
    }

    private fun layoutControls() {
        val b = binding
        FsArc.layout(
            b.callControls, leftHanded,
            outer = if (isPodcast) listOf(b.callMic, b.callInvite, b.callPause)
                else listOf(b.callFront, b.callBack, b.callMic, b.callScreen, b.callInvite),
            inner = if (isPodcast) listOf(b.callHangUp) else listOf(b.callPause, b.callHangUp, b.callShare, b.callChat),
            hide = b.callHide, side = b.callSide,
        )
        if (isPodcast) FsArc.sideOnTop(b.callControls, leftHanded, b.callSide)
        placeChatBadge()
    }

    private fun renderButtons() {
        val b = binding
        fun tint(v: View, on: Boolean) {
            v.backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, if (on) R.color.state_on else R.color.state_off)
            )
        }
        val front = GuestCall.isFrontCamera
        tint(b.callFront, camOn && front && !paused)
        tint(b.callBack, camOn && !front && !paused)
        tint(b.callMic, micOn && !paused)
        val screen = GuestCall.state.value.screen
        tint(b.callScreen, screen && !paused)
        b.callScreen.contentDescription = if (screen) "Dejar de compartir tu pantalla" else "Compartir tu pantalla"
        tint(b.callPause, paused)
        b.callMic.text = if (micOn) "🎙️" else "🔇"
        b.callPause.text = if (paused) "▶" else "⏸"
        b.callPause.contentDescription = if (paused) "Reanudar" else "Pausar"
        listOf(b.callFront, b.callBack, b.callMic, b.callScreen).forEach { it.alpha = if (paused) 0.45f else 1f }
        val show = if (controlsHidden) View.GONE else View.VISIBLE
        val all = if (isPodcast) listOf(b.callMic, b.callPause, b.callHangUp, b.callSide)
            else listOf(b.callFront, b.callBack, b.callMic, b.callScreen, b.callPause, b.callHangUp, b.callShare, b.callChat, b.callSide)
        all.forEach { it.visibility = show }
        if (isPodcast) b.callChat.visibility = View.GONE
        b.callInvite.visibility = if (inviteToken.isEmpty()) View.GONE else show
        renderChatBadge()
        b.callHide.text = if (controlsHidden) "🎛️" else "🙈"
        b.callHide.contentDescription = if (controlsHidden) "Mostrar los mandos" else "Ocultar los mandos"
    }

    // ---- Chat del directo ----

    private fun serverBase(): String =
        getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
            .getString("serverUrl", null)?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL

    private lateinit var chat: ChatPanel
    private var chatUnread = 0

    private fun setupChat() {
        chat = ChatPanel(this, binding.callChatPanel, GuestChat,
            onUnread = { n -> chatUnread = n; renderChatBadge() },
            onClose = { showChat(false) })
        binding.callChat.setOnClickListener { showChat(!chat.isOpen) }
    }

    private fun showChat(open: Boolean) {
        chat.setOpen(open)
        renderChatBadge()
    }

    private fun renderChatBadge() {
        val n = chatUnread
        val b = binding
        b.callChatBadge.visibility =
            if (n > 0 && !controlsHidden && !isPodcast && inCall) View.VISIBLE else View.GONE
        b.callChatBadge.text = if (n > 99) "99+" else n.toString()
        placeChatBadge()
    }

    // El número, arriba a la derecha de la burbuja 💬 (que coloca FsArc).
    private fun placeChatBadge() {
        val b = binding
        b.callChat.post {
            b.callChatBadge.translationX = b.callChat.translationX + b.callChat.left + b.callChat.width - b.callChatBadge.width * 0.7f
            b.callChatBadge.translationY = b.callChat.translationY + b.callChat.top - b.callChatBadge.height * 0.3f
        }
    }

    // ---- Llamada privada o en el directo ----
    private var lastPrivate: Boolean? = null

    private fun renderMode(private: Boolean) {
        if (isPodcast) { binding.callModeBanner.visibility = View.GONE; return }
        binding.callModeBanner.visibility = View.VISIBLE
        binding.callModeBanner.text = if (private) "🔒 Llamada privada: solo os veis vosotros"
            else "📡 En directo: te ven los espectadores"
        if (lastPrivate != null && lastPrivate != private) {
            Toast.makeText(this,
                if (private) "🔒 Ahora es una llamada privada: quien mira el directo ya no os ve ni os oye."
                else "📡 Ahora salís en el directo: os ven y oyen los espectadores.",
                Toast.LENGTH_LONG).show()
        }
        lastPrivate = private
    }

    private fun confirmHangUp() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("¿Colgar?")
            .setMessage(if (isPodcast) "Saldrás del podcast; quien graba sigue." else "Saldrás del directo; quien emite sigue en marcha.")
            .setNegativeButton("Seguir", null)
            .setPositiveButton("Colgar") { _, _ -> hangUp() }
            .show()
    }

    /** Expulsa a alguien que ha entrado por ti (el servidor lo comprueba). */
    private fun expel(t: GuestTile) {
        val c = call ?: return
        val base = serverBase()
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                postJson("$base/livekit/guest-expel", JSONObject().put("room", c.room).put("token", inviteToken).put("identity", t.identity))
            }
            val text = if (r != null && r.optInt("removed") > 0) "${t.name} ha sido expulsado"
                else r?.optString("error")?.takeIf { it.isNotEmpty() } ?: "No se pudo expulsar. Inténtalo otra vez."
            Toast.makeText(this@CallActivity, text, Toast.LENGTH_LONG).show()
        }
    }

    private fun marksJson(sorry: Boolean) = Profile.stats.value.marks(sorry).let { (d, p) -> JSONObject().put("direct", d).put("proxy", p) }

    private fun leaveExpelled() {
        if (!inCall) return
        inCall = false
        Profile.recordExpulsion(myIdentity, direct = false, who = "", at = 0L)
        chat.setOpen(false)
        binding.callGrid.clear()
        GuestChat.disconnect()
        GuestCall.leave()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Has salido de la llamada")
            .setMessage(Profile.describe(myIdentity) + "\n\nQueda apuntado en tu perfil. Podrás unirte a otras llamadas si aceptas disculparte.")
            .setCancelable(false)
            .setPositiveButton("Entendido") { _, _ -> finish() }
            .show()
    }

    /** Invitar a tus amigos a la llamada en la que estás; ellos podrán invitar a los suyos. */
    private fun showInvite() {
        val c = call ?: return
        FriendsDialog.showGuestInvite(this,
            onCall = { f ->
                val sent = Friends.callAsGuest(c.room, inviteToken, f)
                Toast.makeText(this, if (sent) "Llamando a ${f.name}…" else "Sin conexión ahora mismo. Prueba en unos segundos.",
                    Toast.LENGTH_SHORT).show()
            },
            // La página del enlace entra con cámara: no sirve para un podcast.
            onExpel = { t -> expel(t) },
            onLink = if (isPodcast) null else { { shareInviteLink(c) } },
        )
    }

    private fun shareInviteLink(c: IncomingCall) {
        val base = serverBase()
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                postJson("$base/livekit/guest-invite", JSONObject().put("room", c.room).put("token", inviteToken))
            }
            val code = r?.optString("code").orEmpty()
            if (code.isEmpty()) {
                Toast.makeText(this@CallActivity, r?.optString("error")?.takeIf { it.isNotEmpty() }
                    ?: "No se pudo crear la invitación.", Toast.LENGTH_LONG).show()
                return@launch
            }
            val link = "$base/join/${java.net.URLEncoder.encode(c.room, "UTF-8")}#$code"
            startActivity(Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "📞 Entra en la llamada con nosotros en QuickStream: $link"),
                "Invitar a la llamada"
            ))
        }
    }

    /** Enlace y QR del directo en el que sales, para que más gente lo vea. */
    private fun showShareDialog() {
        val c = call ?: return
        val base = getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
            .getString("serverUrl", null)?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL
        val link = "$base/watch/${java.net.URLEncoder.encode(c.room, "UTF-8")}"
        val dp = resources.displayMetrics.density
        val qr = android.widget.ImageView(this).apply {
            setBackgroundResource(R.drawable.bg_qr)
            val pad = (10 * dp).toInt()
            setPadding(pad, pad, pad, pad)
            contentDescription = "Código QR del directo"
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            val pad = (20 * dp).toInt()
            setPadding(pad, pad, pad, 0)
            addView(qr, android.widget.LinearLayout.LayoutParams((220 * dp).toInt(), (220 * dp).toInt()))
            addView(android.widget.TextView(this@CallActivity).apply {
                text = link
                setTextIsSelectable(true)
                gravity = android.view.Gravity.CENTER
                setPadding(0, (10 * dp).toInt(), 0, 0)
            })
        }
        lifecycleScope.launch { QrUtils.fetchQrBitmap(link)?.let { qr.setImageBitmap(it) } }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Enlace del directo")
            .setView(box)
            .setNegativeButton("Cerrar", null)
            .setPositiveButton("Compartir") { _, _ ->
                startActivity(Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link),
                    "Compartir el directo"
                ))
            }
            .show()
    }

    private fun hangUp() {
        inCall = false
        binding.callGrid.clear()
        GuestChat.disconnect()
        GuestCall.leave()
        finish()
    }

    override fun onDestroy() {
        chat.onDestroy()
        if (isFinishing && inCall) { binding.callGrid.clear(); GuestChat.disconnect(); GuestCall.leave() }
        super.onDestroy()
    }
}
