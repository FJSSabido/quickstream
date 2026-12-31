package com.quickstream.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * Volumen de una persona de la llamada, solo en este móvil: 🔊 la silencia o le devuelve
 * el sonido, y la barra la baja o la sube (hasta el doble, para quien se oye bajo).
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
class VolumeBar(context: Context, private val identity: String, name: String,
                /** Lo que hace tocar el altavoz de la barra; sin nada, silencia. */
                private val onIcon: (() -> Unit)? = null, private val onChange: () -> Unit = {}) :
    LinearLayout(context) {

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private val mute = TextView(context).apply {
        textSize = 18f
        gravity = Gravity.CENTER
        setOnClickListener {
            if (onIcon != null) { onIcon.invoke(); return@setOnClickListener }
            // En silencio por la barra a cero: tocar 🔇 lo devuelve al volumen normal.
            if (silent(identity) && GuestCall.volumeOf(identity) == 0) GuestCall.setVolume(identity, 100)
            else GuestCall.setMuted(identity, !GuestCall.isMuted(identity))
            changed()
        }
    }
    private val percent = TextView(context).apply {
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 12f)
        gravity = Gravity.CENTER
        maxLines = 1
        setTextColor(ContextCompat.getColor(context, R.color.text_primary))
    }
    private val bar = SeekBar(context).apply {
        max = GuestCall.MAX_VOLUME / STEP
        contentDescription = "Volumen de $name"
        val tint = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.state_on))
        progressTintList = tint
        thumbTintList = tint
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                GuestCall.setVolume(identity, value * STEP)
                changed()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }

    init {
        gravity = Gravity.CENTER_VERTICAL
        addView(mute, LayoutParams(dp(40), dp(44)))
        addView(bar, LayoutParams(0, dp(44), 1f))
        addView(percent, LayoutParams(dp(44), dp(44)))
        mute.tag = name
        sync()
    }

    private fun changed() { sync(); onChange() }

    /** Pone la barra como esté ahora el volumen (se puede cambiar desde otro sitio). */
    fun sync() {
        // En «Estamos juntos» este móvil no saca sonido: las barras no harían nada.
        val together = GuestCall.state.value.together
        alpha = if (together) 0.4f else 1f
        bar.isEnabled = !together
        mute.isEnabled = !together
        val off = silent(identity)
        mute.text = if (off) "🔇" else "🔊"
        mute.contentDescription = if (onIcon != null) "Ocultar el volumen de ${mute.tag}" else if (off) "Volver a oír a ${mute.tag}" else "Silenciar a ${mute.tag}"
        percent.text = if (off) "0 %" else "${GuestCall.volumeOf(identity)} %"
        val value = if (off) 0 else GuestCall.volumeOf(identity) / STEP
        if (bar.progress != value) bar.progress = value
    }

    companion object {
        private const val STEP = 5
        fun silent(identity: String) = GuestCall.isMuted(identity) || GuestCall.volumeOf(identity) == 0
    }
}
