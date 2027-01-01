package com.quickstream.app

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Las fotos y los audios de las conversaciones con amigos. Se guardan en este móvil: el
 * servidor solo los tiene de paso, hasta que el otro móvil los descarga.
 */
object FriendFiles {
    private const val MAX_BYTES = 9L * 1024 * 1024 // algo más que el tope del servidor (friend-files.js)
    private val ID_RE = Regex("^[0-9a-f]{32}$")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val downloading = mutableSetOf<String>() // solo desde el hilo principal

    private const val CONTEXT = "file"

    fun isValidId(id: String) = ID_RE.matches(id)

    private fun file(context: Context, id: String) = File(File(context.filesDir, "friend-files").apply { mkdirs() }, id)

    /** Dirección del archivo en este móvil, para enseñarlo o reproducirlo. */
    fun localUrl(context: Context, id: String): String = file(context, id).toURI().toString()

    /** Cifra con [key] un archivo para [to], lo sube y se queda una copia sin cifrar. Devuelve su id. */
    suspend fun upload(context: Context, base: String, secret: String, to: String, key: ByteArray, data: ByteArray, what: String): String {
        val sealed = withContext(Dispatchers.Default) { FriendCrypto.seal(key, CONTEXT, data) }
        val id = ChatFiles.post(
            base.trim().removeSuffix("/") + "/friend-file",
            mapOf("X-QuickStream-User" to secret, "X-QuickStream-To" to to, "X-QuickStream-Encrypted" to "1"),
            "application/octet-stream", sealed, what
        )
        if (!isValidId(id)) throw ChatUploadException("No se pudo enviar $what. Inténtalo otra vez.")
        return withContext(Dispatchers.IO) {
            try { file(context, id).writeBytes(data) } catch (e: java.io.IOException) {
                throw ChatUploadException("No queda espacio en el móvil para guardar $what.")
            }
            id
        }
    }

    /**
     * Descarga un archivo recibido. [done]: true si ya está en el móvil, false si el
     * servidor ya no lo tiene o no se puede descifrar. [key]: su clave, o "" si vino sin
     * cifrar (de una versión antigua). Si falla la conexión no avisa: se volverá a intentar.
     */
    fun fetch(context: Context, base: String, secret: String, id: String, key: String, done: (Boolean) -> Unit) {
        if (!isValidId(id) || !downloading.add(id)) return
        scope.launch {
            val ok = withContext(Dispatchers.IO) { download(base, secret, id, key, file(context, id)) }
            downloading -= id
            if (ok != null) done(ok)
        }
    }

    private fun download(base: String, secret: String, id: String, key: String, target: File): Boolean? {
        if (target.exists()) return true
        val tmp = File(target.path + ".tmp")
        return try {
            val conn = URL(base.trim().removeSuffix("/") + "/friend-file/" + id).openConnection() as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("X-QuickStream-User", secret)
            try {
                when {
                    conn.responseCode == 404 || conn.contentLengthLong > MAX_BYTES -> false
                    conn.responseCode != 200 -> null
                    else -> {
                        val expected = conn.contentLengthLong
                        conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                        if (expected >= 0 && tmp.length() != expected) return null
                        if (key.isNotEmpty()) {
                            val plain = try { FriendCrypto.open(FriendCrypto.decode(key), CONTEXT, tmp.readBytes()) } catch (e: IllegalArgumentException) { null }
                            tmp.writeBytes(plain ?: return false)
                        }
                        if (tmp.renameTo(target)) true else null
                    }
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: java.io.IOException) {
            null
        } finally {
            tmp.delete()
        }
    }

    fun delete(context: Context, ids: List<String>) {
        ids.filter { isValidId(it) }.forEach { file(context, it).delete() }
    }
}
