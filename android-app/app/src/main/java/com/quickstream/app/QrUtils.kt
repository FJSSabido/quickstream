package com.quickstream.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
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
    suspend fun fetchQrBitmap(text: String, sizePx: Int = 400): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val encoded = URLEncoder.encode(text, "UTF-8")
            // En los colores de la app: módulos ocaso sobre fondo tinta.
            val url = URL(
                "https://api.qrserver.com/v1/create-qr-code/?size=${sizePx}x${sizePx}" +
                    "&color=2A1450&bgcolor=F2EAFF&margin=0&data=$encoded"
            )
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 6000
            conn.readTimeout = 6000
            conn.inputStream.use { BitmapFactory.decodeStream(it) }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Imagen para compartir el QR: el código con su margen claro alrededor (sin él
     * muchos lectores no lo reconocen), un título y el enlace en texto debajo.
     */
    fun buildShareImage(qr: Bitmap, url: String): Bitmap {
        val ink = Color.parseColor("#2A1450")
        val paper = Color.parseColor("#F2EAFF")
        val qrSize = 800
        val margin = 120
        val width = qrSize + margin * 2

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textAlign = Paint.Align.CENTER
            textSize = 52f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
        }
        val urlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textAlign = Paint.Align.CENTER
            textSize = 40f
        }
        // Que el enlace quepa en una línea aunque sea largo.
        val maxText = (width - 80).toFloat()
        while (urlPaint.measureText(url) > maxText && urlPaint.textSize > 18f) {
            urlPaint.textSize -= 2f
        }

        val titleTop = 90
        val qrTop = titleTop + 60 + 70
        val height = qrTop + qrSize + 70 + urlPaint.textSize.toInt() + 90

        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(paper)
        canvas.drawText("Escanea para ver el directo", width / 2f, titleTop + 52f, titlePaint)
        // Escalado sin suavizar: los módulos del QR siguen nítidos.
        val scaled = Bitmap.createScaledBitmap(qr, qrSize, qrSize, false)
        canvas.drawBitmap(scaled, margin.toFloat(), qrTop.toFloat(), null)
        canvas.drawText(url, width / 2f, qrTop + qrSize + 70 + urlPaint.textSize, urlPaint)
        return out
    }
}
