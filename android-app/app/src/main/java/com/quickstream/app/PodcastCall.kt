package com.quickstream.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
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
    /** Hay llamada: desde que llamas al primer amigo hasta que cuelgas (ver PodcastCallActivity). */
    val open = MutableStateFlow(false)
    /** A quién se llamó el último, mientras nadie ha entrado aún. */
    var lastCalled = ""
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watch: Job? = null
    /** A quién le está sonando (o está entrando) y hasta cuándo se le espera. */
    private val ringing = mutableMapOf<String, Long>()
    /** (amigo, estado): ringing, offline, accepted, declined, error. */
    val callStatus = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 8)

    fun serverUrl(ctx: Context) = ctx.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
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
        lastCalled = friend.name
        open.value = true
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
        ringing[friend.id] = SystemClock.elapsedRealtime() + 45_000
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
                if (!joining) return // colgaste antes de que contestara el servidor
                if (GuestCall.currentRoom != null) { fail("Ya estás en otra llamada"); return }
                GuestCall.connect(ctx, m.optString("url"), m.optString("token"), podcast = true, host = true) {
                    if (!joining) return@connect
                    GuestCall.publish(front = true, mic = true, camera = false)
                    joining = false
                    active.value = true
                    PodcastRecorder.startMix()
                    val calls = pendingCalls.toList()
                    pendingCalls.clear()
                    calls.forEach { ring(it) }
                }
                // Si se corta del todo la conexión, se sigue grabando con el micro propio: si
                // no, el episodio se llenaría de silencio.
                watch?.cancel()
                watch = scope.launch {
                    var alone: Job? = null
                    var hadFriends = false
                    GuestCall.state.collect { s ->
                        if (open.value && GuestCall.currentRoom == null) { fail(s.error ?: "Se cortó la llamada"); return@collect }
                        if (s.guestCount > 0) { hadFriends = true; alone?.cancel(); alone = null }
                        // Se han ido todos y no le suena a nadie: se cuelga, y vuelve tu micro de siempre.
                        else if (hadFriends && alone == null) alone = launch {
                            delay(5_000)
                            while (ringing.values.any { it > SystemClock.elapsedRealtime() }) delay(500)
                            fail("Ya no queda nadie en la llamada: sigues grabando tú")
                        }
                    }
                }
            }
            "pod-call-status" -> {
                val to = m.optString("to")
                when (m.optString("status")) {
                    "ringing" -> Unit
                    "accepted" -> ringing[to] = SystemClock.elapsedRealtime() + 20_000 // mientras entra
                    else -> ringing.remove(to)
                }
                callStatus.tryEmit(to to m.optString("status"))
            }
            "pod-error" -> {
                Log.w(TAG, "Servidor: ${m.optString("message")}")
                if (active.value) callStatus.tryEmit("" to ("error:" + m.optString("message")))
                else fail(m.optString("message"))
            }
        }
    }

    /** Lo que se enseña por cada aviso de [callStatus]. */
    fun statusText(to: String, status: String): String {
        val name = Friends.nameOf(to) ?: "Tu amigo"
        return when {
            status.startsWith("error:") -> status.removePrefix("error:")
            status == "ringing" -> "🎙️ Sonando en el móvil de $name…"
            status == "accepted" -> "✅ $name entra en tu podcast"
            status == "declined" -> "$name no puede ahora"
            else -> "$name no está disponible ahora"
        }
    }

    private fun fail(message: String) {
        callStatus.tryEmit("" to "error:$message")
        end()
    }

    /** Cuelga (o se acaba el podcast): sale de la sala y vuelve a grabar solo tu micro. */
    fun end() {
        watch?.cancel()
        watch = null
        val wasActive = active.value || joining
        PodcastRecorder.stopMix()
        if (wasActive) Friends.sendRaw(JSONObject().put("type", "pod-leave"))
        if (wasActive && open.value) GuestCall.leave() // también si aún estaba conectando
        active.value = false
        joining = false
        open.value = false
        ringing.clear()
        pendingCalls.clear()
        if (holding) { Friends.release(); holding = false }
    }
}
