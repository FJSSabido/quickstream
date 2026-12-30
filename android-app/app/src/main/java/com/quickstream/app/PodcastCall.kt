package com.quickstream.app

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/**
 * Podcast con amigos (lado de quien graba). Mientras grabas un podcast puedes llamar
 * a amigos: el servidor abre tu sala de podcast en LiveKit ("pod-<tu código>", solo
 * audio), entras tú con tu micro y los amigos que acepten entran con el suyo. Lo que
 * se graba pasa a ser la mezcla de todos (ver PodcastRecorder.startMix).
 *
 * Los avisos van por la conexión de amigos (Friends), que se mantiene abierta
 * mientras dura la conversación aunque la app no esté a la vista.
 */
@SuppressLint("StaticFieldLeak") // solo el contexto de la aplicación
object PodcastCall {
    private const val TAG = "PodcastCall"
    private const val DEFAULT_SERVER_URL = "https://camstream-9ynp.onrender.com"

    private var appContext: Context? = null
    private var holding = false
    private var joining = false
    private val pendingCalls = mutableListOf<Friend>()

    /** Dentro de la sala del podcast (con o sin amigos todavía). */
    val active = MutableStateFlow(false)
    /** (amigo, estado): ringing, offline, accepted, declined, error. */
    val callStatus = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 8)

    private fun serverUrl(ctx: Context) = ctx.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
        .getString("serverUrl", null)?.trim()?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL

    /** Llama a un amigo a tu podcast (abre la sala si hace falta). Solo grabando y sin emitir. */
    fun callFriend(context: Context, friend: Friend): String? {
        if (PodcastRecorder.state.value.status == PodcastStatus.IDLE) return "Empieza a grabar el podcast para invitar a amigos"
        if (BroadcastEngine.stateFlow.value.isRunning) return "Mientras emites no se puede invitar al podcast"
        val ctx = context.applicationContext
        appContext = ctx
        Friends.init(ctx)
        if (!holding) { Friends.acquire(serverUrl(ctx)); holding = true }
        Friends.serverListener = { m -> onServer(m) }
        if (active.value) { ring(friend); return null }
        pendingCalls.removeAll { it.id == friend.id }
        pendingCalls += friend
        if (!joining) {
            joining = true
            Friends.sendRaw(JSONObject().put("type", "pod-join").put("name", Friends.myName.ifEmpty { "Anfitrión" }))
        }
        return null
    }

    private fun ring(friend: Friend) {
        val callId = java.util.UUID.randomUUID().toString().take(12)
        Friends.sendRaw(
            JSONObject().put("type", "pod-call").put("to", friend.id).put("callId", callId)
                .put("name", Friends.myName.ifEmpty { "Un amigo" }).put("push", friend.push)
        )
        Profile.callMade()
    }

    /** Expulsa a alguien de tu podcast. */
    fun expel(identity: String) = Friends.sendRaw(JSONObject().put("type", "pod-expel").put("identity", identity))

    private fun onServer(m: JSONObject) {
        when (m.optString("type")) {
            "pod-token" -> {
                val ctx = appContext ?: return
                if (GuestCall.currentRoom != null) { joining = false; return }
                GuestCall.connect(ctx, m.optString("url"), m.optString("token")) {
                    GuestCall.publish(front = true, mic = true, camera = false)
                    joining = false
                    active.value = true
                    PodcastRecorder.startMix()
                    val calls = pendingCalls.toList()
                    pendingCalls.clear()
                    calls.forEach { ring(it) }
                }
            }
            "pod-call-status" -> callStatus.tryEmit(m.optString("to") to m.optString("status"))
            "pod-error" -> {
                joining = false
                Log.w(TAG, "Servidor: ${m.optString("message")}")
                callStatus.tryEmit("" to ("error:" + m.optString("message")))
            }
        }
    }

    /** Se acaba el podcast: sale de la sala y vuelve a grabar solo tu micro. */
    fun end() {
        val wasActive = active.value || joining
        PodcastRecorder.stopMix()
        if (wasActive) Friends.sendRaw(JSONObject().put("type", "pod-leave"))
        if (active.value) GuestCall.leave()
        active.value = false
        joining = false
        pendingCalls.clear()
        if (holding) { Friends.release(); holding = false }
    }
}
