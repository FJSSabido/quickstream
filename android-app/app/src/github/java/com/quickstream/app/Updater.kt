package com.quickstream.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Versión publicada en GitHub más nueva que la instalada. */
data class AppUpdate(val version: String, val notes: String, val apkUrl: String)

/**
 * Actualizaciones de la app. QuickStream no está en Play Store: las versiones se
 * publican como «releases» de GitHub (con QuickStream.apk). Al abrir la app se mira,
 * como mucho cada pocas horas, si hay una más nueva; si la hay se ofrece, se descarga
 * aquí mismo y se abre el instalador de Android (que siempre pide confirmar: una app
 * de fuera de Play Store no puede instalarse sola en silencio).
 */
object Updater {
    private const val TAG = "Updater"
    private const val LATEST = "https://api.github.com/repos/FJSSabido/quickstream/releases/latest"
    private const val KEY_LAST_CHECK = "updateLastCheck"
    private const val KEY_SKIPPED = "updateSkipped"
    private const val KEY_PERMISSION_ASKED = "updatePermissionAsked"
    private const val PERMISSION_WAIT_MS = 15 * 60 * 1000L
    private const val CHECK_EVERY_MS = 6 * 60 * 60 * 1000L

    fun installedVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
    } catch (e: Exception) { "0" }

    /** "1.32" < "1.33" < "1.100": se comparan los números de uno en uno. */
    fun isNewer(remote: String, local: String): Boolean {
        val r = remote.trim().removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        val l = local.trim().removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    /**
     * Mira si hay una versión nueva. Con [force] (botón «Buscar actualizaciones») no
     * respeta la espera entre comprobaciones ni la versión que se dejó para más tarde.
     */
    suspend fun check(context: Context, force: Boolean): AppUpdate? = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong(KEY_LAST_CHECK, 0L) < CHECK_EVERY_MS) return@withContext null
        try {
            val conn = URL(LATEST).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "QuickStream-Android")
            if (conn.responseCode !in 200..299) return@withContext null
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            prefs.edit().putLong(KEY_LAST_CHECK, now).apply()
            val version = json.optString("tag_name").removePrefix("v")
            if (!isNewer(version, installedVersion(context))) return@withContext null
            if (!force && prefs.getString(KEY_SKIPPED, null) == version) return@withContext null
            val assets = json.optJSONArray("assets")
            var apk = ""
            for (i in 0 until (assets?.length() ?: 0)) {
                val a = assets!!.optJSONObject(i)
                if (a.optString("name").endsWith(".apk")) { apk = a.optString("browser_download_url"); break }
            }
            if (apk.isEmpty()) return@withContext null
            AppUpdate(version, json.optString("body").replace("**", "").trim(), apk)
        } catch (e: Exception) {
            Log.i(TAG, "No se pudo mirar si hay versión nueva: ${e.message}")
            null
        }
    }

    /** «Ahora no»: no se vuelve a ofrecer esta versión al abrir la app. */
    fun skip(context: Context, version: String) {
        context.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
            .edit().putString(KEY_SKIPPED, version).apply()
    }

    /** Descarga el APK a la caché, informando del avance (0..100, o -1 si no se sabe). */
    suspend fun download(context: Context, update: AppUpdate, progress: (Int) -> Unit): File? =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "shared").apply { mkdirs() }
            val out = File(dir, "QuickStream-${update.version}.apk")
            try {
                var url = URL(update.apkUrl)
                var conn: HttpURLConnection
                var hops = 0
                // GitHub redirige el archivo a su almacenamiento: se sigue a mano.
                while (true) {
                    conn = url.openConnection() as HttpURLConnection
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 15000
                    conn.readTimeout = 30000
                    conn.setRequestProperty("User-Agent", "QuickStream-Android")
                    val code = conn.responseCode
                    if (code in 300..399 && hops < 5) {
                        url = URL(url, conn.getHeaderField("Location")); hops++; conn.disconnect(); continue
                    }
                    if (code !in 200..299) return@withContext null
                    break
                }
                val total = conn.contentLengthLong
                var done = 0L
                var lastPct = -2
                conn.inputStream.use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            done += n
                            val pct = if (total > 0) (done * 100 / total).toInt() else -1
                            if (pct != lastPct) { lastPct = pct; withContext(Dispatchers.Main) { progress(pct) } }
                        }
                    }
                }
                if (total > 0 && done != total) { out.delete(); return@withContext null }
                out
            } catch (e: Exception) {
                Log.w(TAG, "Fallo al descargar la versión nueva", e)
                out.delete()
                null
            }
        }

    /** ¿Puede esta app abrir el instalador? (Android 8+ lo pide una vez por app.) */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    /**
     * Abre los ajustes del permiso. Se apunta en disco, porque al concederlo Android
     * puede cerrar la app: al volver, [takePermissionRequest] dice que hay que seguir.
     */
    fun openInstallPermission(context: Context) {
        context.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
            .edit().putLong(KEY_PERMISSION_ASKED, System.currentTimeMillis()).commit()
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** ¿Se vuelve de pedir el permiso hace un momento? Solo lo dice una vez. */
    fun takePermissionRequest(context: Context): Boolean {
        val prefs = context.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
        val at = prefs.getLong(KEY_PERMISSION_ASKED, 0L)
        if (at == 0L) return false
        prefs.edit().remove(KEY_PERMISSION_ASKED).apply()
        return System.currentTimeMillis() - at in 0..PERMISSION_WAIT_MS
    }

    /** Abre el instalador de Android con el APK descargado (se actualiza encima, sin perder datos). */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
