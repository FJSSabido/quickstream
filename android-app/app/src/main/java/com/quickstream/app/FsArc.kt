package com.quickstream.app

import android.view.View
import android.widget.TextView

/**
 * Los mandos en arco de la pantalla completa (la misma curva que dibuja
 * MainActivity.layoutFullscreenArc): un arco grande que baja desde la mitad del
 * lateral como el recorrido del pulgar, otro más pequeño por dentro y 🙈 en el
 * punto de giro. Lo usa la pantalla del invitado (CallActivity).
 */
object FsArc {
    fun layout(
        overlay: View,
        leftHanded: Boolean,
        outer: List<View>,
        inner: List<View>,
        hide: View,
        side: TextView,
    ) {
        val w = overlay.width.toFloat()
        val h = overlay.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val density = overlay.resources.displayMetrics.density
        fun dp(v: Int) = v * density
        val r = dp(26)
        val marks = listOf(0.143f to 0.520f, 0.297f to 0.608f, 0.414f to 0.694f, 0.456f to 0.784f)
            .map { (fx, fy) -> Pair(fx * w, fy * h) }
        val pivotX = marks.first().first
        val pivotY = marks.last().second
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
        fun mirror(x: Float) = if (leftHanded) x else w - x
        fun place(v: View, cx: Float, cy: Float) {
            val vw = (if (v.width > 0) v.width else v.layoutParams.width).toFloat()
            val vh = (if (v.height > 0) v.height else v.layoutParams.height).toFloat()
            v.translationX = (cx - vw / 2).coerceIn(0f, maxOf(0f, w - vw))
            v.translationY = (cy - vh / 2).coerceIn(0f, maxOf(0f, h - vh))
        }
        fun spread(views: List<View>, k: Float) {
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
            }
        }
        spread(outer, 1f)
        spread(inner, 0.45f)
        place(hide, mirror(pivotX), pivotY)
        val (sx, sy) = point(0.0, 1f)
        place(side, mirror(sx + dp(14)), sy - r - dp(26))
        side.text = if (leftHanded) "⇄ diestro" else "⇄ zurdo"
        side.contentDescription = if (leftHanded) "Pasar los mandos a la derecha" else "Pasar los mandos a la izquierda"
    }

    /** En un podcast, «⇄ diestro» arriba y al otro lado: en su sitio tapa «📍 Estamos juntos». */
    fun sideOnTop(overlay: View, leftHanded: Boolean, side: View) {
        val d = overlay.resources.displayMetrics.density
        side.translationX = if (leftHanded) overlay.width - side.width - 8 * d else 8 * d
        side.translationY = 56 * d
    }
}
