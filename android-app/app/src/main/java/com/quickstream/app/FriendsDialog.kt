package com.quickstream.app

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Ventanas de amigos, con el aspecto de la app: la de gestionar (tu nombre, tu código,
 * compartir tu enlace, añadir por código y tu lista) y la de llamar desde el directo.
 */
object FriendsDialog {

    private fun AppCompatActivity.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun AppCompatActivity.dialogFor(content: View): AlertDialog =
        AlertDialog.Builder(this).setView(content).create().apply {
            window?.setBackgroundDrawable(InsetDrawable(ColorDrawable(Color.TRANSPARENT), dp(20)))
        }

    private fun AppCompatActivity.panel(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_dialog)
        setPadding(dp(22), dp(22), dp(22), dp(22))
    }

    private fun AppCompatActivity.title(text: String) = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
        textSize = 22f
        setTextColor(ContextCompat.getColor(this@title, R.color.text_primary))
    }

    private fun AppCompatActivity.note(text: String, size: Float = 14f) = TextView(this).apply {
        this.text = text
        textSize = size
        setLineSpacing(dp(3).toFloat(), 1f)
        setTextColor(ContextCompat.getColor(this@note, R.color.text_secondary))
    }

    private fun AppCompatActivity.button(text: String, on: Boolean = false, click: () -> Unit) =
        MaterialButton(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 15f
            insetTop = 0; insetBottom = 0
            cornerRadius = dp(26)
            backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this@button, if (on) R.color.state_on else R.color.state_off)
            )
            setTextColor(ContextCompat.getColor(this@button, if (on) R.color.state_on_text else R.color.state_off_text))
            setOnClickListener { click() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(10) }
        }

    private fun AppCompatActivity.shareMyLink(serverUrl: String) {
        if (Friends.myName.isEmpty()) {
            Toast.makeText(this, "Pon antes tu nombre, para que sepan quién eres", Toast.LENGTH_LONG).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT,
                "👋 Añádeme como amigo en QuickStream para llamarnos y salir juntos en directo: ${Friends.myLink(serverUrl)}")
        }
        startActivity(Intent.createChooser(send, "Compartir mi enlace de amigo"))
    }

    /** Iconos pequeños de cada fila (mensajes, silenciar, quitar). */
    private fun AppCompatActivity.rowIcon(text: String, desc: String, click: () -> Unit) = TextView(this).apply {
        this.text = text
        contentDescription = desc
        // En dp: con la letra del móvil en grande, los botones no le quitan sitio al nombre.
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15f)
        gravity = Gravity.CENTER
        minHeight = dp(44)
        minWidth = dp(30)
        maxLines = 1
        setTextColor(ContextCompat.getColor(this@rowIcon, R.color.text_secondary))
        setPadding(dp(4), 0, dp(4), 0)
        setOnClickListener { click() }
    }

    /**
     * El nombre de una fila: ocupa lo que dejan los botones y la letra se achica hasta que
     * cabe, en dos líneas si tiene varias palabras. [mark] va delante (🟢, ⚪).
     */
    private fun AppCompatActivity.rowName(name: String, mark: String = "") = TextView(this).apply {
        text = if (mark.isEmpty()) name else "$mark\u00A0$name"
        maxLines = if (name.trim().contains(' ')) 2 else 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        setTextColor(ContextCompat.getColor(this@rowName, R.color.text_primary))
        androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
            this, 10, 16, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
    }

    /**
     * Lista de amigos, conectados primero. Tocar la fila: [onTap] (llamar). Con
     * [manage], cada fila lleva 💬 mensajes, 🔔/🔕 silenciar y ✕ quitar.
     */
    private fun AppCompatActivity.friendRows(list: LinearLayout, onTap: ((Friend) -> Unit)?, manage: Boolean) {
        list.removeAllViews()
        val online = Friends.online.value
        val unread = Friends.unread.value
        val all = Friends.friends.value.sortedWith(compareBy({ it.id !in online }, { it.name.lowercase() }))
        if (all.isEmpty()) {
            list.addView(note("Aún no tienes amigos en QuickStream. Comparte tu enlace o tu QR para que te añadan, o añade el código de alguien."))
            return
        }
        for (f in all) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_chat_hide)
                setPadding(dp(10), dp(2), dp(4), dp(2))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(8) }
            }
            val on = f.id in online
            // Con los botones a la vista, 🔕 ya sale en el suyo.
            row.addView(rowName(f.name + (if (f.muted && !manage) " 🔕" else ""), if (on) "🟢" else "⚪"))
            if (onTap != null) {
                row.addView(TextView(this).apply {
                    text = "📞"
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15f)
                    setPadding(dp(6), 0, dp(4), 0)
                })
                row.setOnClickListener { onTap(f) }
                row.setOnLongClickListener { showStats(this, f.id, f.name); true }
                row.contentDescription = "Llamar a ${f.name}"
            }
            if (manage) {
                val n = unread[f.id] ?: 0
                row.addView(rowIcon(if (n > 0) "💬$n" else "💬", "Mensajes con ${f.name}") { showChat(this, f) })
                row.addView(rowIcon(if (f.muted) "🔕" else "🔔",
                    if (f.muted) "Dejar de silenciar a ${f.name}" else "Silenciar a ${f.name}") {
                    Friends.setMuted(f.id, !f.muted)
                    Toast.makeText(this, if (f.muted) "${f.name} ya puede llamarte"
                        else "${f.name} silenciado: sus llamadas no te sonarán", Toast.LENGTH_SHORT).show()
                })
                row.addView(rowIcon("✕", "Quitar a ${f.name}") {
                    confirm(this, "¿Quitar a ${f.name}?", "Desaparecerá de tu lista y tú de la suya: no podréis llamaros ni escribiros, y se borran vuestros mensajes en los dos móviles.", "Quitar") {
                        Friends.remove(f.id)
                    }
                })
            }
            list.addView(row)
        }
    }

    fun notificationsOn(context: android.content.Context) =
        androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** Quienes te han añadido y esperan respuesta. Tocar el nombre: sus estadísticas. */
    private fun AppCompatActivity.requestRows(list: LinearLayout) {
        list.removeAllViews()
        val all = Friends.requests.value
        if (all.isEmpty()) return
        list.addView(note(if (all.size == 1) "👋 Te ha añadido:" else "👋 Te han añadido ${all.size}:").apply { setPadding(0, dp(10), 0, 0) })
        for (r in all) {
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_chat_hide)
                setPadding(dp(10), dp(2), dp(4), dp(2))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(8) }
            }
            row.addView(rowName(r.name))
            row.setOnClickListener { showStats(this, r.id, r.name) }
            row.addView(rowIcon("Aceptar", "Aceptar a ${r.name}") {
                Friends.answerRequest(r, accept = true)
                Toast.makeText(this, "${r.name} y tú ya sois amigos", Toast.LENGTH_SHORT).show()
            }.apply { setTextColor(ContextCompat.getColor(this@requestRows, R.color.state_on)); typeface = Typeface.DEFAULT_BOLD; setPadding(dp(8), 0, dp(8), 0) })
            row.addView(rowIcon("Rechazar", "Rechazar a ${r.name}") { Friends.answerRequest(r, accept = false) }
                .apply { setPadding(dp(8), 0, dp(8), 0) })
            list.addView(row)
        }
    }

    /** Quién hay en la llamada, con su volumen y con ✕ en los que puedes expulsar. No pinta nada si estás solo. */
    private fun AppCompatActivity.peopleRows(root: LinearLayout, onExpel: (GuestTile) -> Unit) {
        val people = GuestCall.state.value.tiles.filter { !it.isLocal }
        if (people.isEmpty()) return
        root.addView(note("En la llamada").apply { setPadding(0, dp(12), 0, 0) })
        val bars = mutableListOf<VolumeBar>()
        root.addView(TogetherButton(this) { bars.forEach { it.sync() } }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { topMargin = dp(8) }
        })
        for (t in people) {
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_chat_hide)
                setPadding(dp(10), dp(2), dp(4), dp(2))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(8) }
            }
            row.addView(rowName(t.name))
            if (BuildConfig.PLAY) row.addView(rowIcon("🚩", "Denunciar o bloquear a ${t.name}") {
                showReport(this, CallPeople.ids.value[t.identity].orEmpty(), AddFriendButton.plainName(t.name), "", null)
            })
            if (CallTree.canExpel(GuestCall.myIdentity, t)) {
                row.addView(rowIcon("✕ Expulsar", "Expulsar a ${t.name}") { confirmExpel(this, t) { onExpel(t) } }.apply {
                    setTextColor(ContextCompat.getColor(this@peopleRows, R.color.off_red))
                })
            }
            root.addView(row)
            root.addView(VolumeBar(this, t.identity, t.name).also { bars += it })
        }
    }

    /** Antes de expulsar, dice exactamente quiénes van a salir. */
    fun confirmExpel(activity: AppCompatActivity, target: GuestTile, action: () -> Unit) {
        val out = CallTree.affected(GuestCall.state.value.tiles, GuestCall.myIdentity, target)
        val others = out.filter { it.identity != target.identity }.map { it.name }
        confirm(activity, "¿Expulsar a ${target.name}?",
            (if (others.isEmpty()) "Saldrá de la llamada."
             else "Saldrá de la llamada y, con él o ella, quien le invitó y quienes entraron por ellos: ${others.joinToString(", ")}.") +
                " Quedará apuntado en su perfil y tendrá que disculparse para unirse a otra.",
            "Expulsar", action)
    }

    /** Los números de un perfil, el tuyo o el de otra persona. */
    private fun AppCompatActivity.statRows(root: LinearLayout, s: PublicStats, mine: Boolean) {
        fun section(name: String, rows: List<Pair<String, String>>) {
            root.addView(note(name).apply { setPadding(0, dp(16), 0, dp(2)) })
            for ((label, value) in rows) {
                val row = LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_chat_hide)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { topMargin = dp(6) }
                }
                row.addView(TextView(this).apply {
                    text = label
                    textSize = 15f
                    setTextColor(ContextCompat.getColor(this@statRows, R.color.text_primary))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(this).apply {
                    text = value
                    textSize = 20f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(ContextCompat.getColor(this@statRows, R.color.state_on))
                })
                root.addView(row)
            }
        }
        section(if (mine) "👁 Espectadores de tus directos" else "👁 Espectadores de sus directos", listOf(
            "Máximo a la vez" to "${s.maxViewers}",
            "Acumulados" to "${s.totalViewers}",
            "De media" to String.format(java.util.Locale("es", "ES"), "%.1f", s.averageViewers),
        ))
        section("📞 Llamadas", listOf(
            "Realizadas" to "${s.callsMade}",
            (if (mine) "A las que te has unido" else "A las que se ha unido") to "${s.callsJoined}",
        ))
        section("🚫 Expulsiones", listOf("🙏 Directas" to "${s.direct}", "🔗 Por proximidad" to "${s.proxy}"))
    }

    /** El perfil de otra persona: sus estadísticas son públicas. */
    fun showStats(activity: AppCompatActivity, id: String, name: String) = with(activity) {
        val root = panel()
        root.addView(title("👤 $name"))
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val status = note("Cargando sus estadísticas…").apply { gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(4)) }
        root.addView(box)
        root.addView(status)
        val dialog = dialogFor(ScrollView(this).apply { addView(root) })
        val code = Friends.safetyCode(id)
        if (code.isNotEmpty()) root.addView(button("🔒 Código de seguridad") {
            confirm(this, "🔒 Código de seguridad", "$code\n\nVuestros mensajes, fotos y audios van cifrados de extremo a extremo. Para comprobarlo, mira con $name si en su móvil sale el mismo código: está en tu perfil, dentro de su lista de amigos.", "Entendido") { }
        })
        if (BuildConfig.PLAY && id != Friends.myId) root.addView(button("🚩 Denunciar o bloquear") {
            dialog.dismiss()
            showReport(this, id, name, "", null)
        })
        root.addView(button("Cerrar") { dialog.dismiss() })
        val job = lifecycleScope.launch {
            val s = Friends.publicStats(id)
            if (s == null) {
                status.text = "Aún no hay estadísticas suyas. Aparecerán cuando abra QuickStream (versión 1.47 o posterior)."
                return@launch
            }
            statRows(box, s, mine = false)
            status.text = "Actualizadas el " + java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale("es", "ES")).format(java.util.Date(s.at))
        }
        dialog.setOnDismissListener { job.cancel() }
        dialog.show()
    }

    /** Tu perfil: espectadores, llamadas y expulsiones. */
    fun showProfile(activity: AppCompatActivity) = with(activity) {
        Profile.refresh()
        val s = Profile.stats.value
        val root = panel()
        root.addView(title("👤 ${Friends.myName.ifEmpty { "Mi perfil" }}"))
        codeRows(root)
        statRows(root, PublicStats.of(s), mine = true)
        val es = java.util.Locale("es", "ES")
        if (s.expulsions.any { !it.cleared }) {
            root.addView(note("Llevas ${s.cleanCalls} de ${ProfileStats.CLEAN_CALLS} llamadas sin expulsiones. Hasta entonces entras con ${s.icon} junto a tu nombre.", 13f).apply {
                setPadding(dp(14), dp(6), 0, 0)
            })
        }
        val fmt = java.text.SimpleDateFormat("d MMM yyyy, HH:mm", es)
        for (e in s.expulsions.takeLast(10).reversed()) {
            val why = if (e.proxy) "🔗 por proximidad, con ${e.who}" else "🙏 te expulsaron"
            root.addView(note("${fmt.format(java.util.Date(e.at))}: $why" + (if (e.sorry) " · disculpado" else ""), 13f).apply {
                setPadding(dp(14), dp(6), 0, 0)
            })
        }
        root.addView(note("Estos números son públicos: los ve cualquiera que tenga tu código o tu enlace de amigo. Cuándo y con quién fue cada expulsión solo lo ves tú.", 12f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        })
        val dialog = dialogFor(ScrollView(this).apply { addView(root) })
        root.addView(button("Cerrar") { dialog.dismiss() })
        dialog.show()
    }

    /** Conversación con un amigo: los mensajes le llegan aunque no esté conectado. */
    fun showChat(activity: AppCompatActivity, friend: Friend) =
        activity.startActivity(FriendChatActivity.intent(activity, friend.id))

    /**
     * Ventana «Amigos»: tu nombre, tu QR y código, compartir, añadir y la lista. Tocar
     * a un amigo lo llama ([onCall]: lo decide la pantalla según estés emitiendo,
     * grabando un podcast o sin nada en marcha).
     */
    fun showManage(activity: AppCompatActivity, serverUrl: String, onCall: ((Friend) -> Unit)? = null) = with(activity) {
        val root = panel()
        root.addView(title("👥 Amigos"))
        root.addView(note("Toca a un amigo para llamarle: saldrá contigo en el directo (o hablará en tu podcast, si estás grabando). Le suena aunque tenga la app cerrada. Mantén pulsado su nombre para ver sus estadísticas. 💬 para escribirle, 🔕 para que no te suenen sus llamadas.").apply {
            setPadding(0, dp(10), 0, dp(6))
        })
        if (PodcastCall.active.value) peopleRows(root) { t -> PodcastCall.expel(t.identity) }
        if (!notificationsOn(this)) {
            root.addView(note("🔕 Las notificaciones de QuickStream están apagadas: con la app cerrada no te enterarás de peticiones, mensajes ni llamadas.").apply {
                setPadding(0, dp(6), 0, 0)
            })
            root.addView(button("Activar notificaciones", on = true) {
                startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
            })
        }
        val asking = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(asking)
        val nameInput = EditText(this).apply {
            hint = "Tu nombre (lo verán tus amigos)"
            setText(Friends.myName)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setTextColor(ContextCompat.getColor(this@with, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@with, R.color.text_secondary))
            maxLines = 1
        }
        root.addView(nameInput)
        // QR de tu enlace de amigo, para añadiros en persona: se escanea con la cámara.
        val qr = android.widget.ImageView(this).apply {
            setBackgroundResource(R.drawable.bg_qr)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = "Código QR de tu enlace de amigo"
            layoutParams = LinearLayout.LayoutParams(dp(190), dp(190)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(12)
            }
        }
        root.addView(qr)
        root.addView(note("Escanéalo con la cámara de su móvil para añadirte.", 13f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        })
        var qrJob: kotlinx.coroutines.Job? = null
        fun refreshQr(delayMs: Long) {
            qrJob?.cancel()
            qrJob = lifecycleScope.launch {
                kotlinx.coroutines.delay(delayMs)
                Friends.myName = nameInput.text.toString()
                QrUtils.qrBitmap(Friends.myLink(serverUrl), 400, com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M)?.let { qr.setImageBitmap(it) }
            }
        }
        refreshQr(0)
        // Al cambiar tu nombre, el QR lo incluye (se rehace al dejar de escribir).
        nameInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { refreshQr(900) }
        })
        root.addView(button("📤 Compartir mi enlace de amigo", on = true) {
            Friends.myName = nameInput.text.toString()
            shareMyLink(serverUrl)
        })
        codeRows(root)
        root.addView(button("➕ Añadir por código") { askCode(activity) })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
        root.addView(list)
        // Toda la ventana se desplaza: con el QR y muchos amigos no cabe en un móvil pequeño.
        val dialog = dialogFor(ScrollView(this).apply { addView(root) })
        root.addView(button("Cerrar") { dialog.dismiss() })
        val job = lifecycleScope.launch {
            combine(Friends.friends, Friends.online, Friends.unread, Friends.requests) { _, _, _, _ -> }.collect {
                requestRows(asking)
                friendRows(list, onTap = onCall?.let { call -> { f: Friend -> dialog.dismiss(); call(f) } }, manage = true)
            }
        }
        dialog.setOnDismissListener {
            job.cancel()
            qrJob?.cancel()
            Friends.myName = nameInput.text.toString()
        }
        Friends.requestPresence()
        dialog.show()
    }

    /** Ventana de llamar desde el directo: tus amigos, o un enlace para cualquiera. */
    fun showCall(activity: AppCompatActivity, serverUrl: String) = with(activity) {
        val root = panel()
        root.addView(title("📞 ¿A quién llamas?"))
        val info = note("").apply { setPadding(0, dp(10), 0, 0) }
        // Cómo es la llamada: en el directo (la ven todos) o privada (solo vosotros).
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pub = button("📡 En el directo") {}
        val priv = button("🔒 Privada") {}
        fun renderMode() {
            val p = BroadcastEngine.stateFlow.value.privateCall
            for ((b, on) in listOf(pub to !p, priv to p)) {
                b.backgroundTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(this@with, if (on) R.color.state_on else R.color.state_off))
                b.setTextColor(ContextCompat.getColor(this@with, if (on) R.color.state_on_text else R.color.state_off_text))
            }
            info.text = if (p) "Llamada privada: quien mira tu directo deja de verte y oírte (se le avisa) hasta que la hagas pública. Tus invitados lo sabrán."
                else "Le sonará como una llamada. Si acepta, saldrá contigo en el directo: lo verán todos, también en la web."
        }
        pub.setOnClickListener { BroadcastEngine.setPrivateCall(false); renderMode() }
        priv.setOnClickListener { BroadcastEngine.setPrivateCall(true); renderMode() }
        for ((i, b) in listOf(pub, priv).withIndex()) {
            b.textSize = 13f
            b.layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                topMargin = dp(12)
                if (i == 1) marginStart = dp(8)
            }
            modeRow.addView(b)
        }
        root.addView(modeRow)
        root.addView(info)
        renderMode()
        peopleRows(root) { t -> BroadcastEngine.expelGuest(t.identity) }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, 0) }
        root.addView(list)
        // Toda la ventana se desplaza: con gente en la llamada y muchos amigos no cabe.
        val dialog = dialogFor(ScrollView(this).apply { addView(root) })
        root.addView(button("🔗 Compartir un enlace de invitación") {
            dialog.dismiss()
            Toast.makeText(this, "Preparando la invitación…", Toast.LENGTH_SHORT).show()
            BroadcastEngine.inviteGuest()
        })
        root.addView(button("👥 Amigos…") {
            dialog.dismiss()
            showManage(activity, serverUrl)
        })
        val job = lifecycleScope.launch {
            Friends.friends.combine(Friends.online) { _, _ -> }.collect {
                friendRows(list, onTap = { f ->
                    dialog.dismiss()
                    if (Friends.myName.isEmpty()) {
                        Toast.makeText(this@with, "Consejo: pon tu nombre en 👥 Amigos para que sepan quién llama", Toast.LENGTH_LONG).show()
                    }
                    Toast.makeText(this@with, "Llamando a ${f.name}…", Toast.LENGTH_SHORT).show()
                    BroadcastEngine.callFriend(f)
                }, manage = false)
            }
        }
        dialog.setOnDismissListener { job.cancel() }
        Friends.requestPresence()
        dialog.show()
    }

    /**
     * Invitar estando invitado: tus amigos (les suena como una llamada) y, si [onLink]
     * no es null, un enlace para cualquiera.
     */
    fun showGuestInvite(activity: AppCompatActivity, onCall: (Friend) -> Unit, onExpel: (GuestTile) -> Unit, onLink: (() -> Unit)?) = with(activity) {
        val root = panel()
        root.addView(title("📞 Invitar a la llamada"))
        root.addView(note("Llama a tus amigos: si aceptan, entran con todos vosotros y también podrán invitar a los suyos.").apply {
            setPadding(0, dp(10), 0, 0)
        })
        peopleRows(root, onExpel)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, 0) }
        root.addView(list)
        val dialog = dialogFor(ScrollView(this).apply { addView(root) })
        if (onLink != null) root.addView(button("🔗 Compartir un enlace de invitación") { dialog.dismiss(); onLink() })
        root.addView(button("Cerrar") { dialog.dismiss() })
        val job = lifecycleScope.launch {
            Friends.friends.combine(Friends.online) { _, _ -> }.collect {
                friendRows(list, onTap = { f -> dialog.dismiss(); onCall(f) }, manage = false)
            }
        }
        dialog.setOnDismissListener { job.cancel() }
        Friends.requestPresence()
        dialog.show()
    }

    /**
     * Petición de amistad, a pantalla completa. Solo sale una vez: si se deja para luego, se
     * queda en 👥 Amigos, con una burbuja en el botón. [onDone] se llama al cerrarse.
     */
    fun showRequest(activity: AppCompatActivity, request: FriendRequest, onDone: () -> Unit) = with(activity) {
        val root = panel().apply {
            setBackgroundColor(ContextCompat.getColor(this@with, R.color.bg))
            gravity = Gravity.CENTER
        }
        root.addView(TextView(this).apply { text = "👋"; textSize = 84f; gravity = Gravity.CENTER })
        root.addView(title(request.name).apply { textSize = 36f; setPadding(0, dp(12), 0, 0) })
        root.addView(note("quiere ser tu amigo en QuickStream", 20f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(18))
        })
        root.addView(note("Si aceptas, os podréis llamar y escribir. Si no sabes quién es, rechaza: no se le avisará.").apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(18))
        })
        root.addView(button("👤 Ver sus estadísticas") { showStats(this, request.id, request.name) })
        val dialog = android.app.Dialog(this, android.R.style.Theme_Material_NoActionBar)
        fun answer(accept: Boolean) {
            Friends.answerRequest(request, accept)
            if (accept) Toast.makeText(this, "${request.name} y tú ya sois amigos: os podéis llamar", Toast.LENGTH_LONG).show()
            dialog.dismiss()
        }
        for ((text, accept) in listOf("Aceptar" to true, "Rechazar" to false)) {
            root.addView(button(text, on = accept) { answer(accept) }.apply {
                textSize = 20f
                cornerRadius = dp(34)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(68)).apply { topMargin = dp(14) }
            })
        }
        fun later() { Friends.postponeRequest(request); dialog.dismiss() }
        root.addView(button("Decidir luego") { later() })
        dialog.setContentView(ScrollView(this).apply { isFillViewport = true; addView(root) })
        dialog.setOnCancelListener { later() } // atrás
        // Si la pantalla se destruye sin contestar, se cierra; saldrá al volver.
        val job = lifecycleScope.launch {
            try { kotlinx.coroutines.awaitCancellation() } finally { if (dialog.isShowing) dialog.dismiss() }
        }
        dialog.setOnDismissListener { job.cancel(); onDone() }
        dialog.show()
    }

    /** Para que sepan quién les añade: pide tu nombre si aún no lo has puesto. */
    private fun AppCompatActivity.myNameInput(root: LinearLayout): EditText? {
        if (Friends.myName.isNotEmpty()) return null
        return EditText(this).apply {
            hint = "Tu nombre (para que sepa quién eres)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setTextColor(ContextCompat.getColor(this@myNameInput, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@myNameInput, R.color.text_secondary))
            maxLines = 1
            root.addView(this)
        }
    }

    /** Guarda tu nombre si se pidió. Devuelve false (y avisa) si sigue vacío. */
    private fun AppCompatActivity.saveMyName(input: EditText?): Boolean {
        if (input == null) return true
        Friends.myName = input.text.toString()
        if (Friends.myName.isNotEmpty()) return true
        Toast.makeText(this, "Pon tu nombre, para que sepa quién eres", Toast.LENGTH_SHORT).show()
        return false
    }

    /** Llega un enlace de amigo (quickstream://amigo?id=…&n=…): se pregunta antes de añadir. */
    fun confirmAdd(activity: AppCompatActivity, id: String, name: String) = with(activity) {
        val clean = id.trim().lowercase()
        when {
            !Friends.isValidId(clean) -> Toast.makeText(this, "Ese enlace de amigo no es válido", Toast.LENGTH_LONG).show()
            clean == Friends.myId -> Toast.makeText(this, "Es tu propio enlace de amigo 🙂", Toast.LENGTH_LONG).show()
            Friends.nameOf(clean) != null -> Toast.makeText(this, "${Friends.nameOf(clean)} ya está en tus amigos", Toast.LENGTH_LONG).show()
            else -> {
                val root = panel()
                root.addView(title("👋 Nuevo amigo"))
                root.addView(note("¿Añadir a ${name.ifEmpty { "esta persona" }} a tus amigos? Le llegará una petición y, cuando la acepte, os podréis llamar los dos. Puedes cambiarle el nombre:").apply {
                    setPadding(0, dp(10), 0, dp(4))
                })
                val input = EditText(this).apply {
                    setText(name)
                    hint = "Nombre"
                    setTextColor(ContextCompat.getColor(this@with, R.color.text_primary))
                    setHintTextColor(ContextCompat.getColor(this@with, R.color.text_secondary))
                    maxLines = 1
                }
                root.addView(input)
                val me = myNameInput(root)
                val dialog = dialogFor(root)
                root.addView(button("Añadir", on = true) {
                    if (!saveMyName(me)) return@button
                    if (Friends.add(clean, input.text.toString())) {
                        Toast.makeText(this, "Añadido. Le hemos mandado una petición de amistad.", Toast.LENGTH_LONG).show()
                    }
                    dialog.dismiss()
                })
                root.addView(button("Ahora no") { dialog.dismiss() })
                dialog.show()
            }
        }
    }

    /** Tu código de amigo y el botón para construirlo. */
    private fun AppCompatActivity.codeRows(root: LinearLayout) {
        val text = note("", 15f).apply {
            setTextIsSelectable(true)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(text)
        val build = button("🛠️ Construir mi código") { showCodeBuilder(this) }
        root.addView(build)
        val job = lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(Friends.myCode, Friends.codeLost, Friends.nameTaken) { c, lost, taken -> Triple(c, lost, taken) }.collect { (c, lost, taken) ->
                text.text = when {
                    c != null -> "Tu código de amigo:\n$c\n(${c.number} / ${c.name})" +
                        (if (taken.isEmpty()) "" else "\n\n⚠️ El nombre «$taken» ya está cogido con esta combinación: sigues con el código de antes. Cambia algo para usar tu nombre nuevo.")
                    lost -> "Tu código ya lo tenía otra persona con tu mismo nombre. Construye otro."
                    else -> "Aún no tienes código de amigo. ¡Constrúyelo!"
                }
                build.text = if (c != null) "🛠️ Cambiar mi código" else "🛠️ Construir mi código"
            }
        }
        // La ventana se cierra antes que la pantalla: deja de escuchar con ella.
        text.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: android.view.View) {}
            override fun onViewDetachedFromWindow(v: android.view.View) { job.cancel() }
        })
    }

    /** Construye tu código: animal, mineral y número. El nombre es el tuyo. */
    private fun showCodeBuilder(activity: AppCompatActivity) = with(activity) {
        val root = panel()
        root.addView(title("🛠️ Tu código"))
        root.addView(note("Elige un animal, de qué mineral es y un número. Cada número tiene su nombre: original es 0, unificado 1, dual 2, trinizado 3… y casidiezado, 9.").apply {
            setPadding(0, dp(10), 0, 0)
        })
        val me = EditText(this).apply {
            hint = "Tu nombre"
            setText(Friends.myName)
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setTextColor(ContextCompat.getColor(this@with, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@with, R.color.text_secondary))
        }
        root.addView(me)
        val owner = FriendCode.isOwner(Friends.myId)
        val now = Friends.myCode.value
        var animal = now?.animal ?: if (owner) 0 else -1
        var mineral = now?.mineral ?: -1
        var digit = now?.digit ?: -1
        val result = note("", 17f).apply {
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@with, R.color.state_on))
            setPadding(0, dp(14), 0, dp(4))
        }
        val cap = { t: String -> t.replaceFirstChar { it.uppercase() } }
        lateinit var bAnimal: TextView
        lateinit var bMineral: TextView
        lateinit var bNumber: TextView
        fun render() {
            bAnimal.text = if (animal < 0) "🐾 Elige animal" else "🐾 $animal · ${cap(FriendCode.ANIMALS[animal])}"
            bMineral.text = if (mineral < 0) "💎 Elige mineral" else "💎 $mineral · ${cap(FriendCode.MINERALS[mineral - 1])}"
            bNumber.text = if (digit < 0) "🔢 Elige número" else "🔢 $digit · ${cap(FriendCode.NUMBERS[digit])}"
            result.text = if (animal < 0 || mineral < 0 || digit < 0) ""
                else FriendCode(animal, mineral, digit, FriendCode.cleanName(me.text.toString()).ifEmpty { "tu nombre" }).toString()
        }
        bAnimal = button("") {
            val first = if (owner) 0 else 1
            pick(this, "🐾 Animal", FriendCode.ANIMALS.drop(first).mapIndexed { i, w -> (i + first) to cap(w) }) { animal = it; render() }
        }
        bMineral = button("") {
            pick(this, "💎 Mineral", FriendCode.MINERALS.mapIndexed { i, w -> (i + 1) to cap(w) }) { mineral = it; render() }
        }
        bNumber = button("") {
            pick(this, "🔢 Número", FriendCode.NUMBERS.mapIndexed { i, w -> i to cap(w) }) { digit = it; render() }
        }
        root.addView(bAnimal)
        root.addView(bMineral)
        root.addView(bNumber)
        root.addView(button("🎲 Al azar") {
            animal = (1 until FriendCode.ANIMALS.size).random()
            mineral = (1..FriendCode.MINERALS.size).random()
            digit = (0..9).random()
            render()
        })
        root.addView(result)
        me.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { render() }
        })
        render()
        val dialog = dialogFor(ScrollView(this).apply { addView(root) })
        lateinit var save: TextView
        save = button("Guardar", on = true) {
            if (animal < 0 || mineral < 0 || digit < 0) {
                Toast.makeText(this, "Te falta elegir algo", Toast.LENGTH_SHORT).show()
                return@button
            }
            val c = FriendCode.of("$animal-$mineral-$digit", me.text.toString())
            if (c == null) { me.error = "Escribe tu nombre"; return@button }
            save.isEnabled = false
            lifecycleScope.launch {
                val error = Friends.claimCode(c)
                save.isEnabled = true
                if (error.isEmpty()) { Friends.myName = c.name; dialog.dismiss() }
                if (error == Friends.TAKEN) me.error = "Ya está cogido con esta combinación"
                Toast.makeText(this@with, error.ifEmpty { "¡Ese código ya es tuyo!" }, Toast.LENGTH_LONG).show()
            }
        }
        root.addView(save)
        root.addView(button("Cancelar") { dialog.dismiss() })
        dialog.show()
    }

    /** Lista numerada con buscador. */
    private fun pick(activity: AppCompatActivity, title: String, items: List<Pair<Int, String>>, onPick: (Int) -> Unit) = with(activity) {
        val root = panel()
        root.addView(title(title))
        val search = EditText(this).apply {
            hint = "Buscar"
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(ContextCompat.getColor(this@with, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@with, R.color.text_secondary))
        }
        if (items.size > 10) root.addView(search)
        var shown = items
        val adapter = object : android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1) {
            override fun getView(position: Int, convertView: android.view.View?, parent: ViewGroup) =
                super.getView(position, convertView, parent).also {
                    (it as TextView).setTextColor(ContextCompat.getColor(this@with, R.color.text_primary))
                }
        }
        fun fill(q: String) {
            shown = items.filter { (n, w) -> q.isEmpty() || "$n" == q || FriendCode.plain(w).contains(FriendCode.plain(q)) }
            adapter.clear()
            adapter.addAll(shown.map { (n, w) -> "$n · $w" })
        }
        fill("")
        val list = android.widget.ListView(this).apply {
            this.adapter = adapter
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300))
        }
        root.addView(list)
        val dialog = dialogFor(root)
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { fill(s.toString().trim()) }
        })
        list.setOnItemClickListener { _, _, i, _ -> dialog.dismiss(); onPick(shown[i].first) }
        root.addView(button("Cancelar") { dialog.dismiss() })
        dialog.show()
    }

    private fun askCode(activity: AppCompatActivity) = with(activity) {
        val root = panel()
        root.addView(title("➕ Añadir amigo"))
        root.addView(note("Escribe o pega su código, con la barra y su nombre al final. Lo ve en 👥 Amigos.\n\nPor ejemplo: Perro de oro dobledualizado / Ana. También vale «perro oro 4 / Ana» o «1-1-4 / Ana».").apply {
            setPadding(0, dp(10), 0, dp(4))
        })
        val code = EditText(this).apply {
            hint = "Código / nombre"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setTextColor(ContextCompat.getColor(this@with, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@with, R.color.text_secondary))
            maxLines = 4
        }
        root.addView(code)
        val me = myNameInput(root)
        val dialog = dialogFor(root)
        lateinit var add: TextView
        add = button("Añadir", on = true) {
            if (!saveMyName(me)) return@button
            val c = FriendCode.parse(code.text.toString())
            if (c == null) {
                Toast.makeText(this, "No entiendo ese código. Repasa el animal, el mineral, el número, la barra y el nombre.", Toast.LENGTH_LONG).show()
                return@button
            }
            add.isEnabled = false
            lifecycleScope.launch {
                val (id, error) = Friends.findCode(c)
                add.isEnabled = true
                val text = when {
                    error.isNotEmpty() -> error
                    id == Friends.myId -> "Ese es tu propio código 🙂"
                    Friends.add(id, c.name) -> { dialog.dismiss(); "${c.name}: añadido. Le hemos mandado una petición de amistad." }
                    else -> "No se pudo añadir."
                }
                Toast.makeText(this@with, text, Toast.LENGTH_LONG).show()
            }
        }
        root.addView(add)
        root.addView(button("Cancelar") { dialog.dismiss() })
        dialog.show()
    }

    // ---- Seguridad y privacidad (versión de Google Play, ver Safety) ----

    private fun AppCompatActivity.openPage(serverUrl: String, page: String) = try {
        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(serverUrl.trim().removeSuffix("/") + page)))
    } catch (e: android.content.ActivityNotFoundException) {
        Toast.makeText(this, "No hay ningún navegador para abrirlo", Toast.LENGTH_LONG).show()
    }

    /**
     * Denunciar a alguien y dejar de verle. [id]: su código de amigo, o "" si no se sabe (ha
     * entrado desde un navegador). [content]: el mensaje denunciado. [onHide]: oculta lo que
     * escribe en el chat en el que estás.
     */
    fun showReport(activity: AppCompatActivity, id: String, name: String, content: String, onHide: (() -> Unit)?) = with(activity) {
        val root = panel()
        root.addView(title("🚩 $name"))
        root.addView(note(if (content.isEmpty()) "¿Qué ha pasado? Solo lo verá quien lleva QuickStream: no se le avisa."
            else "¿Qué tiene de malo este mensaje? Se manda a quien lleva QuickStream, con el texto. No se le avisa.").apply { setPadding(0, dp(10), 0, 0) })
        val dialog = dialogFor(ScrollView(this).apply { addView(root) })
        fun hide() { if (id.isNotEmpty()) Safety.block(id, name) else onHide?.invoke() }
        for (reason in listOf("Acoso o amenazas", "Contenido sexual", "Violencia u odio", "Engaño o spam", "Pone en peligro a un menor", "Otra cosa")) {
            root.addView(button(reason) {
                dialog.dismiss()
                lifecycleScope.launch {
                    val ok = Safety.report(id, name, reason, content)
                    if (!ok) { Toast.makeText(this@with, "No se pudo enviar la denuncia. Inténtalo con conexión.", Toast.LENGTH_LONG).show(); return@launch }
                    if (isDestroyed) return@launch
                    if (id.isEmpty() && onHide == null) Toast.makeText(this@with, "Denuncia enviada. Gracias.", Toast.LENGTH_LONG).show()
                    else confirm(this@with, "Denuncia enviada", "Gracias. ¿Quieres también ${if (id.isNotEmpty()) "bloquear a" else "ocultar los mensajes de"} $name?",
                        if (id.isNotEmpty()) "Bloquear" else "Ocultar") { hide() }
                }
            })
        }
        if (id.isNotEmpty() || onHide != null) {
            root.addView(button(if (id.isNotEmpty()) "🚫 Solo bloquear" else "🚫 Solo ocultar sus mensajes", on = true) {
                dialog.dismiss()
                if (id.isEmpty()) hide()
                else confirm(this, "¿Bloquear a $name?", "No podrá llamarte, escribirte ni pedirte amistad. Si sois amigos, dejaréis de serlo y se borran vuestros mensajes. Si estáis en la misma llamada, sigue en ella hasta que salgas o le expulsen.", "Bloquear") { hide() }
            })
        }
        root.addView(button("Cancelar") { dialog.dismiss() })
        dialog.show()
    }

    /** La primera vez: para usar la app hay que aceptar las condiciones. */
    fun showTerms(activity: AppCompatActivity, serverUrl: String) = with(activity) {
        val root = panel()
        root.addView(title("Antes de empezar"))
        root.addView(note("QuickStream sirve para emitir, llamar y escribir a otras personas. No se permite acosar, amenazar, engañar ni mostrar contenido sexual o ilegal. Puedes denunciar y bloquear a cualquiera.\n\nPara usarla tienes que ser mayor de edad y aceptar las condiciones y la política de privacidad.").apply { setPadding(0, dp(10), 0, 0) })
        val dialog = dialogFor(ScrollView(this).apply { addView(root) })
        dialog.setCancelable(false)
        root.addView(button("Leer las condiciones") { openPage(serverUrl, "/condiciones") })
        root.addView(button("Leer la política de privacidad") { openPage(serverUrl, "/privacidad") })
        root.addView(button("Acepto y soy mayor de edad", on = true) { Safety.termsAccepted = true; dialog.dismiss() })
        root.addView(button("Salir") { dialog.dismiss(); finish() })
        dialog.show()
    }

    /** Privacidad, condiciones, personas bloqueadas y borrar los datos. */
    fun showSafety(activity: AppCompatActivity, serverUrl: String): Unit = with(activity) {
        val root = panel()
        root.addView(title("🛡️ Privacidad y seguridad"))
        val dialog = dialogFor(ScrollView(this).apply { addView(root) })
        root.addView(button("Política de privacidad") { openPage(serverUrl, "/privacidad") })
        root.addView(button("Condiciones de uso") { openPage(serverUrl, "/condiciones") })
        val blocked = Safety.blocked.value
        root.addView(note(if (blocked.isEmpty()) "No has bloqueado a nadie. Para denunciar o bloquear: en 👥 Amigos, mantén pulsado su nombre; en un chat, toca su mensaje."
            else "🚫 Bloqueados:").apply { setPadding(0, dp(14), 0, 0) })
        for ((id, name) in blocked) {
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_chat_hide)
                setPadding(dp(10), dp(2), dp(4), dp(2))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            }
            row.addView(rowName(name))
            row.addView(rowIcon("Desbloquear", "Desbloquear a $name") { Safety.unblock(id); root.removeView(row) })
            root.addView(row)
        }
        root.addView(button("🗑️ Borrar mis datos") {
            if (BroadcastEngine.stateFlow.value.isRunning || PodcastRecorder.state.value.status != PodcastStatus.IDLE) {
                Toast.makeText(this, "Termina antes la emisión o el podcast", Toast.LENGTH_LONG).show()
                return@button
            }
            dialog.dismiss()
            confirm(this, "¿Borrar todos tus datos?", "Se borran tu identidad, tus amigos, los mensajes, los podcasts guardados en la app y las claves de YouTube, Twitch y Spreaker, aquí y en el servidor. También desapareces de las listas de tus amigos. No se puede deshacer, y la app se cerrará.", "Borrar todo") {
                lifecycleScope.launch {
                    if (!Safety.deleteEverything()) Toast.makeText(this@with, "No se ha borrado nada: el servidor no contesta. Inténtalo con conexión.", Toast.LENGTH_LONG).show()
                }
            }
        })
        root.addView(button("Cerrar") { dialog.dismiss() })
        dialog.show()
    }

    private fun confirm(activity: AppCompatActivity, title: String, msg: String, ok: String, action: () -> Unit) = with(activity) {
        val root = panel()
        root.addView(title(title))
        root.addView(note(msg).apply { setPadding(0, dp(10), 0, 0) })
        val dialog = dialogFor(root)
        root.addView(button(ok, on = true) { action(); dialog.dismiss() })
        root.addView(button("Cancelar") { dialog.dismiss() })
        dialog.show()
    }
}
