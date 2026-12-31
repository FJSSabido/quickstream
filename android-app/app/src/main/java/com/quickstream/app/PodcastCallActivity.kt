package com.quickstream.app

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.quickstream.app.databinding.ActivityCallBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * La llamada del podcast para quien graba: la misma pantalla que ve quien está invitado
 * (CallActivity), con un recuadro por persona y su volumen, tu micro, ➕ y colgar. Aquí ⏸
 * pausa la grabación y colgar no la termina: sigue solo contigo. Salir con «atrás» no
 * cuelga; se vuelve desde la pantalla principal.
 */
class PodcastCallActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCallBinding
    private var controlsHidden = false
    private var leftHanded = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityCallBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupControls()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PodcastCall.open.collect { if (!it) finish() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { GuestCall.state.collect { render(it) } }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { PodcastRecorder.state.collect { renderButtons() } }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { renderBanner(); delay(500) } }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PodcastCall.callStatus.collect { (to, status) -> toast(PodcastCall.statusText(to, status)) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { GuestCall.notices.collect { toast(it) } }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun setupControls() {
        val prefs = getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
        leftHanded = prefs.getBoolean("fsLeftHanded", true)
        val b = binding
        // Solo sonido y sin chat: esos mandos no pintan nada aquí.
        listOf(b.ringButtons, b.callFront, b.callBack, b.callScreen, b.callShare, b.callChat, b.callChatBadge)
            .forEach { it.visibility = View.GONE }
        b.txtCaller.text = "Llamando a ${PodcastCall.lastCalled}…"
        b.txtCallInfo.text = "Si acepta, hablará contigo y su voz quedará grabada en el episodio."
        b.callControls.visibility = View.VISIBLE
        b.callModeBanner.visibility = View.VISIBLE

        b.callMic.setOnClickListener {
            GuestCall.setMicEnabled(!GuestCall.micWanted)
            renderButtons()
        }
        b.callInvite.setOnClickListener {
            FriendsDialog.showGuestInvite(this,
                onCall = { f -> toast(PodcastCall.callFriend(this, f) ?: "🎙️ Llamando a ${f.name} a tu podcast…") },
                onExpel = { t -> PodcastCall.expel(t.identity) },
                onLink = null, // la página del enlace entra con cámara: no sirve para un podcast
            )
        }
        b.callPause.setOnClickListener {
            PodcastService.send(this, if (recordingPaused) PodcastService.ACTION_RESUME else PodcastService.ACTION_PAUSE)
        }
        b.callHangUp.setOnClickListener { confirmHangUp() }
        b.callGrid.onExpel = { t -> FriendsDialog.confirmExpel(this, t) { PodcastCall.expel(t.identity) } }
        b.callHide.setOnClickListener { controlsHidden = !controlsHidden; renderButtons() }
        b.callSide.setOnClickListener {
            leftHanded = !leftHanded
            prefs.edit().putBoolean("fsLeftHanded", leftHanded).apply()
            layoutControls()
        }
        b.callControls.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutControls() }
    }

    private val recordingPaused get() = PodcastRecorder.state.value.status == PodcastStatus.PAUSED

    private fun layoutControls() {
        val b = binding
        FsArc.layout(b.callControls, leftHanded, outer = listOf(b.callMic, b.callInvite, b.callPause),
            inner = listOf(b.callHangUp), hide = b.callHide, side = b.callSide)
        FsArc.sideOnTop(b.callControls, leftHanded, b.callSide)
    }

    private fun render(s: GuestCallState) {
        val b = binding
        val inside = s.publishing && GuestCall.currentRoom != null
        b.ringPanel.visibility = if (inside) View.GONE else View.VISIBLE
        b.callGrid.visibility = if (inside) View.VISIBLE else View.GONE
        b.callGrid.render(if (inside) s.tiles else emptyList())
        renderButtons()
    }

    private fun renderButtons() {
        val b = binding
        fun tint(v: View, on: Boolean) {
            v.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, if (on) R.color.state_on else R.color.state_off))
        }
        val inside = GuestCall.state.value.publishing
        val mic = GuestCall.micWanted
        tint(b.callMic, mic)
        b.callMic.text = if (mic) "🎙️" else "🔇"
        b.callMic.contentDescription = if (mic) "Silenciar tu micro" else "Activar tu micro"
        tint(b.callPause, recordingPaused)
        b.callPause.text = if (recordingPaused) "▶" else "⏸"
        b.callPause.contentDescription = if (recordingPaused) "Seguir grabando" else "Pausar la grabación"
        val show = if (controlsHidden) View.GONE else View.VISIBLE
        listOf(b.callPause, b.callHangUp, b.callSide).forEach { it.visibility = show }
        // Hasta estar dentro no hay micro que silenciar ni sala a la que invitar.
        listOf(b.callMic, b.callInvite).forEach { it.visibility = if (inside) show else View.GONE }
        b.callHide.text = if (controlsHidden) "🎛️" else "🙈"
        b.callHide.contentDescription = if (controlsHidden) "Mostrar los mandos" else "Ocultar los mandos"
        renderBanner()
    }

    private fun renderBanner() {
        val time = formatDuration(PodcastRecorder.elapsedMs())
        binding.callModeBanner.text = when {
            recordingPaused -> "⏸ En pausa: no se graba · $time"
            !GuestCall.micWanted -> "🔴 $time · sin tu voz"
            else -> "🔴 Grabando · $time"
        }
    }

    private fun confirmHangUp() {
        AlertDialog.Builder(this)
            .setTitle("¿Colgar?")
            .setMessage("Tus amigos saldrán del podcast. La grabación " +
                (if (recordingPaused) "queda en pausa" else "sigue solo con tu voz") + " hasta que la termines.")
            .setNeutralButton("Terminar el podcast") { _, _ -> PodcastService.send(this, PodcastService.ACTION_FINISH) }
            .setNegativeButton("Seguir", null)
            .setPositiveButton("Colgar") { _, _ -> PodcastCall.end() }
            .show()
    }

    override fun onDestroy() {
        binding.callGrid.clear()
        super.onDestroy()
    }
}
