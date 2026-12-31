package com.quickstream.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * El código de amigo de quienes están contigo en la llamada, para poder añadirles desde su
 * imagen. Lo da el servidor, y solo a quien está dentro. Quien entra desde el navegador no
 * tiene: la web no tiene amigos.
 */
object CallPeople {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** Identidad en la llamada -> código de amigo. */
    val ids = MutableStateFlow<Map<String, String>>(emptyMap())
    private var asked: Set<String> = emptySet()
    private var session = 0

    /** Han cambiado los que están en [room] (la sala de QuickStream): se pregunta por los nuevos. */
    fun update(context: Context, room: String, identities: Set<String>) {
        if (room.isEmpty() || (identities - asked).isEmpty()) return
        asked = asked + identities
        val s = session
        val base = PodcastCall.serverUrl(context).trim().trimEnd('/')
        scope.launch {
            for (attempt in 0 until 3) {
                val people = withContext(Dispatchers.IO) { fetch(base, room) }
                if (s != session) return@launch
                if (people != null) { ids.value = ids.value + people; return@launch }
                delay(5000L * (attempt + 1))
            }
        }
    }

    fun clear() { session++; asked = emptySet(); ids.value = emptyMap() }

    private fun fetch(base: String, room: String): Map<String, String>? = try {
        val conn = URL("$base/livekit/people").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 10000
        conn.readTimeout = 10000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(JSONObject().put("room", room).put("from", Friends.mySecret).toString().toByteArray()) }
        if (conn.responseCode != 200) null else {
            val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optJSONObject("people") ?: JSONObject()
            o.keys().asSequence().associateWith { o.optString(it) }.filterValues { Friends.isValidId(it) && it != Friends.myId }
        }
    } catch (e: Exception) { null }
}

/** «👤 Añadir amigo» en la imagen de alguien de la llamada, o «👋 Aceptar amistad» si te lo ha pedido. */
@SuppressLint("ViewConstructor")
class AddFriendButton(context: Context) : TextView(context) {
    init {
        val d = resources.displayMetrics.density
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13f)
        gravity = Gravity.CENTER
        maxLines = 1
        minHeight = (36 * d).toInt()
        setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
        visibility = GONE
    }

    /** Se ve solo si [t] usa la app y aún no sois amigos. */
    fun sync(t: GuestTile, activity: AppCompatActivity?) {
        val id = CallPeople.ids.value[t.identity]
        if (activity == null || t.isLocal || id == null || Friends.nameOf(id) != null) { visibility = GONE; return }
        val name = plainName(t.name)
        val request = Friends.requests.value.firstOrNull { it.id == id }
        visibility = VISIBLE
        text = if (request != null) "👋 Aceptar amistad" else "👤 Añadir amigo"
        contentDescription = if (request != null) "Contestar a la petición de amistad de $name" else "Añadir a $name a tus amigos"
        setTextColor(ContextCompat.getColor(context, if (request != null) R.color.state_on_text else R.color.text_primary))
        background = GradientDrawable().apply {
            cornerRadius = 18 * resources.displayMetrics.density
            setColor(if (request != null) ContextCompat.getColor(context, R.color.state_on) else 0xB30B0616.toInt())
        }
        setOnClickListener {
            if (request != null) FriendsDialog.showRequest(activity, request) { } else FriendsDialog.confirmAdd(activity, id, name)
        }
    }

    companion object {
        /** Sin los iconos de expulsiones que el servidor pone delante (🙏2 🔗1). */
        fun plainName(name: String): String = name.replace(Regex("^(?:(?:🙏|🔗)\\d*\\s*)+"), "")
    }
}
