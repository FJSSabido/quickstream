package com.quickstream.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.ByteMatrix
import com.google.zxing.qrcode.encoder.Encoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Dibuja los códigos QR en el propio móvil: el enlace que llevan no sale de él. */
object QrUtils {
    /**
     * En los colores de la app: módulos ocaso sobre fondo tinta. [ecc] es el nivel de
     * corrección de errores: con H el código sigue leyéndose aunque se tape el centro con
     * un logo (se usa en la imagen para compartir). Null si el texto no cabe en un QR.
     */
    suspend fun qrBitmap(text: String, sizePx: Int = 400, ecc: ErrorCorrectionLevel = ErrorCorrectionLevel.L): Bitmap? = withContext(Dispatchers.Default) {
        try {
            val code = modules(text, ecc)
            // Todos los módulos del mismo tamaño; lo que sobre, de margen.
            val cell = maxOf(1, sizePx / code.width)
            val size = maxOf(sizePx, code.width)
            val start = (size - cell * code.width) / 2
            val pixels = IntArray(size * size) { i ->
                val x = (i % size - start).floorDiv(cell)
                val y = (i / size - start).floorDiv(cell)
                if (x in 0 until code.width && y in 0 until code.height && code.get(x, y) == 1.toByte()) 0xFF2A1450.toInt() else 0xFFF2EAFF.toInt()
            }
            Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        } catch (e: WriterException) {
            null
        }
    }

    internal fun modules(text: String, ecc: ErrorCorrectionLevel): ByteMatrix =
        Encoder.encode(text, ecc, mapOf(EncodeHintType.CHARACTER_SET to "UTF-8")).matrix

    /** Tamaño al que se pide el QR para la imagen de compartir. */
    const val SHARE_QR_PX = 760

    /**
     * Imagen para compartir el QR con la estética de QuickStream: fondo noche, el
     * nombre en amarillo luciérnaga, el QR en su marco amarillo (con margen claro, sin
     * el que muchos lectores no lo reconocen) y en el centro el logo de [logoRes]
     * (QuickStream, YouTube o Twitch). Debajo, el enlace en texto.
     * El QR debe pedirse con corrección "H" para que el logo no impida leerlo.
     */
    fun buildShareImage(context: Context, qr: Bitmap, url: String, title: String, @DrawableRes logoRes: Int): Bitmap {
        val night = ContextCompat.getColor(context, R.color.bg)
        val paper = ContextCompat.getColor(context, R.color.text_primary)
        val firefly = ContextCompat.getColor(context, R.color.state_on)
        val link = ContextCompat.getColor(context, R.color.accent_light)
        val dusk = ContextCompat.getColor(context, R.color.surface)

        val width = 1080
        val qrSize = SHARE_QR_PX
        val qrPad = 50
        val maxText = (width - 120).toFloat()

        val brandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = firefly
            textAlign = Paint.Align.CENTER
            textSize = 130f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = paper
            textAlign = Paint.Align.CENTER
            textSize = 50f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
        }
        val urlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = link
            textAlign = Paint.Align.CENTER
            textSize = 38f
        }
        // Que el título y el enlace quepan en una línea aunque sean largos.
        while (titlePaint.measureText(title) > maxText && titlePaint.textSize > 24f) titlePaint.textSize -= 2f
        while (urlPaint.measureText(url) > maxText && urlPaint.textSize > 18f) urlPaint.textSize -= 2f

        val brandBase = 200f
        val titleBase = brandBase + 100f
        val cardTop = titleBase + 60f
        val cardLeft = (width - qrSize - qrPad * 2) / 2f
        val cardRect = RectF(cardLeft, cardTop, cardLeft + qrSize + qrPad * 2, cardTop + qrSize + qrPad * 2)
        val urlBase = cardRect.bottom + 90f
        val height = (urlBase + 90f).toInt()

        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(night)
        canvas.drawText("QuickStream", width / 2f, brandBase, brandPaint)
        canvas.drawText(title, width / 2f, titleBase, titlePaint)

        // Marco del QR como en la app: tinta con borde amarillo.
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = paper }
        canvas.drawRoundRect(cardRect, 64f, 64f, cardPaint)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = firefly
            style = Paint.Style.STROKE
            strokeWidth = 10f
        }
        canvas.drawRoundRect(cardRect, 64f, 64f, strokePaint)

        // Escalado sin suavizar: los módulos del QR siguen nítidos.
        val scaled = if (qr.width == qrSize) qr else Bitmap.createScaledBitmap(qr, qrSize, qrSize, false)
        val qrLeft = cardRect.left + qrPad
        val qrTop = cardRect.top + qrPad
        canvas.drawBitmap(scaled, qrLeft, qrTop, null)

        // Logo en el centro, sobre una placa clara con borde ocaso (≈ 21 % del lado:
        // con corrección H sigue leyéndose de sobra).
        val badge = qrSize * 0.21f
        val cx = qrLeft + qrSize / 2f
        val cy = qrTop + qrSize / 2f
        val badgeRect = RectF(cx - badge / 2, cy - badge / 2, cx + badge / 2, cy + badge / 2)
        canvas.drawRoundRect(badgeRect, 36f, 36f, cardPaint)
        canvas.drawRoundRect(badgeRect, 36f, 36f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = dusk
            style = Paint.Style.STROKE
            strokeWidth = 6f
        })
        ContextCompat.getDrawable(context, logoRes)?.let { logo ->
            val inset = badge * 0.12f
            logo.setBounds(
                (badgeRect.left + inset).toInt(), (badgeRect.top + inset).toInt(),
                (badgeRect.right - inset).toInt(), (badgeRect.bottom - inset).toInt()
            )
            logo.draw(canvas)
        }

        canvas.drawText(url, width / 2f, urlBase, urlPaint)
        return out
    }
}
