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

    /** Lista de amigos, conectados primero. [onTap]: qué hacer al tocar uno. */
    private fun AppCompatActivity.friendRows(
        list: LinearLayout, onTap: ((Friend) -> Unit)?, onRemove: ((Friend) -> Unit)?
    ) {
        list.removeAllViews()
        val online = Friends.online.value
        val all = Friends.friends.value.sortedWith(compareBy({ it.id !in online }, { it.name.lowercase() }))
        if (all.isEmpty()) {
            list.addView(note("Aún no tienes amigos en QuickStream. Comparte tu enlace para que te añadan, o añade el código de alguien."))
            return
        }
        for (f in all) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_chat_hide)
                setPadding(dp(14), dp(10), dp(8), dp(10))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(8) }
            }
            val on = f.id in online
            val label = TextView(this).apply {
                text = (if (on) "🟢 " else "⚪ ") + f.name
                textSize = 16f
                setTextColor(ContextCompat.getColor(this@friendRows, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(label)
            if (onTap != null) {
                row.addView(TextView(this).apply {
                    text = "📞"
                    textSize = 20f
                    setPadding(dp(10), 0, dp(6), 0)
                })
                row.setOnClickListener { onTap(f) }
            }
            if (onRemove != null) {
                row.addView(TextView(this).apply {
                    text = "✕"
                    textSize = 18f
                    contentDescription = "Quitar a ${f.name}"
                    setTextColor(ContextCompat.getColor(this@friendRows, R.color.text_secondary))
                    setPadding(dp(12), dp(4), dp(8), dp(4))
                    setOnClickListener { onRemove(f) }
                })
            }
            list.addView(row)
        }
    }

    /** Ventana «Amigos»: tu nombre, tu código, compartir, añadir y la lista. */
    fun showManage(activity: AppCompatActivity, serverUrl: String) = with(activity) {
        val root = panel()
        root.addView(title("👥 Amigos"))
        root.addView(note("Tus amigos de QuickStream te pueden llamar, y tú a ellos, para salir juntos en un directo. Les suena como una llamada aunque tengan la app cerrada.").apply {
            setPadding(0, dp(10), 0, dp(6))
        })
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
        root.addView(note("Escanéalo con la cámara de su móvil para añadirte. Tu código: ${Friends.myId}", 13f).apply {
            setTextIsSelectable(true)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        })
        var qrJob: kotlinx.coroutines.Job? = null
        fun refreshQr(delayMs: Long) {
            qrJob?.cancel()
            qrJob = lifecycleScope.launch {
                kotlinx.coroutines.delay(delayMs)
                Friends.myName = nameInput.text.toString()
                QrUtils.fetchQrBitmap(Friends.myLink(serverUrl), 400, "M")?.let { qr.setImageBitmap(it) }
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
        root.addView(button("➕ Añadir por código") { askCode(activity) })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
        root.addView(list)
        // Toda la ventana se desplaza: con el QR y muchos amigos no cabe en un móvil pequeño.
        val dialog = dialogFor(ScrollView(this).apply { addView(root) })
        root.addView(button("Cerrar") { dialog.dismiss() })
        val job = lifecycleScope.launch {
            Friends.friends.combine(Friends.online) { _, _ -> }.collect {
                friendRows(list, onTap = null) { f ->
                    confirm(activity, "¿Quitar a ${f.name}?", "Dejará de estar en tu lista y no podrá llamarte.", "Quitar") {
                        Friends.remove(f.id)
                    }
                }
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
        root.addView(note("Le sonará como una llamada. Si acepta, saldrá contigo en el directo.").apply {
            setPadding(0, dp(10), 0, 0)
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, 0) }
        root.addView(ScrollView(this).apply { addView(list) })
        val dialog = dialogFor(root)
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
                }, onRemove = null)
            }
        }
        dialog.setOnDismissListener { job.cancel() }
        Friends.requestPresence()
        dialog.show()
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
                root.addView(note("¿Añadir a ${name.ifEmpty { "esta persona" }} a tus amigos? Podréis llamaros para salir juntos en directo. Puedes cambiarle el nombre:").apply {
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
                val dialog = dialogFor(root)
                root.addView(button("Añadir", on = true) {
                    if (Friends.add(clean, input.text.toString())) {
                        Toast.makeText(this, "Añadido a tus amigos. Para que también pueda llamarte, comparte tu enlace con él o ella.", Toast.LENGTH_LONG).show()
                    }
                    dialog.dismiss()
                })
                root.addView(button("Ahora no") { dialog.dismiss() })
                dialog.show()
            }
        }
    }

    private fun askCode(activity: AppCompatActivity) = with(activity) {
        val root = panel()
        root.addView(title("➕ Añadir amigo"))
        root.addView(note("Escribe su código de amigo (12 letras y números; lo ve en 👥 Amigos) y cómo se llama.").apply {
            setPadding(0, dp(10), 0, dp(4))
        })
        val code = EditText(this).apply {
            hint = "Código"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(ContextCompat.getColor(this@with, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@with, R.color.text_secondary))
            maxLines = 1
        }
        val name = EditText(this).apply {
            hint = "Nombre"
            setTextColor(ContextCompat.getColor(this@with, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@with, R.color.text_secondary))
            maxLines = 1
        }
        root.addView(code)
        root.addView(name)
        val dialog = dialogFor(root)
        root.addView(button("Añadir", on = true) {
            val c = code.text.toString().trim().lowercase()
            when {
                c == Friends.myId -> Toast.makeText(this, "Ese es tu propio código 🙂", Toast.LENGTH_SHORT).show()
                Friends.add(c, name.text.toString()) -> dialog.dismiss()
                else -> Toast.makeText(this, "Ese código no es válido: son 12 letras y números", Toast.LENGTH_LONG).show()
            }
        })
        root.addView(button("Cancelar") { dialog.dismiss() })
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
