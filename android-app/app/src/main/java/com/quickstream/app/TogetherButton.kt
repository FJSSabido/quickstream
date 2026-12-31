package com.quickstream.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/** Botón «📍 Estamos juntos»: quita o devuelve el sonido de este móvil en la llamada. */
@SuppressLint("ViewConstructor")
class TogetherButton(context: Context, private val onChange: () -> Unit = {}) : TextView(context) {
    init {
        val d = resources.displayMetrics.density
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13f)
        gravity = Gravity.CENTER
        maxLines = 1
        minHeight = (36 * d).toInt()
        setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
        setOnClickListener {
            val on = !GuestCall.state.value.together
            GuestCall.setTogether(on)
            Toast.makeText(context, if (on) TOGETHER_ON else "🔊 Este móvil vuelve a tener sonido", Toast.LENGTH_LONG).show()
            sync()
            onChange()
        }
        sync()
    }

    fun sync() {
        val on = GuestCall.state.value.together
        text = if (on) "📍 Sin sonido" else "📍 Estamos juntos"
        contentDescription = if (on) "Recuperar el sonido de este móvil"
            else "Estamos juntos: quitar el micro y el altavoz de este móvil para que no se acople"
        setTextColor(ContextCompat.getColor(context, if (on) R.color.state_on_text else R.color.text_primary))
        background = GradientDrawable().apply {
            cornerRadius = 18 * resources.displayMetrics.density
            setColor(if (on) ContextCompat.getColor(context, R.color.state_on) else 0xB30B0616.toInt())
        }
    }

    companion object {
        private const val TOGETHER_ON = "📍 Este móvil se queda sin micro ni altavoz. Que quede uno con sonido donde estáis."

        /** Al entrar desde la misma red que [near]: ¿estáis en la misma habitación? */
        fun ask(activity: AppCompatActivity, near: List<GuestTile>, podcast: Boolean): AlertDialog {
            val names = near.joinToString(", ") { it.name }
            return AlertDialog.Builder(activity)
                .setTitle("📍 ¿Estáis juntos?")
                .setMessage("Parece que estás en la misma red que $names. Si estáis en la misma habitación, el sonido se acoplará.\n\n" +
                    "Este móvil puede quedarse sin micro ni altavoz: se os oirá por el otro" + (if (podcast) "." else ", y tú seguirás saliendo con tu imagen."))
                .setNegativeButton("No", null)
                .setPositiveButton("Sí, estamos juntos") { _, _ -> GuestCall.setTogether(true) }
                .show()
        }
    }
}
