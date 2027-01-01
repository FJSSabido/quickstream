package com.quickstream.app

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/**
 * Lo que Google Play pide a una app con chat y llamadas: bloquear, denunciar y borrar los
 * datos propios. Los botones solo salen en la versión de Play (BuildConfig.PLAY).
 */
object Safety {
    private const val KEY_BLOCKED = "blockedPeople" // código de amigo -> nombre
    private const val KEY_TERMS = "termsAccepted"
    private lateinit var app: Context
    private val prefs get() = app.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)

    /** Personas bloqueadas: código de amigo -> nombre. */
    val blocked = MutableStateFlow<Map<String, String>>(emptyMap())

    fun init(context: Context) {
        app = context.applicationContext
        blocked.value = try {
            val o = JSONObject(prefs.getString(KEY_BLOCKED, "{}")!!)
            o.keys().asSequence().associateWith { o.optString(it) }
        } catch (e: Exception) { emptyMap() }
    }

    fun isBlocked(id: String) = blocked.value.containsKey(id)

    /** Deja de ser tu amigo y sus peticiones ya no te llegan (sin ser amigos no puede llamar ni escribir). */
    fun block(id: String, name: String) {
        if (!Friends.isValidId(id)) return
        save(blocked.value + (id to name))
        Friends.remove(id)
    }

    fun unblock(id: String) = save(blocked.value - id)

    private fun save(map: Map<String, String>) {
        blocked.value = map
        prefs.edit().putString(KEY_BLOCKED, JSONObject(map).toString()).apply()
    }

    var termsAccepted: Boolean
        get() = prefs.getBoolean(KEY_TERMS, false)
        set(v) { prefs.edit().putBoolean(KEY_TERMS, v).apply() }

    /** Un mensaje de alguien a quien se ha ocultado en este chat. */
    fun masked(m: ChatMessage) =
        m.copy(text = "🚫 Mensaje oculto", reply = null, preview = null, image = null, audio = null, reactions = emptyList())

    /** Manda una denuncia. [id]: su código de amigo, si se sabe. False si no consta que haya llegado. */
    suspend fun report(id: String, name: String, reason: String, content: String): Boolean =
        Friends.request(JSONObject().put("type", "report").put("target", id).put("name", name.take(40))
            .put("reason", reason).put("content", content.take(500)), "report-ok") != null

    /**
     * Borra lo tuyo del servidor, te quita de las listas de tus amigos y vacía la app, que se
     * cierra. False si el servidor no contesta: entonces no se toca nada.
     */
    suspend fun deleteEverything(): Boolean {
        val friends = org.json.JSONArray()
        Friends.friends.value.forEach { friends.put(it.id) }
        Friends.request(JSONObject().put("type", "forget-me").put("friends", friends), "forgotten") ?: return false
        return app.getSystemService(ActivityManager::class.java).clearApplicationUserData()
    }
}

/**
 * Desde Android 15, una app preparada para él se dibuja también debajo de las barras del
 * sistema, del teclado y del hueco de la cámara. Aquí se les deja su sitio en todas las
 * pantallas; con las barras escondidas, el hueco desaparece solo.
 */
object SystemBars {
    fun watch(app: Application) {
        if (Build.VERSION.SDK_INT < 35 || app.applicationInfo.targetSdkVersion < 35) return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
                val content = activity.findViewById<View>(android.R.id.content) ?: return
                ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
                    val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                        WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
                    v.setPadding(i.left, i.top, i.right, i.bottom)
                    WindowInsetsCompat.CONSUMED
                }
                ViewCompat.requestApplyInsets(content)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}
