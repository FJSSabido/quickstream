package com.quickstream.app

import android.content.Context
import java.io.File

/** Solo la usa la versión de GitHub (src/github). */
data class AppUpdate(val version: String, val notes: String, val apkUrl: String)

/**
 * En Google Play las actualizaciones las pone la tienda, y prohíbe que la app se actualice
 * por su cuenta: aquí nunca hay ninguna que descargar.
 */
object Updater {
    fun installedVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
    } catch (e: Exception) { "0" }

    suspend fun check(context: Context, force: Boolean): AppUpdate? = null
    fun skip(context: Context, version: String) {}
    suspend fun download(context: Context, update: AppUpdate, progress: (Int) -> Unit): File? = null
    fun canInstall(context: Context): Boolean = false
    fun openInstallPermission(context: Context) {}
    fun takePermissionRequest(context: Context): Boolean = false
    fun install(context: Context, apk: File) {}
}
