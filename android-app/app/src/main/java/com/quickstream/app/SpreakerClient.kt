package com.quickstream.app

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom

/**
 * Publicar episodios en Spreaker, que los reparte solo a Spotify (y a Apple Podcasts,
 * iHeartRadio…). La cuenta se conecta una vez a través de nuestro servidor, que guarda
 * la clave secreta de la app; después el audio va directo del móvil a Spreaker.
 */
object SpreakerClient {

    private const val PREFS = "spreaker"
    private const val API = "https://api.spreaker.com/v2"
    private const val DEFAULT_SERVER_URL = "https://camstream-9ynp.onrender.com"
    const val SIGNUP_URL = "https://www.spreaker.com/signup"
    const val HOME_URL = "https://www.spreaker.com/"
    private val SPOTIFY_SHOW = Regex("""https://open\.spotify\.com/(?:intl-[a-zA-Z-]+/)?show/([A-Za-z0-9]+)""")

    /**
     * Tamaño máximo de archivo que se suele dar para Spreaker (300 MB). Spreaker no lo
     * publica oficialmente, así que solo se usa para avisar, no para impedir la subida.
     * A 128 kbps son unas 5 horas de audio.
     */
    const val MAX_UPLOAD_BYTES = 300L * 1024 * 1024

    fun mayBeTooLarge(audio: File) = audio.length() > MAX_UPLOAD_BYTES

    data class Show(val id: Long, val title: String)
    data class Published(val episodeId: Long, val url: String)

