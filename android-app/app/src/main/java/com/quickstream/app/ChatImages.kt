package com.quickstream.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Miniaturas de las previsualizaciones de enlaces del chat. Las sirve nuestro
 * servidor, así que el móvil no se conecta con la web enlazada.
 */
object ChatImages {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val TARGET_PX = 240 // de sobra para la miniatura, aunque la foto sea enorme

    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun cached(url: String): Bitmap? = cache.get(url)

    /** Descarga la foto reducida, o null si no se puede. */
    suspend fun load(url: String): Bitmap? = cached(url) ?: withContext(Dispatchers.IO) {
        try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            val bytes = try {
                if (conn.responseCode != 200 || conn.contentLength > MAX_BYTES) return@withContext null
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            var sample = 1
            while (minOf(options.outWidth, options.outHeight) / (sample * 2) >= TARGET_PX ||
                maxOf(options.outWidth, options.outHeight) / sample > 2048) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?.also { cache.put(url, it) }
        } catch (e: Exception) {
            null
        }
    }
}
