package com.quickstream.app

import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.quickstream.app.databinding.ActivityPodcastBinding
import com.quickstream.app.databinding.DialogPodcastConfirmBinding
import com.quickstream.app.databinding.DialogPodcastEditBinding
import com.quickstream.app.databinding.DialogPodcastPublishBinding
import com.quickstream.app.databinding.DialogPodcastTrimBinding
import com.quickstream.app.databinding.DialogSpreakerSetupBinding
import com.quickstream.app.databinding.DialogSpotifyLinkBinding
import com.quickstream.app.databinding.ItemNumberedPointBinding
import com.quickstream.app.databinding.ItemEpisodeBinding
import kotlinx.coroutines.launch

/**
 * «Mis episodios»: escuchar, poner título y descripción, recortar, borrar y subir a
 * Spotify lo grabado con «Grabar podcast». Se queda en el móvil salvo lo que se publica,
 * que va a Spreaker y de ahí a Spotify.
 */
class PodcastActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPodcastBinding
    private val main = Handler(Looper.getMainLooper())
    private val rows = mutableMapOf<String, ItemEpisodeBinding>()

    private var player: MediaPlayer? = null
    private var playingId: String? = null
    /** Al escuchar un trozo (al recortar): dónde parar. */
    private var stopAtMs: Long? = null
    /** Lo avisa cada vez que algo empieza o deja de sonar (el botón de Recortar lo usa). */
    private var onPlaybackChanged: (() -> Unit)? = null
    /** Episodio que se quería publicar cuando hubo que conectar Spreaker primero. */
    private var publishAfterConnect: String? = null
    private val episodes = mutableMapOf<String, Episode>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPodcastBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.btnBack.setOnClickListener { finish() }
        PodcastService.recoverOrphans(this)
        publishAfterConnect = savedInstanceState?.getString("publishAfterConnect")
        paintSpreaker()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Al terminar de preparar un episodio, aparece aquí solo.
                PodcastRecorder.state.collect { if (it.status == PodcastStatus.IDLE) refresh() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var before = emptySet<String>()
                PodcastPublishService.uploading.collect { now ->
                    // Al acabar una subida se repinta todo (queda «Publicado»); mientras, solo el %.
                    if ((before - now.keys).isNotEmpty()) refresh()
                    else now.keys.forEach { id -> rows[id]?.let { r -> episodes[id]?.let { paintPublish(r, it) } } }
                    before = now.keys
                }
            }
        }
        handleSpreakerReturn(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSpreakerReturn(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("publishAfterConnect", publishAfterConnect)
    }

    override fun onStart() {
        super.onStart()
        // Por si se cambió el nombre del programa en Spreaker.
        if (SpreakerClient.show(this) != null) Thread {
            runCatching { SpreakerClient.refreshShow(this) }
            main.post { if (!isDestroyed) paintSpreaker() }
        }.start()
    }

    override fun onStop() {
        super.onStop()
        stopPlayback()
    }

    private fun refresh() {
        val episodes = PodcastStore.list(this)
        binding.episodesList.removeAllViews()
        rows.clear()
        this.episodes.clear()
        binding.txtEmpty.visibility = if (episodes.isEmpty()) View.VISIBLE else View.GONE
        episodes.forEach { e ->
            val row = ItemEpisodeBinding.inflate(layoutInflater, binding.episodesList, true)
            rows[e.id] = row
            this.episodes[e.id] = e
            bind(row, e)
        }
    }

    private fun bind(row: ItemEpisodeBinding, e: Episode) {
        row.txtEpisodeTitle.text = e.title
        val date = java.text.SimpleDateFormat("d MMM yyyy · HH:mm", java.util.Locale("es", "ES"))
            .format(java.util.Date(e.createdAt))
        row.txtEpisodeMeta.text = "$date · ${formatDuration(e.durationMs)}" +
            if (e.consent) " · ✓ consentido" else ""
        row.txtEpisodeDescription.text = e.description
        row.txtEpisodeDescription.visibility = if (e.description.isBlank()) View.GONE else View.VISIBLE
        row.txtEpisodePosition.text = "0:00 / ${formatDuration(e.durationMs)}"
        row.seekEpisode.max = e.durationMs.toInt().coerceAtLeast(1)
        row.btnEpisodePlay.setOnClickListener { togglePlay(e) }
        row.btnEpisodeEdit.setOnClickListener { showEdit(e) }
        row.btnEpisodeTrim.setOnClickListener { showTrim(e) }
        row.btnEpisodeDelete.setOnClickListener { confirmDelete(e) }
        row.btnEpisodeSpotify.setOnClickListener { publishToSpotify(e) }
        paintPublish(row, e)
        row.btnEpisodeShare.setOnClickListener { shareFile(e) }
        row.btnEpisodeUndo.visibility = if (e.canUndoTrim) View.VISIBLE else View.GONE
        row.btnEpisodeUndo.setOnClickListener { undoTrim(e) }
        row.seekEpisode.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (playingId == e.id) player?.seekTo(p)
                else row.txtEpisodePosition.text = "${formatDuration(p.toLong())} / ${formatDuration(e.durationMs)}"
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            // Mover la barra con el episodio parado lo empieza a reproducir desde ahí.
            override fun onStopTrackingTouch(s: SeekBar) {
                if (playingId != e.id) play(e, s.progress.toLong())
            }
        })
    }

    // ------------------------------------------------------------------------
    // Escuchar

    private fun togglePlay(e: Episode) {
        val p = player
        if (playingId == e.id && p != null) {
            if (p.isPlaying) p.pause() else p.start()
            paintPlaying()
            return
        }
        play(e, 0)
    }

    private fun play(e: Episode, fromMs: Long, untilMs: Long? = null) {
        stopPlayback()
        val p = try {
            MediaPlayer().apply {
                setDataSource(e.audio.path)
                prepare()
            }
        } catch (x: Exception) {
            Toast.makeText(this, "No se puede reproducir este episodio", Toast.LENGTH_LONG).show()
            return
        }
        p.seekTo(fromMs.toInt())
        p.setOnCompletionListener { stopPlayback() }
        p.start()
        player = p
        playingId = e.id
        stopAtMs = untilMs
        rows[e.id]?.seekEpisode?.max = p.duration
        paintPlaying()
        main.post(ticker)
    }

    private val ticker = object : Runnable {
        override fun run() {
            val p = player ?: return
            val row = playingId?.let { rows[it] }
            val pos = p.currentPosition.toLong()
            stopAtMs?.let { if (pos >= it) { stopPlayback(); return } }
            row?.seekEpisode?.progress = pos.toInt()
            row?.txtEpisodePosition?.text = "${formatDuration(pos)} / ${formatDuration(p.duration.toLong())}"
            main.postDelayed(this, 250)
        }
    }

    private fun stopPlayback() {
        main.removeCallbacks(ticker)
        player?.release()
        player = null
        val id = playingId
        playingId = null
        stopAtMs = null
        id?.let { rows[it] }?.let { row ->
            row.seekEpisode.progress = 0
            val total = row.seekEpisode.max.toLong()
            row.txtEpisodePosition.text = "0:00 / ${formatDuration(total)}"
        }
        paintPlaying()
    }

    private fun paintPlaying() {
        rows.forEach { (id, row) ->
            val playing = id == playingId && player?.isPlaying == true
            row.btnEpisodePlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            row.btnEpisodePlay.contentDescription = if (playing) "Pausar" else "Escuchar"
        }
        onPlaybackChanged?.invoke()
    }

    // ------------------------------------------------------------------------
    // Editar, recortar, borrar

    private fun dialog(view: View): AlertDialog = AlertDialog.Builder(this).setView(view).create().apply {
        window?.setBackgroundDrawable(
            android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT),
                (20 * resources.displayMetrics.density).toInt()
            )
        )
    }

    private fun showEdit(e: Episode) {
        val d = DialogPodcastEditBinding.inflate(layoutInflater)
        d.inputEpisodeTitle.setText(e.title)
        d.inputEpisodeDescription.setText(e.description)
        val dlg = dialog(d.root)
        d.btnEditCancel.setOnClickListener { dlg.dismiss() }
        d.btnEditSave.setOnClickListener {
            val title = d.inputEpisodeTitle.text.toString().trim().ifEmpty { PodcastStore.defaultTitle(e.createdAt) }
            PodcastStore.update(this, e.copy(title = title, description = d.inputEpisodeDescription.text.toString().trim()))
            dlg.dismiss()
            refresh()
        }
        dlg.show()
    }

    private fun showTrim(e: Episode) {
        stopPlayback()
        val d = DialogPodcastTrimBinding.inflate(layoutInflater)
        val total = (e.durationMs / 100f).toInt() / 10f // en segundos, de décima en décima
        if (total < 2f) { Toast.makeText(this, "Es demasiado corto para recortarlo", Toast.LENGTH_SHORT).show(); return }
        d.sliderTrim.valueFrom = 0f
        d.sliderTrim.valueTo = total
        d.sliderTrim.stepSize = 0.1f
        d.sliderTrim.setMinSeparationValue(1f)
        d.sliderTrim.values = listOf(0f, total)
        fun range(): Pair<Long, Long> = d.sliderTrim.values.let { (a, b) -> (a * 1000).toLong() to (b * 1000).toLong() }
        fun label() {
            val (a, b) = range()
            d.txtTrimRange.text = "${formatDuration(a)} → ${formatDuration(b)}  (queda ${formatDuration(b - a)})"
        }
        label()
        d.sliderTrim.addOnChangeListener { _, _, _ -> label() }
        // Un solo botón: escucha la selección entera, de principio a fin.
        fun paintPlay() {
            val on = playingId == e.id && player?.isPlaying == true
            d.btnTrimPlay.text = if (on) "Parar" else "Escuchar"
            d.btnTrimPlay.setIconResource(if (on) R.drawable.ic_pause else R.drawable.ic_play)
        }
        onPlaybackChanged = { paintPlay() }
        d.btnTrimPlay.setOnClickListener {
            if (playingId == e.id && player?.isPlaying == true) stopPlayback()
            else { val (a, b) = range(); play(e, a, b) }
        }
        // Al soltar un extremo suena ese corte: el inicio desde ahí, el final sus últimos segundos.
        var before = d.sliderTrim.values.toList()
        d.sliderTrim.addOnSliderTouchListener(object : com.google.android.material.slider.RangeSlider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: com.google.android.material.slider.RangeSlider) {
                before = slider.values.toList()
            }
            override fun onStopTrackingTouch(slider: com.google.android.material.slider.RangeSlider) {
                val (a, b) = range()
                val now = slider.values
                if (now[0] != before[0]) play(e, a, minOf(b, a + 5000))
                else if (now[1] != before[1]) play(e, maxOf(a, b - 5000), b)
            }
        })
        val dlg = dialog(d.root)
        dlg.setOnDismissListener { onPlaybackChanged = null; stopPlayback() }
        d.btnTrimCancel.setOnClickListener { dlg.dismiss() }
        d.btnTrimApply.setOnClickListener {
            val (a, b) = range()
            dlg.dismiss()
            if (a <= 0 && b >= e.durationMs - 100) return@setOnClickListener
            Thread {
                val msg = try {
                    PodcastStore.trim(this, e, a, b)
                    "Episodio recortado. Puedes deshacerlo desde su tarjeta."
                } catch (x: Exception) {
                    "No se pudo recortar: ${x.message}"
                }
                main.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show(); refresh() }
            }.start()
        }
        dlg.show()
    }

    /** Aviso con el estilo de la app. [danger] pinta el botón de aceptar en rojo. */
    private fun confirm(title: String, message: String, ok: String, cancel: String = "Cancelar",
                        danger: Boolean = false, alignStart: Boolean = false,
                        points: List<String> = emptyList(), onCancel: (() -> Unit)? = null,
                        onOk: () -> Unit) {
        val d = DialogPodcastConfirmBinding.inflate(layoutInflater)
        d.txtConfirmTitle.text = title
        d.txtConfirmMessage.text = message
        d.txtConfirmMessage.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        if (points.isNotEmpty()) {
            d.confirmPoints.visibility = View.VISIBLE
            addPoints(d.confirmPoints, points)
        }
        if (alignStart) {
            d.txtConfirmMessage.gravity = android.view.Gravity.START
            d.txtConfirmMessage.setTextColor(getColor(R.color.text_primary))
        }
        d.btnConfirmOk.text = ok
        d.btnConfirmCancel.text = cancel
        if (danger) {
            d.btnConfirmOk.backgroundTintList =
                android.content.res.ColorStateList.valueOf(getColor(R.color.off_red))
            d.btnConfirmOk.setTextColor(getColor(R.color.state_on_text))
        }
        val dlg = dialog(d.root)
        // Solo el botón lanza onCancel; tocar fuera del aviso no hace nada.
        d.btnConfirmCancel.setOnClickListener { dlg.dismiss(); onCancel?.invoke() }
        d.btnConfirmOk.setOnClickListener { dlg.dismiss(); onOk() }
        dlg.show()
    }

    /** Puntos numerados con círculos amarillos; las palabras entre <b> van en lila. */
    private fun addPoints(into: android.widget.LinearLayout, points: List<String>) {
        points.forEachIndexed { i, text ->
            val row = ItemNumberedPointBinding.inflate(layoutInflater, into, true)
            row.txtPointNumber.text = (i + 1).toString()
            row.txtPointText.text = highlight(text)
        }
    }

    private fun undoTrim(e: Episode) {
        if (playingId == e.id) stopPlayback()
        val msg = try {
            val r = PodcastStore.undoTrim(this, e)
            "Recorte deshecho: vuelve a durar ${formatDuration(r.durationMs)}"
        } catch (x: Exception) { x.message ?: "No se pudo deshacer el recorte" }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        refresh()
    }

    private fun confirmDelete(e: Episode) {
        confirm(
            "¿Borrar el episodio?",
            "«${e.title}» se borra de este móvil y no se puede recuperar. Si ya lo publicaste, sigue en Spotify.",
            "Borrar", danger = true
        ) {
            if (playingId == e.id) stopPlayback()
            PodcastStore.delete(this, e.id)
            refresh()
        }
    }

    // ------------------------------------------------------------------------
    // Publicar en Spotify (a través de Spreaker) y compartir

    private fun fileUri(e: Episode): Uri =
        FileProvider.getUriForFile(this, "$packageName.fileprovider", e.audio)

    private fun publishToSpotify(e: Episode) {
        stopPlayback()
        when {
            PodcastPublishService.uploading.value.containsKey(e.id) ->
                Toast.makeText(this, "Ya se está publicando", Toast.LENGTH_SHORT).show()
            e.published -> {
                val date = java.text.SimpleDateFormat("d 'de' MMMM", java.util.Locale("es", "ES"))
                    .format(java.util.Date(e.publishedAt))
                val spotify = SpreakerClient.spotifyUrl(this)
                when {
                    spotify != null -> confirm("Ya está publicado",
                        "«${e.title}» se publicó el $date. Si ha pasado un rato, ya está en Spotify.",
                        "Abrir en Spotify", cancel = "Cerrar") { openUrl(spotify) }
                    e.publishedUrl.isNotBlank() -> confirm("Ya está publicado",
                        "«${e.title}» se publicó el $date y ya se puede escuchar en Spreaker. " +
                            "La primera vez, Spotify tarda hasta 2 días en revisar tu programa.",
                        "Ver en Spreaker", cancel = "Cerrar") { openUrl(e.publishedUrl) }
                    else -> toast("«${e.title}» ya se publicó el $date.")
                }
            }
            SpreakerClient.mayBeTooLarge(e.audio) -> warnTooLarge(e)
            else -> startPublish(e)
        }
    }

    private fun startPublish(e: Episode) {
        when {
            !SpreakerClient.isConnected(this) -> { publishAfterConnect = e.id; showSpreakerSetup() }
            SpreakerClient.show(this) == null -> { publishAfterConnect = e.id; chooseShow() }
            else -> askPublish(e)
        }
    }

    /** Antes de subir algo que pasa del tamaño que suele aceptar Spreaker (unas 5 horas). */
    private fun warnTooLarge(e: Episode) {
        val mb = e.audio.length() / (1024 * 1024)
        confirm(
            "Puede que sea demasiado largo",
            "Este episodio dura ${formatDuration(e.durationMs)} y ocupa $mb MB. Spreaker suele rechazar " +
                "archivos de más de ${SpreakerClient.MAX_UPLOAD_BYTES / (1024 * 1024)} MB (unas 5 horas), " +
                "y no se sabría hasta terminar de subirlo. Recórtalo o divídelo en dos episodios.",
            "Recortar", cancel = "Subir igualmente",
            onCancel = { startPublish(e) }
        ) { showTrim(e) }
    }

    /** Pregunta antes de publicar, con el nombre del programa tal como está ahora en Spreaker. */
    private fun askPublish(e: Episode) {
        Thread {
            val result = runCatching { SpreakerClient.refreshShow(this) }
            main.post {
                if (isFinishing || isDestroyed) return@post
                paintSpreaker()
                val x = result.exceptionOrNull()
                when {
                    x is SpreakerClient.AuthException -> {
                        publishAfterConnect = e.id
                        confirm("Hay que volver a conectar", "Spreaker ya no acepta el permiso de QuickStream.",
                            "Conectar", cancel = "Ahora no") { showSpreakerSetup() }
                    }
                    // Sin internet se usa el último nombre conocido: la subida ya avisará si falla.
                    x == null && result.getOrNull() == null -> { publishAfterConnect = e.id; chooseShow() }
                    else -> SpreakerClient.show(this)?.let { confirmPublish(e, it) }
                }
            }
        }.start()
    }

    private fun confirmPublish(e: Episode, show: SpreakerClient.Show) {
        val d = DialogPodcastPublishBinding.inflate(layoutInflater)
        // Con el nombre de serie («Episodio del…») se deja vacío para que le ponga uno de verdad.
        val isDefault = e.title == PodcastStore.defaultTitle(e.createdAt)
        d.inputPublishTitle.setText(if (isDefault) "" else e.title)
        d.inputPublishDescription.setText(e.description)
        d.txtPublishShow.text = show.title
        d.txtPublishVisibility.text = "Pública: cualquiera podrá escucharlo"
        d.txtPublishWait.text = if (SpreakerClient.spotifyUrl(this) == null)
            "La primera vez, hasta 2 días: Spotify revisa tu programa. Después, unas horas."
        else "Unas horas hasta que aparezca en Spotify"
        val dlg = dialog(d.root)
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        d.btnPublishCancel.setOnClickListener { dlg.dismiss() }
        d.btnPublishOk.setOnClickListener {
            val title = d.inputPublishTitle.text.toString().trim()
            if (title.isEmpty()) {
                d.inputPublishTitle.error = "Ponle un nombre al episodio"
                d.inputPublishTitle.requestFocus()
                return@setOnClickListener
            }
            dlg.dismiss()
            PodcastStore.update(this, e.copy(title = title, description = d.inputPublishDescription.text.toString().trim()))
            PodcastPublishService.start(this, e.id)
            refresh()
            Toast.makeText(this, "Publicando… puedes salir de la app", Toast.LENGTH_SHORT).show()
        }
        dlg.show()
    }

    /** La primera vez: preparar la cuenta de Spreaker y conectarla. */
    private fun showSpreakerSetup() {
        val d = DialogSpreakerSetupBinding.inflate(layoutInflater)
        d.txtSetupStep1.text = highlight("Toca <b>Crear cuenta</b> y regístrate gratis en Spreaker.")
        d.txtSetupStep2.text = highlight("Crea tu <b>programa</b>. Rellena nombre, <b>portada</b>, descripción, " +
            "<b>categoría</b> e <b>idioma</b>: Spotify los pide todos.")
        d.txtSetupStep3.text = highlight("En el programa, busca la <b>distribución</b> (en inglés, <i>Distribution</i>) " +
            "y activa <b>Spotify</b>. Guarda el enlace que te dé: te servirá luego.")
        d.txtSetupStep4.text = highlight("Vuelve aquí, toca <b>Conectar</b>, entra con tu cuenta de Spreaker y " +
            "pulsa <b>permitir</b>. Si QuickStream no se abre solo, toca «Volver a QuickStream».")
        val dlg = dialog(d.root)
        d.btnSetupSignup.setOnClickListener { openUrl(SpreakerClient.SIGNUP_URL) }
        d.btnSetupConnect.setOnClickListener {
            dlg.dismiss()
            openUrl(SpreakerClient.loginUri(this).toString())
        }
        dlg.show()
    }

    /** Vuelta del navegador tras dar (o no) permiso en Spreaker. */
    private fun handleSpreakerReturn(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "quickstream" || uri.host != "spreaker") return
        setIntent(Intent(this, PodcastActivity::class.java)) // que no se repita al girar la pantalla
        lifecycleScope.launch {
            // Cambiar el código por los tokens es una llamada de red.
            val error = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                SpreakerClient.handleReturn(this@PodcastActivity, uri)
            }
            if (error != null) {
                confirm("No se ha conectado", error, "Reintentar", cancel = "Cerrar") { showSpreakerSetup() }
                return@launch
            }
            Toast.makeText(this@PodcastActivity, "Cuenta de Spreaker conectada", Toast.LENGTH_SHORT).show()
            chooseShow()
        }
    }

    /** Elige el programa donde publicar: si solo hay uno, ese. */
    private fun chooseShow() {
        paintSpreaker()
        Thread {
            val result = runCatching { SpreakerClient.shows(this) }
            main.post {
                if (isFinishing || isDestroyed) return@post
                val shows = result.getOrElse { x ->
                    if (x is SpreakerClient.AuthException) {
                        paintSpreaker()
                        confirm("Hay que volver a conectar", "Spreaker ya no acepta el permiso de QuickStream.",
                            "Conectar", cancel = "Ahora no") { showSpreakerSetup() }
                    } else toast("No se pudo hablar con Spreaker. Revisa la conexión a internet.")
                    return@post
                }
                when (shows.size) {
                    0 -> confirm(
                        "Falta tu programa",
                        "Tu cuenta de Spreaker ya está conectada, pero aún no tiene ningún programa. Créalo en " +
                            "Spreaker (nombre, portada y descripción), activa Spotify en su distribución y " +
                            "vuelve a tocar «Publicar en Spotify».",
                        "Abrir Spreaker", cancel = "Más tarde", alignStart = true
                    ) { openUrl(SpreakerClient.HOME_URL) }
                    1 -> showChosen(shows[0])
                    else -> AlertDialog.Builder(this)
                        .setTitle("¿En qué programa publicas?")
                        .setItems(shows.map { it.title }.toTypedArray()) { _, i -> showChosen(shows[i]) }
                        .show()
                }
            }
        }.start()
    }

    private fun showChosen(show: SpreakerClient.Show) {
        SpreakerClient.setShow(this, show)
        paintSpreaker()
        val pending = publishAfterConnect?.let { PodcastStore.load(this, it) }
        publishAfterConnect = null
        if (pending != null && !pending.published) confirmPublish(pending, show)
    }

    /** Tarjeta de abajo: dónde se publica, el enlace de Spotify y cómo desconectarlo. */
    private fun paintSpreaker() {
        val card = binding.spreakerCard
        if (!SpreakerClient.isConnected(this)) { card.visibility = View.GONE; return }
        card.visibility = View.VISIBLE
        val show = SpreakerClient.show(this)
        binding.txtSpreakerShow.text = show?.title ?: "Cuenta conectada"
        val spotify = SpreakerClient.spotifyUrl(this)
        val b = binding.btnSpreakerSpotify
        b.visibility = if (show == null) View.GONE else View.VISIBLE
        if (spotify != null) {
            binding.txtSpreakerSpotify.visibility = View.GONE
            b.text = "Abrir en Spotify"
            b.setIconResource(R.drawable.ic_open)
            b.setOnClickListener { openUrl(spotify) }
            b.setOnLongClickListener { showSpotifyLink(); true }
        } else {
            binding.txtSpreakerSpotify.visibility = if (show == null) View.GONE else View.VISIBLE
            binding.txtSpreakerSpotify.text = "La primera vez, Spotify tarda hasta 2 días en revisar tu programa. " +
                "Cuando lo tenga, guarda aquí su enlace para abrirlo desde la app."
            b.text = "Añadir enlace de Spotify"
            b.setIconResource(R.drawable.ic_edit)
            b.setOnClickListener { showSpotifyLink() }
            b.setOnLongClickListener(null)
        }
        binding.btnSpreakerDisconnect.setOnClickListener {
            confirm(
                "¿Desconectar Spreaker?", "", "Desconectar", danger = true,
                points = listOf(
                    "Lo que ya has publicado <b>sigue en Spotify</b>.",
                    "QuickStream <b>deja de publicar</b> en tu programa.",
                    "Para volver a publicar, toca <b>Publicar en Spotify</b> y conecta otra vez."
                )
            ) {
                SpreakerClient.disconnect(this)
                paintSpreaker()
            }
        }
    }

    /** Guardar el enlace del programa en Spotify (Spreaker no lo da por su API). */
    private fun showSpotifyLink() {
        val d = DialogSpotifyLinkBinding.inflate(layoutInflater)
        addPoints(d.spotifyLinkPoints, listOf(
            "En Spreaker, abre tu programa y entra en su <b>distribución</b>.",
            "Junto a <b>Spotify</b>, copia el enlace del programa (empieza por <b>open.spotify.com</b>).",
            "Pégalo aquí debajo y toca <b>Guardar</b>."
        ))
        SpreakerClient.spotifyUrl(this)?.let { d.inputSpotifyLink.setText(it) } ?: run {
            // Si ya lo tiene copiado, se pega solo.
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
            if (clip != null && SpreakerClient.looksLikeSpotifyShow(clip)) d.inputSpotifyLink.setText(clip.trim())
        }
        val dlg = dialog(d.root)
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        d.btnSpotifyLinkCancel.setOnClickListener { dlg.dismiss() }
        d.btnSpotifyLinkSave.setOnClickListener {
            if (SpreakerClient.setSpotifyUrl(this, d.inputSpotifyLink.text.toString())) {
                dlg.dismiss()
                paintSpreaker()
                Toast.makeText(this, "Enlace de Spotify guardado", Toast.LENGTH_SHORT).show()
            } else {
                d.inputSpotifyLink.error = "Tiene que ser un enlace de open.spotify.com/show/…"
            }
        }
        dlg.show()
    }

    /** El botón de publicar de cada episodio: normal, subiendo o ya publicado. */
    private fun paintPublish(row: ItemEpisodeBinding, e: Episode) {
        val b = row.btnEpisodeSpotify
        val progress = PodcastPublishService.uploading.value[e.id]
        when {
            progress != null -> {
                b.text = "Publicando… ${(progress * 100).toInt()} %"
                b.isEnabled = false
            }
            e.published -> {
                b.text = "Publicado"
                b.isEnabled = true
                b.backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.surface_alt))
                b.setTextColor(getColor(R.color.accent_light))
                b.iconTint = android.content.res.ColorStateList.valueOf(getColor(R.color.accent_light))
            }
            else -> {
                b.text = "Publicar en Spotify"
                b.isEnabled = true
            }
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (x: android.content.ActivityNotFoundException) {
            toast("No hay ningún navegador para abrir Spreaker")
        }
    }

    /** Las palabras entre <b> van en negrita y en lila, como los enlaces de la app. */
    private fun highlight(html: String): CharSequence {
        val sp = android.text.SpannableStringBuilder(
            androidx.core.text.HtmlCompat.fromHtml(html, androidx.core.text.HtmlCompat.FROM_HTML_MODE_COMPACT)
        )
        val lilac = getColor(R.color.accent_light)
        sp.getSpans(0, sp.length, android.text.style.StyleSpan::class.java).forEach { s ->
            sp.setSpan(android.text.style.ForegroundColorSpan(lilac), sp.getSpanStart(s), sp.getSpanEnd(s),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sp
    }

    private fun shareFile(e: Episode) {
        val send = Intent(Intent.ACTION_SEND).setType("audio/mp4")
            .putExtra(Intent.EXTRA_STREAM, fileUri(e))
            .putExtra(Intent.EXTRA_SUBJECT, e.title)
            .putExtra(Intent.EXTRA_TEXT, e.description.ifBlank { e.title })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Compartir episodio"))
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
