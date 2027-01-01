package com.quickstream.app

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.livekit.android.renderer.TextureViewRenderer
import io.livekit.android.room.track.VideoTrack
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import livekit.org.webrtc.RendererCommon

/**
 * Cuadrícula del directo con invitados: un recuadro por persona, todos iguales. La
 * pantalla se parte en dos, cada mitad otra vez en dos… hasta que cabe todo el mundo
 * (igual que en la web), alternando el sentido del corte: 2 personas, arriba y abajo; de
 * 3 a 4, en 2 columnas y 2 filas; de 5 a 8, en 2 columnas y 4 filas.
 */
class GuestGridView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private class Cell(
        val box: FrameLayout,
        val renderer: TextureViewRenderer,
        val label: TextView,
        val placeholder: TextView,
        val expel: TextView,
        val volume: TextView,
        val volumeBar: VolumeBar,
        val together: TogetherButton,
        val addFriend: AddFriendButton,
        val full: TextView,
        var track: VideoTrack? = null,
    )

    /** Tocar ✕ en un recuadro (sale en los que [CallTree] te deja expulsar). */
    var onExpel: ((GuestTile) -> Unit)? = null

    private val cells = LinkedHashMap<String, Cell>()

    init {
        setBackgroundColor(0xFF000000.toInt())
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Pinta [tiles] en ese orden. Sin sala (o sin nadie), vacía la cuadrícula. */
    fun render(tiles: List<GuestTile>) {
        val room = GuestCall.currentRoom
        val wanted = if (room == null) emptyList() else tiles
        for (id in cells.keys.toList()) {
            if (wanted.none { it.identity == id }) remove(id)
        }
        for (t in wanted) {
            val cell = cells[t.identity] ?: run {
                val box = FrameLayout(context)
                val renderer = TextureViewRenderer(context)
                room!!.initVideoRenderer(renderer)
                renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                // Sin imagen (cámara apagada o aún sin llegar): 🎥 en el centro del recuadro.
                // En el podcast con amigos no hay cámara: 🎙️.
                val placeholder = TextView(context).apply {
                    text = "🎥"
                    textSize = 40f
                    gravity = Gravity.CENTER
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                }
                box.addView(placeholder, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                box.addView(renderer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                val label = TextView(context).apply {
                    setBackgroundResource(R.drawable.bg_video_button)
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    textSize = 12f
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    maxLines = 1
                }
                // ✕ delante del nombre, para que un nombre largo no lo saque del recuadro.
                val expel = TextView(context).apply {
                    text = "✕"
                    textSize = 16f
                    gravity = Gravity.CENTER
                    setTextColor(ContextCompat.getColor(context, R.color.state_on_text))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(ContextCompat.getColor(context, R.color.off_red))
                    }
                }
                val foot = android.widget.LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
                foot.addView(expel, android.widget.LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(8) })
                // 🔊 abre la barra de volumen de esa persona, encima de su nombre.
                val volume = TextView(context).apply {
                    textSize = 16f
                    gravity = Gravity.CENTER
                    contentDescription = "Volumen de ${t.name}"
                }
                val volumeBar = VolumeBar(context, t.identity, t.name,
                    onIcon = { cells[t.identity]?.volumeBar?.visibility = View.GONE }) { cells[t.identity]?.let { showVolume(it, t.identity) } }.apply {
                    setBackgroundResource(R.drawable.bg_video_button)
                    visibility = View.GONE
                    isClickable = true
                }
                volume.setOnClickListener {
                    volumeBar.sync()
                    volumeBar.visibility = if (volumeBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
                foot.addView(volume, android.widget.LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(8) })
                // ⛶ amplía a esa persona a toda la llamada; otra vez, vuelven todos.
                val full = TextView(context).apply {
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 14f)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    minWidth = dp(36)
                    setOnClickListener {
                        GuestCall.focus(if (GuestCall.focused == t.identity) null else t.identity)
                        render(shown)
                    }
                }
                foot.addView(full, android.widget.LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) })
                foot.addView(label)
                // En tu recuadro, «📍 Estamos juntos», encima de tu nombre.
                val together = TogetherButton(context)
                val bottom = android.widget.LinearLayout(context).apply { orientation = android.widget.LinearLayout.VERTICAL }
                bottom.addView(volumeBar, android.widget.LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = dp(8) })
                bottom.addView(together, android.widget.LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36))
                    .apply { bottomMargin = dp(8) })
                val addFriend = AddFriendButton(context)
                bottom.addView(addFriend, android.widget.LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36))
                    .apply { bottomMargin = dp(8) })
                bottom.addView(foot)
                box.addView(bottom, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(8), 0, dp(8), dp(8)) })
                addView(box, LayoutParams(0, 0))
                Cell(box, renderer, label, placeholder, expel, volume, volumeBar, together, addFriend, full).also { cells[t.identity] = it }
            }
            if (cell.track !== t.video) {
                cell.track?.let { GuestCall.hide(it, cell.renderer) }
                t.video?.let { GuestCall.show(it, cell.renderer) }
                cell.track = t.video
            }
            // La cámara llena el recuadro (recortando lo que sobra); una pantalla se ve siempre entera:
            // con tamaño libre, el visor toma la forma de la imagen y queda centrado.
            val size = if (t.screen) LayoutParams.WRAP_CONTENT else LayoutParams.MATCH_PARENT
            if (cell.renderer.layoutParams.width != size) cell.renderer.layoutParams = LayoutParams(size, size, Gravity.CENTER)
            cell.renderer.setMirror(t.isLocal && !t.screen && GuestCall.isFrontCamera)
            cell.renderer.visibility = if (t.video != null && t.camOn) View.VISIBLE else View.INVISIBLE
            val canExpel = onExpel != null && CallTree.canExpel(GuestCall.myIdentity, t)
            cell.expel.visibility = if (canExpel) View.VISIBLE else View.GONE
            cell.expel.contentDescription = "Expulsar a ${t.name}"
            cell.expel.setOnClickListener { onExpel?.invoke(t) }
            val together = GuestCall.state.value.together
            cell.together.visibility = if (t.isLocal) View.VISIBLE else View.GONE
            cell.together.sync()
            cell.volume.visibility = if (t.isLocal || together) View.GONE else View.VISIBLE
            if (together) cell.volumeBar.visibility = View.GONE
            showVolume(cell, t.identity)
            cell.label.text = (if (t.micOn) "" else "🔇 ") + t.name
            cell.placeholder.text = when {
                t.isLocal && t.screen -> "🖥️\nEstás compartiendo\ntu pantalla"
                t.video == null -> "🎙️"
                else -> "🎥"
            }
            cell.placeholder.textSize = if (t.isLocal && t.screen) 22f else 40f
            cell.addFriend.sync(t, activity())
            val big = GuestCall.focused == t.identity
            cell.full.visibility = if (big || (wanted.size > 1 && !GuestCall.audioOnly)) View.VISIBLE else View.GONE
            cell.full.text = if (big) "⛶ Ver a todos" else "⛶"
            cell.full.contentDescription = if (big) "Ver a todos" else "Ver a ${t.name} a pantalla completa"
            cell.full.setPadding(if (big) dp(14) else 0, 0, if (big) dp(14) else 0, 0)
            cell.full.setTextColor(ContextCompat.getColor(context, if (big) R.color.state_on_text else R.color.text_primary))
            cell.full.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(if (big) ContextCompat.getColor(context, R.color.state_on) else 0xB30B0616.toInt())
            }
        }
        shown = wanted
        val ordered = wanted.mapNotNull { t -> cells[t.identity]?.let { t.identity to it } }
        cells.clear()
        ordered.forEach { (id, c) -> cells[id] = c }
        relayout()
    }

    fun clear() = render(emptyList())

    /** «Atrás»: si había alguien ampliado, vuelven todos y devuelve true. */
    fun unfocus(): Boolean {
        if (GuestCall.focused == null || !isShown) return false
        GuestCall.focus(null)
        render(shown)
        return true
    }

    // ---- Añadir amigos desde su imagen ----
    private var shown: List<GuestTile> = emptyList()
    private var friendsJob: kotlinx.coroutines.Job? = null

    private fun activity(): androidx.appcompat.app.AppCompatActivity? {
        var c: Context? = context
        while (c is android.content.ContextWrapper) {
            if (c is androidx.appcompat.app.AppCompatActivity) return c
            c = c.baseContext
        }
        return null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        friendsJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            var before = Friends.requests.value.map { it.id }.toSet()
            combine(CallPeople.ids, Friends.friends, Friends.requests) { ids, _, requests -> ids to requests }.collect { (ids, requests) ->
                for (t in shown) cells[t.identity]?.addFriend?.sync(t, activity())
                // Alguien de la llamada te lo acaba de pedir: se avisa de dónde contestar.
                requests.firstOrNull { it.id !in before && it.id in ids.values }?.let {
                    if (isShown) android.widget.Toast.makeText(context, "👋 ${it.name} quiere ser tu amigo: acéptalo en su imagen",
                        android.widget.Toast.LENGTH_LONG).show()
                }
                before = requests.map { it.id }.toSet()
            }
        }
    }

    override fun onDetachedFromWindow() {
        friendsJob?.cancel()
        super.onDetachedFromWindow()
    }

    /** El botón del recuadro: rojo y 🔇 si tienes a esa persona en silencio. */
    private fun showVolume(cell: Cell, identity: String) {
        val off = VolumeBar.silent(identity)
        cell.volume.text = if (off) "🔇" else "🔊"
        cell.volume.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(if (off) ContextCompat.getColor(context, R.color.off_red) else 0xB30B0616.toInt())
        }
        cell.volumeBar.sync()
    }

    private fun remove(id: String) {
        val cell = cells.remove(id) ?: return
        cell.track?.let { GuestCall.hide(it, cell.renderer) }
        try { cell.renderer.release() } catch (e: Exception) { }
        removeView(cell.box)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post { relayout() }
    }

    private data class Rect(val x: Float, val y: Float, val w: Float, val h: Float)

    private fun relayout() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || cells.isEmpty()) return
        fun half(c: Rect, sideBySide: Boolean) = if (sideBySide) listOf(Rect(c.x, c.y, c.w / 2, c.h), Rect(c.x + c.w / 2, c.y, c.w / 2, c.h))
            else listOf(Rect(c.x, c.y, c.w, c.h / 2), Rect(c.x, c.y + c.h / 2, c.w, c.h / 2))
        // Todos iguales, y cada corte al contrario que el anterior: 2 personas, arriba y
        // abajo; de 3 a 4, cada mitad en izquierda y derecha; de 5 a 8, otra vez arriba y
        // abajo. Los que sobran quedan vacíos.
        val focused = GuestCall.focused?.takeIf { it in cells }
        cells.forEach { (id, c) -> c.box.visibility = if (focused == null || id == focused) View.VISIBLE else View.INVISIBLE }
        var rects = listOf(Rect(0f, 0f, w, h))
        var sideBySide = false
        while (rects.size < cells.size) {
            rects = rects.flatMap { half(it, sideBySide) }
            sideBySide = !sideBySide
        }
        cells.values.forEachIndexed { i, c ->
            val r = if (focused != null) Rect(0f, 0f, w, h) else rects[i]
            val lp = c.box.layoutParams as LayoutParams
            if (lp.width != r.w.toInt() || lp.height != r.h.toInt()) {
                lp.width = r.w.toInt(); lp.height = r.h.toInt()
                c.box.layoutParams = lp
            }
            c.box.translationX = r.x
            c.box.translationY = r.y
        }
    }
}
