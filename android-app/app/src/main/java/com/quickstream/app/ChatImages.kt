package com.quickstream.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max
import kotlin.math.min

/** Una foto lista para mandar al chat: ya reducida, en JPEG y sin datos de la original (ubicación, cámara...). */
class OutgoingImage(val jpeg: ByteArray, val width: Int, val height: Int, val thumb: Bitmap)

/**
 * Fotos del chat: las que se mandan, las que se reciben y las miniaturas de los
 * enlaces. Todas se descargan de nuestro servidor.
 */
object ChatImages {
    private const val MAX_DOWNLOAD = 4 * 1024 * 1024
    private const val MAX_UPLOAD = 2 * 1024 * 1024 // el tope del servidor (MAX_CHAT_IMAGE)
    private const val MAX_SIDE = 1600
    private const val THUMB_PX = 480

    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun cached(url: String): Bitmap? = cache.get(url)

    /** Descarga la foto en pequeño, o null si no se puede. */
    suspend fun load(url: String): Bitmap? =
        cached(url) ?: download(url, THUMB_PX)?.also { cache.put(url, it) }

    /** Descarga la foto a buen tamaño, para verla a pantalla completa. */
    suspend fun loadFull(url: String): Bitmap? = download(url, 1080)

    private suspend fun download(url: String, target: Int): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val bytes = fetch(url) ?: return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                inSampleSize = sampleFor(bounds.outWidth, bounds.outHeight, target)
            })
        } catch (e: Exception) {
            null
        }
    }

    private fun fetch(url: String): ByteArray? {
        if (url.startsWith("file:")) return java.io.File(java.net.URI(url)).readBytes() // las de los amigos
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        return try {
            if (conn.responseCode != 200 || conn.contentLength > MAX_DOWNLOAD) null
            else conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    /** Cuánto se puede reducir sin que el lado corto baje de [target] (ni el largo pase de 2048). */
    private fun sampleFor(width: Int, height: Int, target: Int): Int {
        var sample = 1
        while (min(width, height) / (sample * 2) >= target || max(width, height) / sample > 2048) sample *= 2
        return sample
    }

    /** Prepara una foto de la galería o del portapapeles para mandarla, o null si no se puede leer. */
    suspend fun prepare(context: Context, uri: Uri): OutgoingImage? = withContext(Dispatchers.IO) {
        try {
            val source = decode(context, uri) ?: return@withContext null
            // Sobre blanco: en JPEG lo transparente saldría negro.
            val flat = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(source, 0f, 0f, null) }
            for (quality in listOf(85, 70, 50, 30)) {
                val out = ByteArrayOutputStream()
                flat.compress(Bitmap.CompressFormat.JPEG, quality, out)
                if (out.size() <= MAX_UPLOAD) {
                    // Solo se guarda una miniatura: puede haber varias fotos elegidas a la vez.
                    val thumb = ThumbnailUtils.extractThumbnail(flat, 160, 160)
                    return@withContext OutgoingImage(out.toByteArray(), flat.width, flat.height, thumb)
                }
            }
            null
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    /** Abre la foto derecha (las cámaras guardan el giro aparte) y con el lado largo como mucho en [MAX_SIDE]. */
    private fun decode(context: Context, uri: Uri): Bitmap? {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val scale = MAX_SIDE.toFloat() / max(info.size.width, info.size.height)
                if (scale < 1f) decoder.setTargetSize(
                    max(1, (info.size.width * scale).toInt()), max(1, (info.size.height * scale).toInt())
                )
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val raw = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val degrees = try {
            resolver.openInputStream(uri)?.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        } catch (e: Exception) { 0f }
        val scale = min(1f, MAX_SIDE.toFloat() / max(raw.width, raw.height))
        val matrix = Matrix().apply { postScale(scale, scale); postRotate(degrees) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
    }
}