    class AuthException(message: String) : IOException(message)
    class NotFoundException(message: String) : IOException(message)
    /** Demasiadas peticiones seguidas: Spreaker bloquea la conexión un rato. */
    class RateLimitException(message: String) : IOException(message)
    /** Spreaker rechaza el archivo por grande. */
    class TooLargeException(message: String) : IOException(message)

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun serverUrl(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
            .getString("serverUrl", null)?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL

    fun isConnected(ctx: Context) = prefs(ctx).getString("access_token", null) != null

    fun show(ctx: Context): Show? = prefs(ctx).let { p ->
        val id = p.getLong("show_id", 0)
        if (id == 0L) null else Show(id, p.getString("show_title", "") ?: "")
    }

    fun setShow(ctx: Context, s: Show) {
        prefs(ctx).edit().putLong("show_id", s.id).putString("show_title", s.title).apply()
    }

    // Enlace del programa en Spotify: Spreaker no lo da por su API, así que se guarda
    // a mano una vez. Va aparte para que no se pierda al desconectar.
    private fun links(ctx: Context) = ctx.applicationContext.getSharedPreferences("spreaker_links", Context.MODE_PRIVATE)

    fun spotifyUrl(ctx: Context): String? = show(ctx)?.let { links(ctx).getString("spotify_${it.id}", null) }

    /** Guarda el enlace si es de un programa de Spotify; devuelve false si no lo parece. */
    fun setSpotifyUrl(ctx: Context, text: String): Boolean {
        val s = show(ctx) ?: return false
        val id = SPOTIFY_SHOW.find(text)?.groupValues?.get(1) ?: return false
        links(ctx).edit().putString("spotify_${s.id}", "https://open.spotify.com/show/$id").apply()
        return true
    }

    fun looksLikeSpotifyShow(text: String) = SPOTIFY_SHOW.containsMatchIn(text)

    fun disconnect(ctx: Context) {
        prefs(ctx).edit().clear().apply()
    }

    // ------------------------------------------------------------------------
    // Conectar la cuenta

    /** Dirección que abre el navegador para dar permiso. Guarda un código para comprobar la vuelta. */
    fun loginUri(ctx: Context): Uri {
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val state = android.util.Base64.encodeToString(
            bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
        )
        // Secreto que no sale del móvil: a la vuelta solo llega un código de un
        // solo uso, y los tokens solo se dan a quien presente este secreto. Así,
        // otra app que se haga pasar por quickstream:// no puede quedárselos.
        val verifier = b64url(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val challenge = b64url(java.security.MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        prefs(ctx).edit().putString("pending_state", state).putString("pending_verifier", verifier).apply()
        return Uri.parse("${serverUrl(ctx)}/spreaker/login").buildUpon()
            .appendQueryParameter("state", state)
            .appendQueryParameter("challenge", challenge).build()
    }

    private fun b64url(bytes: ByteArray): String = android.util.Base64.encodeToString(
        bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
    )

    /** Cambia el código de un solo uso por los tokens (llamada de red: fuera del hilo principal). */
    private fun exchange(ctx: Context, code: String, verifier: String): JSONObject? = try {
        val c = URL("${serverUrl(ctx)}/spreaker/exchange").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 60_000
        c.readTimeout = 60_000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use {
            it.write(JSONObject().put("code", code).put("verifier", verifier).toString().toByteArray())
        }
        if (c.responseCode == 200) JSONObject(c.inputStream.bufferedReader().readText()) else null
    } catch (x: Exception) { null }

    /**
     * La vuelta del navegador (quickstream://spreaker#...). Devuelve null si ha ido bien,
     * o el motivo del fallo para enseñarlo. Hace una llamada de red: no llamar desde el
     * hilo principal.
     */
    fun handleReturn(ctx: Context, uri: Uri): String? {
        val p = prefs(ctx)
        val fields = Uri.parse("x://x?" + (uri.encodedFragment ?: ""))
        val state = fields.getQueryParameter("state")
        val expected = p.getString("pending_state", null)
        if (expected == null || state != expected) return "La conexión con Spreaker ha caducado. Vuelve a intentarlo."
        val verifier = p.getString("pending_verifier", null)
        p.edit().remove("pending_state").remove("pending_verifier").apply()
        fields.getQueryParameter("error")?.let { err ->
            return when (err) {
                "access_denied", "denied" -> "No se dio permiso en Spreaker."
                "not_configured" -> "El servidor de QuickStream aún no está preparado para Spreaker."
                "expired" -> "La conexión con Spreaker ha caducado. Vuelve a intentarlo."
                "busy" -> "El servidor de QuickStream está ocupado. Vuelve a intentarlo en un rato."
                else -> "Spreaker no ha dejado conectar la cuenta. Vuelve a intentarlo."
            }
        }
        // Solo se acepta el código de un solo uso. Los tokens sueltos en el enlace
        // (como hacían versiones antiguas del servidor) se ignoran: otra app que
        // registre quickstream:// podría haberlos visto o colado.
        val code = fields.getQueryParameter("code")
            ?: return "Spreaker no ha devuelto la clave. Vuelve a intentarlo."
        val j = verifier?.let { exchange(ctx, code, it) }
            ?: return "Spreaker no ha devuelto la clave. Vuelve a intentarlo."
        val access = j.optString("access_token").ifBlank { null }
            ?: return "Spreaker no ha devuelto la clave. Vuelve a intentarlo."
        saveTokens(ctx, access, j.optString("refresh_token"), j.optLong("expires_in"))
        return null
    }

    private fun saveTokens(ctx: Context, access: String, refresh: String, expiresIn: Long) {
        val e = prefs(ctx).edit().putString("access_token", access)
        if (refresh.isNotBlank()) e.putString("refresh_token", refresh)
        e.putLong("expires_at", if (expiresIn > 0) System.currentTimeMillis() + expiresIn * 1000 else 0)
        e.apply()
    }

    /** Pide una clave nueva al servidor con la de renovación. */
    private fun refresh(ctx: Context): Boolean {
        val refreshToken = prefs(ctx).getString("refresh_token", null) ?: return false
        return try {
            val c = URL("${serverUrl(ctx)}/spreaker/refresh").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 60_000 // el servidor gratuito puede tardar en despertar
            c.readTimeout = 60_000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(JSONObject().put("refresh_token", refreshToken).toString().toByteArray()) }
            if (c.responseCode != 200) return false
            val j = JSONObject(c.inputStream.bufferedReader().readText())
            saveTokens(ctx, j.getString("access_token"), j.optString("refresh_token"), j.optLong("expires_in"))
            true
        } catch (x: Exception) { false }
    }

    private fun token(ctx: Context): String {
        val p = prefs(ctx)
        val expiresAt = p.getLong("expires_at", 0)
        if (expiresAt in 1..(System.currentTimeMillis() + 60_000)) refresh(ctx)
        return p.getString("access_token", null) ?: throw AuthException("Cuenta de Spreaker sin conectar")
    }

    /** Hace la petición; si la clave ya no vale, la renueva una vez y lo reintenta. */
    private fun <T> withAuth(ctx: Context, call: (String) -> T): T = try {
        call(token(ctx))
    } catch (x: AuthException) {
        if (!refresh(ctx)) {
            disconnect(ctx)
            throw AuthException("Hay que volver a conectar la cuenta de Spreaker")
        }
        call(token(ctx))
    }

    private fun read(c: HttpURLConnection): JSONObject {
        val code = c.responseCode
        if (code == 401 || code == 403) throw AuthException("Spreaker no acepta la clave ($code)")
        if (code == 404) throw NotFoundException("Spreaker no lo encuentra")
        if (code == 429) throw RateLimitException("Spreaker pide esperar ($code)")
        if (code == 413) throw TooLargeException("Spreaker no acepta archivos tan grandes ($code)")
        val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
        if (code !in 200..299) {
            val msg = try {
                JSONObject(body).optJSONObject("response")?.optJSONObject("error")?.optString("messages")
            } catch (x: Exception) { null }
            throw IOException("Spreaker respondió $code${if (msg.isNullOrBlank()) "" else ": $msg"}")
        }
        return JSONObject(body).optJSONObject("response") ?: JSONObject()
    }

    private fun get(ctx: Context, path: String): JSONObject = withAuth(ctx) { t ->
        val c = URL(API + path).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 30_000
        c.setRequestProperty("Authorization", "Bearer $t")
        read(c)
    }

    /** Los programas de la cuenta conectada. */
    fun shows(ctx: Context): List<Show> {
        val userId = get(ctx, "/me").getJSONObject("user").getLong("user_id")
        val items = get(ctx, "/users/$userId/shows?limit=100").optJSONArray("items") ?: return emptyList()
        return (0 until items.length()).map { i ->
            val s = items.getJSONObject(i)
            Show(s.getLong("show_id"), s.optString("title"))
        }
    }

    /**
     * Vuelve a leer el programa elegido en Spreaker, por si le han cambiado el nombre allí.
     * Si ya no existe, lo olvida y devuelve null.
     */
    fun refreshShow(ctx: Context): Show? {
        val s = show(ctx) ?: return null
        return try {
            val j = get(ctx, "/shows/${s.id}").getJSONObject("show")
            Show(s.id, j.optString("title").ifBlank { s.title }).also { setShow(ctx, it) }
        } catch (x: NotFoundException) {
            prefs(ctx).edit().remove("show_id").remove("show_title").apply()
            null
        }
    }

    // ------------------------------------------------------------------------
    // Publicar

    /** Sube el audio con su título y descripción. Spreaker lo publica en cuanto lo procesa. */
    fun publish(ctx: Context, showId: Long, audio: File, fileName: String, title: String,
                description: String, onProgress: (Float) -> Unit): Published = withAuth(ctx) { t ->
        val boundary = "QuickStream" + System.nanoTime()
        fun field(name: String, value: String) =
            "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray()
        val head = field("title", title.take(140)) +
            (if (description.isNotBlank()) field("description", description) else ByteArray(0)) +
            ("--$boundary\r\nContent-Disposition: form-data; name=\"media_file\"; filename=\"" +
                fileName.replace("\"", "") + "\"\r\nContent-Type: audio/mp4\r\n\r\n").toByteArray()
        val tail = "\r\n--$boundary--\r\n".toByteArray()
        val total = head.size + audio.length() + tail.size

        val c = URL("$API/shows/$showId/episodes").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 30_000
        c.readTimeout = 180_000 // Spreaker contesta cuando ha recibido y comprobado el archivo
        c.setFixedLengthStreamingMode(total)
        c.setRequestProperty("Authorization", "Bearer $t")
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        DataOutputStream(c.outputStream).use { out ->
            out.write(head)
            val buf = ByteArray(64 * 1024)
            var sent = 0L
            audio.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    sent += n
                    onProgress(sent.toFloat() / audio.length())
                }
            }
            out.write(tail)
        }
        val ep = read(c).getJSONObject("episode")
        Published(ep.getLong("episode_id"), ep.optString("site_url"))
    }
}
