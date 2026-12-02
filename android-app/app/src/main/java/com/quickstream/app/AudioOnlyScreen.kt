package com.quickstream.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLUtils
import org.webrtc.GlRectDrawer
import org.webrtc.GlUtil

/**
 * La pantalla de «Emisión solo con sonido» de watch.html, para YouTube y Twitch: el
 * micrófono amarillo con ondas violetas o, con el micrófono también apagado,
 * «Emisión en pausa». Mismos textos y colores que la web: si cambian allí, aquí también.
 *
 * El fondo y los textos se pintan una vez; en cada fotograma solo se repinta y se sube
 * a la GPU el recuadro de las ondas. Solo desde el hilo de vídeo, con su contexto GL activo.
 */
class AudioOnlyScreen(private val width: Int, private val height: Int) {

    private companion object {
        // Píxeles del lienzo por cada px de la web.
        const val SCALE = 1.7f
        const val RADIUS = 56f * SCALE
        const val WAVE_MS = 2400L
        const val PATCH = 400
    }

    private val cx = width / 2f
    private val cy = height * 0.4f
    private val patchX = (cx - PATCH / 2).toInt()
    private val patchY = (cy - PATCH / 2).toInt()

    private val base = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val patch = Bitmap.createBitmap(PATCH, PATCH, Bitmap.Config.ARGB_8888)
    private val patchCanvas = Canvas(patch)
    private val texture = GlUtil.generateTexture(GLES20.GL_TEXTURE_2D)
    private var drawnMuted: Boolean? = null

    // Un Bitmap empieza por arriba y una textura por abajo: se voltea al pintarlo.
    private val flip = FloatArray(16).also {
        android.opengl.Matrix.setIdentityM(it, 0)
        android.opengl.Matrix.translateM(it, 0, 0f, 1f, 0f)
        android.opengl.Matrix.scaleM(it, 0, 1f, -1f, 1f)
    }

    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8B5CF6")
        style = Paint.Style.STROKE
    }

    fun update(muted: Boolean, timeMs: Long) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        if (drawnMuted != muted) {
            drawBase(muted)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, base, 0)
            drawnMuted = muted
        }
        if (!muted) {
            patchCanvas.drawBitmap(base, -patchX.toFloat(), -patchY.toFloat(), null)
            drawWave((timeMs % WAVE_MS) / WAVE_MS.toFloat())
            drawWave(((timeMs + WAVE_MS / 2) % WAVE_MS) / WAVE_MS.toFloat())
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, patchX, patchY, patch)
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    fun draw(drawer: GlRectDrawer) {
        drawer.drawRgb(texture, flip, width, height, 0, 0, width, height)
    }

    fun release() {
        GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
        base.recycle()
        patch.recycle()
    }

    private fun drawWave(progress: Float) {
        // Arranca deprisa y frena, como el "ease-out" de la web.
        val t = 1f - (1f - progress) * (1f - progress)
        val scale = 1f + 0.9f * t
        wavePaint.strokeWidth = 2f * SCALE * scale
        wavePaint.alpha = (255 * 0.7f * (1f - t)).toInt()
        patchCanvas.drawCircle(PATCH / 2f, PATCH / 2f, RADIUS * scale, wavePaint)
    }

    private fun drawBase(muted: Boolean) {
        val c = Canvas(base)
        val corner = Math.hypot(width / 2.0, height * 0.55).toFloat()
        c.drawPaint(Paint(Paint.DITHER_FLAG).apply {
            shader = RadialGradient(
                width / 2f, height * 0.45f, corner,
                intArrayOf(Color.parseColor("#3B1D6E"), Color.parseColor("#22103D"), Color.parseColor("#1A0B2E")),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
            )
        })

        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        if (!muted) {
            // Resplandor amarillo alrededor del círculo.
            val glow = RADIUS + 32f * SCALE
            fill.shader = RadialGradient(
                cx, cy, glow,
                intArrayOf(Color.argb(46, 228, 255, 26), Color.argb(46, 228, 255, 26), Color.argb(0, 228, 255, 26)),
                floatArrayOf(0f, RADIUS / glow, 1f), Shader.TileMode.CLAMP
            )
            c.drawCircle(cx, cy, glow, fill)
            fill.shader = null
        }
        fill.color = Color.parseColor("#2A1450")
        c.drawCircle(cx, cy, RADIUS, fill)
        c.drawCircle(cx, cy, RADIUS - SCALE, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(if (muted) "#4A2A85" else "#E4FF1A")
            style = Paint.Style.STROKE
            strokeWidth = 2f * SCALE
        })
        drawMic(c, if (muted) 115 else 255)

        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F2EAFF")
            textAlign = Paint.Align.CENTER
            textSize = 30f * SCALE
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
        }
        val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B9A6D9")
            textAlign = Paint.Align.CENTER
            textSize = 18f * SCALE
        }
        c.drawText(if (muted) "Emisión en pausa" else "Emisión solo con sonido", cx, height * 0.735f, title)
        c.drawText(
            if (muted) "Quien emite ha apagado la imagen y el micrófono."
            else "Quien emite ha apagado la imagen. Sigues oyéndole.",
            cx, height * 0.815f, sub
        )
    }

    /** El micrófono del SVG de la web (lienzo de 24x24), en el centro del círculo. */
    private fun drawMic(c: Canvas, alpha: Int) {
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E4FF1A")
            style = Paint.Style.STROKE
            strokeWidth = 2f
            strokeCap = Paint.Cap.ROUND
        }
        val body = Paint(stroke).apply { style = Paint.Style.FILL_AND_STROKE }
        val k = 52f * SCALE / 24f
        c.saveLayerAlpha(RectF(cx - RADIUS, cy - RADIUS, cx + RADIUS, cy + RADIUS), alpha)
        c.translate(cx - 12f * k, cy - 12f * k)
        c.scale(k, k)
        c.drawRoundRect(RectF(9f, 2f, 15f, 14f), 3f, 3f, body)
        c.drawArc(RectF(5f, 4f, 19f, 18f), 0f, 180f, false, stroke)
        c.drawLine(5f, 10f, 5f, 11f, stroke)
        c.drawLine(19f, 10f, 19f, 11f, stroke)
        c.drawLine(12f, 18f, 12f, 22f, stroke)
        c.drawLine(8f, 22f, 16f, 22f, stroke)
        c.restore()
    }
}
