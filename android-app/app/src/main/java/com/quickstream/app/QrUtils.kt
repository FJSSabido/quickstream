package com.quickstream.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Genera el código QR del enlace de visualización pidiéndolo a un servicio público
 * (api.qrserver.com) para no tener que empaquetar una librería de generación de QR.
 * Si no hay conexión o el servicio falla, simplemente no se muestra el QR (la URL en
 * texto siempre está disponible para copiar/compartir).
 */
object QrUtils {
    /**
     * [ecc] es el nivel de corrección de errores: con "H" el código sigue leyéndose
     * aunque se tape el centro con un logo (se usa en la imagen para compartir).
     */
    suspend fun fetchQrBitmap(text: String, sizePx: Int = 400, ecc: String = "L"): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val encoded = URLEncoder.encode(text, "UTF-8")
            // En los colores de la app: módulos ocaso sobre fondo tinta.
            val url = URL(
                "https://api.qrserver.com/v1/create-qr-code/?size=${sizePx}x${sizePx}" +
                    "&color=2A1450&bgcolor=F2EAFF&margin=0&ecc=$ecc&data=$encoded"
            )
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 6000
            conn.readTimeout = 6000
            conn.inputStream.use { BitmapFactory.decodeStream(it) }
        } catch (e: Exception) {
            null
        }
    }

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
