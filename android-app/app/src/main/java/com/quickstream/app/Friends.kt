package com.quickstream.app

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.SecureRandom

private const val TAG = "Friends"

/**
 * [push]: su dirección de Firebase, para llamarle aunque tenga la app cerrada.
 * [muted]: silenciado, sus llamadas no suenan (se rechazan solas).
 */
data class Friend(val id: String, val name: String, val push: String = "", val muted: Boolean = false)

/** Un mensaje con un amigo. [mine]: lo escribiste tú. [status]: waiting (falta la clave de tu amigo), sending, queued (esperando a que se conecte), delivered. */
data class FriendMessage(
    val msgId: String,
    val mine: Boolean,
    val text: String,
    val at: Long,
    val status: String = "",
    val file: FriendFile? = null,
    val reply: FriendReply? = null,
    val myReaction: String = "",
    val theirReaction: String = "",
    /** Cuándo reaccionó: una reacción puede llegar dos veces y desordenada. */
    val theirReactionAt: Long = 0,
    /** Llegó sin cifrar, de una versión antigua. */
    val plain: Boolean = false,
) {
    /** En una línea, para los avisos y para las versiones sin fotos ni audios. */
    val summary: String get() = when {
        file == null -> text
        file.isImage -> "📷 " + text.ifEmpty { "Foto" }
        else -> "🎤 Audio (${audioTime(file.seconds)})"
    }
}

/** Foto o audio de un mensaje (ver [FriendFiles]). [pending]: aún no se ha descargado. [key]: con qué está cifrado en el servidor. */
data class FriendFile(
    val id: String, val isImage: Boolean, val width: Int = 1, val height: Int = 1, val seconds: Int = 1,
    val pending: Boolean = false, val key: String = "",
)

/** El mensaje al que se responde. [mine]: lo escribiste tú. */
data class FriendReply(val id: String, val mine: Boolean, val text: String)

/** Alguien te ha añadido y espera que aceptes ser su amigo. */
data class FriendRequest(val id: String, val name: String)

/** Estado de una llamada hecha como invitado: ringing, offline, accepted, declined o error (con [message]). */
data class GuestCallStatus(val to: String, val status: String, val message: String)

/** Llamada entrante de un amigo para salir en su directo. */
data class IncomingCall(
    val callId: String,
    val room: String,
    val code: String,
    val fromId: String,
    val fromName: String,
    /** "live": salir en su directo; "podcast": hablar en su podcast (solo audio). */
    val kind: String = "live",
    /** Llamada privada: solo os veis quien llama y sus invitados. */
    val priv: Boolean = false,
    /** Te llama alguien que está invitado, no quien emite o graba. */
    val fromGuest: Boolean = false,
)

/**
 * Amigos y llamadas directas, sin cuentas ni registro.
 *
 * Cada móvil genera una vez un secreto aleatorio; su identidad son 12 letras
 * sacadas de él (la misma cuenta que userIdFromSecret en server.js). Los amigos se
 * guardan solo en este móvil. Mientras la app está abierta, una conexión con el
 * servidor le dice quién de tus amigos está conectado y le trae las llamadas.
 * Solo suenan las llamadas de gente que tienes en tu lista.
 */
@SuppressLint("StaticFieldLeak") // solo guarda el contexto de la aplicación
object Friends {
    private const val PREFS = "quickstream_prefs"
    private const val KEY_SECRET = "userSecret"
    private const val KEY_NAME = "myName"
    private const val KEY_FRIENDS = "friends"
    private const val KEY_PUSH = "pushToken"
    private const val KEY_CHANNEL = "pushChannel"
    const val CHANNEL_CALLS = "quickstream_llamadas"
    const val NOTIF_CALL = 4711
    const val CHANNEL_MESSAGES = "quickstream_mensajes"
    const val MAX_TEXT = 2000
    private const val MAX_SAVED = 300
    private const val KEY_UNREAD = "friendUnread"
    private val ID_RE = Regex("^[a-km-np-z2-9]{12}$")

    private var appContext: Context? = null
    private lateinit var prefs: SharedPreferences
    private val main = Handler(Looper.getMainLooper())

    val friends = MutableStateFlow<List<Friend>>(emptyList())
    val online = MutableStateFlow<Set<String>>(emptySet())
    val incoming = MutableStateFlow<IncomingCall?>(null)
    val connected = MutableStateFlow(false)
    /** Amigos con mensajes sin leer, y cuántos. */
    val unread = MutableStateFlow<Map<String, Int>>(emptyMap())
    /** Sube cada vez que cambia algún mensaje (para refrescar la conversación abierta). */
    val messagesVersion = MutableStateFlow(0)
    /** La conversación que se está viendo ahora (sus mensajes no avisan). */
    @Volatile var openChat: String? = null
    /** Otros mensajes del servidor que no son de amigos (podcast con amigos, ver PodcastCall). */
    var serverListener: ((JSONObject) -> Unit)? = null

    lateinit var mySecret: String
        private set
    lateinit var myId: String
        private set

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        Profile.init(context)
        scope.launch {
            // Un momento después del último cambio, para no mandarlo con cada espectador.
            Profile.stats.collectLatest { kotlinx.coroutines.delay(3000); if (connected.value) sendProfile() }
        }
        mySecret = prefs.getString(KEY_SECRET, null) ?: run {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            bytes.joinToString("") { "%02x".format(it) }.also { prefs.edit().putString(KEY_SECRET, it).apply() }
        }
        myId = RoomIds.roomFromSecret("user:$mySecret")
        myPublicKey = prefs.getString(KEY_MY_PUBLIC, null) ?: FriendCrypto.newKeys().let { (secret, public) ->
            prefs.edit().putString(KEY_MY_PRIVATE, secret).putString(KEY_MY_PUBLIC, public).apply()
            public
        }
        friends.value = loadFriends()
        loadCode()
        requests.value = readObject(KEY_REQUESTS).let { o ->
            o.keys().asSequence().filter { isValidId(it) }.map { FriendRequest(it, o.optString(it)) }.toList()
        }
        unread.value = try {
            val o = JSONObject(prefs.getString(KEY_UNREAD, "{}")!!)
            o.keys().asSequence().associateWith { o.optInt(it) }.filterValues { it > 0 }
        } catch (e: Exception) { emptyMap() }
        // Dirección de Firebase de este móvil (sin el archivo de Firebase no hay: el
        // APK de prueba solo recibe llamadas con la app abierta).
        try {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token
                .addOnSuccessListener { setPushToken(it) }
        } catch (e: Exception) {
            Log.i(TAG, "Sin Firebase: ${e.message}")
        }
    }

    fun setPushToken(token: String) {
        if (token.isEmpty()) return
        prefs.edit().putString(KEY_PUSH, token).apply()
        send(JSONObject().put("type", "fcm-token").put("token", token))
    }

    var myName: String
        get() = prefs.getString(KEY_NAME, "")!!.trim()
        set(v) {
            if (v.trim().take(40) != myName) justRenamed = true
            prefs.edit().putString(KEY_NAME, v.trim().take(40)).apply()
            try { renameCode() } catch (e: Exception) { } // si falla, se repite al conectar
        }

    // ---- Tu código de amigo (el que construyes; ver FriendCode) ----

    const val TAKEN = "Ese nombre ya está cogido con esa combinación"
    private const val KEY_CODE = "friendCode" // { number, name, receipt }

    /** Tu código, o null si aún no lo has construido. */
    val myCode = MutableStateFlow<FriendCode?>(null)
    /** Lo tenía otra persona desde antes: hay que construir otro. */
    val codeLost = MutableStateFlow(false)
    /** Tu nombre nuevo, si con él tu código ya es de otra persona: sigues con el código anterior. */
    val nameTaken = MutableStateFlow("")
    // Para avisar solo al cambiarlo, no en cada conexión.
    private var justRenamed = false
    private var claiming: kotlinx.coroutines.CompletableDeferred<String>? = null
    private var finding: kotlinx.coroutines.CompletableDeferred<JSONObject>? = null

    private fun loadCode() {
        val o = readObject(KEY_CODE)
        myCode.value = FriendCode.of(o.optString("number"), o.optString("name"))
    }

    private fun sendClaim(c: FriendCode, receipt: String = "") {
        ws?.send(JSONObject().put("type", "code-claim").put("code", c.number).put("name", c.name).put("receipt", receipt).toString())
    }

    /** Pide un código para ti. Devuelve "" si ya es tuyo, o por qué no. */
    suspend fun claimCode(c: FriendCode): String {
        if (!connected.value) return "No hay conexión con el servidor. Inténtalo dentro de un momento."
        val d = kotlinx.coroutines.CompletableDeferred<String>()
        claiming = d
        try { sendClaim(c) } catch (e: Exception) { return "No se pudo enviar. Inténtalo otra vez." }
        return when (kotlinx.coroutines.withTimeoutOrNull(8000) { d.await() }) {
            "" -> ""
            "taken" -> TAKEN
            "limit" -> "Demasiados intentos. Prueba dentro de una hora."
            else -> "El servidor no responde. Inténtalo más tarde."
        }
    }

    /** De quién es un código. Devuelve su identidad y, si no se encuentra, "" y el motivo. */
    suspend fun findCode(c: FriendCode): Pair<String, String> {
        if (!connected.value) return "" to "No hay conexión con el servidor. Inténtalo dentro de un momento."
        val d = kotlinx.coroutines.CompletableDeferred<JSONObject>()
        finding = d
        send(JSONObject().put("type", "code-find").put("code", c.number).put("name", c.name))
        val r = kotlinx.coroutines.withTimeoutOrNull(8000) { d.await() }
        val id = r?.optString("id").orEmpty()
        return when {
            r == null -> "" to "El servidor no responde. Inténtalo más tarde."
            r.optString("error") == "limit" -> "" to "Demasiados intentos. Prueba dentro de una hora."
            !isValidId(id) -> "" to "No encuentro a nadie con ese código. Repásalo, y pídele que abra QuickStream."
            else -> id to ""
        }
    }

    // Lo que se está esperando del servidor: tipo de respuesta -> quien la espera.
    private val awaiting = mutableMapOf<String, kotlinx.coroutines.CompletableDeferred<JSONObject>>()

    /** Manda algo y espera su respuesta, de tipo [reply]. Null si no hay conexión o no contesta. */
    suspend fun request(json: JSONObject, reply: String): JSONObject? {
        if (!connected.value) return null
        val d = kotlinx.coroutines.CompletableDeferred<JSONObject>()
        awaiting[reply] = d
        send(json)
        return kotlinx.coroutines.withTimeoutOrNull(8000) { d.await() }.also { if (awaiting[reply] === d) awaiting.remove(reply) }
    }

    // Al conectar: el servidor no guarda los códigos, así que cada móvil recuerda el suyo.
    private fun reclaimCode() {
        val c = myCode.value ?: return
        sendClaim(c, readObject(KEY_CODE).optString("receipt"))
        renameCode()
    }

    // Has cambiado de nombre: el código también lo lleva.
    private fun renameCode() {
        val c = myCode.value ?: return
        val name = FriendCode.cleanName(myName)
        if (name == c.name) nameTaken.value = ""
        else if (name.isNotEmpty() && connected.value) sendClaim(c.copy(name = name))
    }

    private fun onClaimed(m: JSONObject) {
        val c = FriendCode.of(m.optString("code"), m.optString("name")) ?: return
        prefs.edit().putString(KEY_CODE, JSONObject().put("number", c.number).put("name", c.name)
            .put("receipt", m.optString("receipt")).toString()).apply()
        myCode.value = c
        codeLost.value = false
        if (c.name == FriendCode.cleanName(myName)) { nameTaken.value = ""; justRenamed = false }
        claiming?.complete("")
    }

    private fun onDenied(m: JSONObject) {
        val error = m.optString("error")
        val c = myCode.value
        if (error == "taken" && c != null && m.optString("code") == c.number && m.optString("name") == c.name) loseCode()
        else if (error == "taken" && claiming?.isActive != true && m.optString("name") == FriendCode.cleanName(myName)) {
            nameTaken.value = m.optString("name")
            if (justRenamed) {
                justRenamed = false
                val text = "«${nameTaken.value}» ya está cogido: sigues con tu código anterior"
                main.post { appContext?.let { android.widget.Toast.makeText(it, text, android.widget.Toast.LENGTH_LONG).show() } }
            }
        }
        claiming?.complete(error)
    }

    private fun loseCode() {
        prefs.edit().remove(KEY_CODE).apply()
        myCode.value = null
        nameTaken.value = ""
        codeLost.value = true
    }

    fun isValidId(id: String) = ID_RE.matches(id)

    /** Enlace para que otro te añada (abre QuickStream con tu código). */
    fun myLink(serverUrl: String): String {
        val base = serverUrl.trim().removeSuffix("/")
        val name = java.net.URLEncoder.encode(myName, "UTF-8").replace("+", "%20")
        return "$base/amigo/$myId" + (if (myName.isNotEmpty()) "#$name" else "")
    }

    // ---- Estadísticas públicas ----

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private fun sendProfile() =
        send(JSONObject().put("type", "profile").put("stats", PublicStats.of(Profile.stats.value).toJson()))

    /** Las estadísticas de alguien. Si el servidor no las tiene, las últimas que vio este móvil; null si ninguna. */
    suspend fun publicStats(id: String): PublicStats? {
        val ctx = appContext ?: return null
        val url = serverBase(ctx).trim().removeSuffix("/") + "/perfil/" + id
        val fresh = withContext(Dispatchers.IO) {
            try {
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                try {
                    if (conn.responseCode == 200) JSONObject(conn.inputStream.bufferedReader().use { it.readText() }) else null
                } finally { conn.disconnect() }
            } catch (e: Exception) { null }
        }
        if (fresh != null && nameOf(id) != null) editObject(KEY_STATS) { it.put(id, fresh) }
        return (fresh ?: readObject(KEY_STATS).optJSONObject(id))?.let { PublicStats.parse(it) }
    }

    private const val KEY_STATS = "friendStats" // las últimas vistas de cada amigo

    // ---- Peticiones de amistad ----
    // Al añadir a alguien se le manda una petición. Le sale una sola vez, y si acepta os
    // tenéis los dos. Se repite al conectar hasta que su móvil dice que le ha llegado.

    private const val KEY_REQUESTS = "friendRequests"       // recibidas sin contestar: código -> nombre
    private const val KEY_ANSWERED = "friendRequestsDone"   // recibidas y contestadas: no vuelven a salir
    private const val KEY_SENT = "friendRequestsSent"       // enviadas que aún no han llegado: código -> último envío
    private const val RESEND_MS = 60 * 60 * 1000L
    private const val MAX_REQUESTS = 20

    private const val KEY_LATER = "friendRequestsLater"    // las que se dejaron para luego: ya no salen en grande

    /** La siguiente petición que aún no ha salido en grande, o null. */
    fun nextRequest(): FriendRequest? = readObject(KEY_LATER).let { later -> requests.value.firstOrNull { !later.has(it.id) } }

    /** Se decidirá luego, desde 👥 Amigos. */
    fun postponeRequest(r: FriendRequest) = editObject(KEY_LATER) { it.put(r.id, true) }

    /** Peticiones recibidas sin contestar. */
    val requests = MutableStateFlow<List<FriendRequest>>(emptyList())
    /** Nombre de quien acaba de aceptar tu petición. */
    val accepted = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)

    private fun readObject(key: String): JSONObject =
        try { JSONObject(prefs.getString(key, "{}")!!) } catch (e: Exception) { JSONObject() }

    private fun editObject(key: String, change: (JSONObject) -> Unit) {
        val o = readObject(key)
        change(o)
        prefs.edit().putString(key, o.toString()).apply()
    }

    private fun sendRequestMessage(type: String, to: String) =
        send(JSONObject().put("type", type).put("to", to).put("name", myName))

    private fun requestFriendship(id: String) {
        editObject(KEY_SENT) { it.put(id, System.currentTimeMillis()) }
        sendRequestMessage("friend-request", id)
    }

    /** Al conectar: repite las peticiones que aún no constan como recibidas. */
    private fun resendRequests() {
        val now = System.currentTimeMillis()
        val sent = readObject(KEY_SENT)
        for (id in sent.keys().asSequence().toList()) {
            if (now - sent.optLong(id) > RESEND_MS) requestFriendship(id)
        }
    }

    // ---- Cifrado (ver FriendCrypto) ----
    // Cada móvil manda su clave pública a sus amigos y la repite al conectar hasta que el otro
    // dice que la tiene ('have'). Las versiones anteriores a la 1.61 no contestan.
    private const val KEY_MY_PRIVATE = "e2ePrivate"
    private const val KEY_MY_PUBLIC = "e2ePublic"
    private const val KEY_KEYS = "friendKeys"               // código -> su clave pública
    private const val KEY_KEYS_SENT = "friendKeysSent"      // código -> cuándo se le mandó la tuya; -1, ya la tiene
    private lateinit var myPublicKey: String

    private fun keyOf(id: String): String = readObject(KEY_KEYS).optString(id)

    /** Si lo que os escribís va cifrado (se tiene su clave). */
    fun isEncrypted(id: String) = keyOf(id).isNotEmpty()

    /** Cifras para comprobar que nadie ha cambiado las claves por el camino, o "" si aún no hay. */
    fun safetyCode(id: String): String = keyOf(id).let { if (it.isEmpty()) "" else FriendCrypto.safetyCode(myPublicKey, it) }

    private fun sharedKey(id: String, sending: Boolean): ByteArray? {
        val theirs = keyOf(id)
        if (theirs.isEmpty()) return null
        return try {
            FriendCrypto.sharedKey(prefs.getString(KEY_MY_PRIVATE, "")!!, theirs, if (sending) myId else id, if (sending) id else myId)
        } catch (e: Exception) { Log.w(TAG, "Clave que no vale", e); null }
    }

    private fun seal(to: String, context: String, json: JSONObject): String? =
        sharedKey(to, sending = true)?.let { FriendCrypto.encode(FriendCrypto.seal(it, context, json.toString().toByteArray())) }

    private fun open(from: String, context: String, enc: String): JSONObject? = try {
        sharedKey(from, sending = false)?.let { FriendCrypto.open(it, context, FriendCrypto.decode(enc)) }?.let { JSONObject(String(it)) }
    } catch (e: Exception) { null }

    private fun sendKey(id: String) {
        if (readObject(KEY_KEYS_SENT).optLong(id) != -1L) editObject(KEY_KEYS_SENT) { it.put(id, System.currentTimeMillis()) }
        send(JSONObject().put("type", "friend-key").put("to", id).put("key", myPublicKey).put("have", if (isEncrypted(id)) "1" else ""))
    }

    private fun resendKeys() {
        val now = System.currentTimeMillis()
        val sent = readObject(KEY_KEYS_SENT)
        for (f in friends.value) {
            val at = sent.optLong(f.id)
            if (!isEncrypted(f.id) || (at != -1L && now - at > RESEND_MS)) sendKey(f.id)
        }
    }

    /** Llega la clave de un amigo. Vale la primera: no puede cambiar sin que cambie también su código. */
    private fun learnKey(from: String, key: String): Boolean {
        val known = keyOf(from)
        if (known.isNotEmpty()) {
            if (known != key) Log.w(TAG, "Otra clave para el mismo amigo: ignorada")
            return known == key
        }
        if (nameOf(from) == null || !FriendCrypto.isValidPublic(key)) return false
        editObject(KEY_KEYS) { it.put(from, key) }
        // Lo que esperaba por no poder cifrarlo, sale ahora.
        val waiting = messages(from).filter { it.mine && it.status == "waiting" }
        if (waiting.isNotEmpty()) {
            saveMessages(from, messages(from).map { if (it.mine && it.status == "waiting") it.copy(status = "sending") else it })
            waiting.forEach { transmit(from, it) }
        } else messagesVersion.value++
        return true
    }

    fun onFriendKey(o: JSONObject) {
        val from = o.optString("from")
        if (nameOf(from) == null || !learnKey(from, o.optString("key"))) return
        if (o.optString("have") == "1") editObject(KEY_KEYS_SENT) { it.put(from, -1L) } else sendKey(from)
    }

    // Al quitar a alguien, tú también desapareces de su lista. Se le repite al conectar
    // hasta que su móvil lo confirma (puede estar apagado o tener una versión antigua).
    private const val KEY_REMOVED = "friendsRemoved"        // quitados sin confirmar: código -> { rid, since, last }
    private const val KEY_LINKS = "friendLinks"             // lo último recibido de cada uno: código -> { rid, at }
    private const val REMOVE_TTL_MS = 90L * 24 * 60 * 60 * 1000

    private fun sendRemoval(id: String, rid: String) =
        send(JSONObject().put("type", "friend-remove").put("to", id).put("rid", rid))

    private fun resendRemovals() {
        val now = System.currentTimeMillis()
        val all = readObject(KEY_REMOVED)
        for (id in all.keys().asSequence().toList()) {
            val r = all.optJSONObject(id) ?: continue
            if (now - r.optLong("since") > REMOVE_TTL_MS) { editObject(KEY_REMOVED) { it.remove(id) }; continue }
            if (now - r.optLong("last") <= RESEND_MS) continue
            editObject(KEY_REMOVED) { it.put(id, r.put("last", now)) }
            sendRemoval(id, r.optString("rid"))
        }
    }

    /** Un amigo te ha quitado de su lista: desaparece de la tuya. */
    fun onFriendRemoved(o: JSONObject) {
        val from = o.optString("from")
        val rid = o.optString("rid")
        if (!isValidId(from) || rid.isEmpty()) return
        send(JSONObject().put("type", "friend-remove-seen").put("to", from).put("rid", rid))
        val last = readObject(KEY_LINKS).optJSONObject(from) ?: JSONObject()
        // Repetido, o más antiguo que su última petición (os habéis vuelto a añadir).
        if (last.optString("rid") == rid || o.optLong("at") < last.optLong("at")) return
        editObject(KEY_LINKS) { it.put(from, last.put("rid", rid).put("at", o.optLong("at"))) }
        removeHere(from)
    }

    /** Su móvil ya sabe que le has quitado. */
    private fun onRemovalSeen(o: JSONObject) {
        val from = o.optString("from")
        if (readObject(KEY_REMOVED).optJSONObject(from)?.optString("rid") == o.optString("rid")) {
            editObject(KEY_REMOVED) { it.remove(from) }
        }
    }

    /** Llega una petición, o la respuesta a la tuya (por la conexión o por Firebase). */
    fun onFriendRequest(type: String, from: String, fromName: String, at: Long) {
        if (!isValidId(from) || from == myId) return
        val last = readObject(KEY_LINKS).optJSONObject(from) ?: JSONObject()
        if (at < last.optLong("at")) return // de antes de quitarte
        if (type != "friend-seen") editObject(KEY_LINKS) { it.put(from, last.put("at", at)) }
        val mine = nameOf(from)
        if (type != "friend-request") {
            // Solo cuentan las respuestas a peticiones tuyas.
            if (mine == null) return
            editObject(KEY_SENT) { it.remove(from) }
            if (type == "friend-accept") {
                requestPresence()
                accepted.tryEmit(mine)
                if (users == 0) showRequestNotification("🎉 $mine ha aceptado tu petición", "Ya os podéis llamar.", from)
            }
            return
        }
        if (mine != null) { sendRequestMessage("friend-accept", from); return } // ya le tienes
        sendRequestMessage("friend-seen", from)
        if (Safety.isBlocked(from)) return // no se entera: para él, solo no has contestado
        if (readObject(KEY_ANSWERED).has(from) || requests.value.any { it.id == from } ||
            requests.value.size >= MAX_REQUESTS) return
        val name = fromName.trim().take(40).ifEmpty { "Alguien" }
        requests.value = requests.value + FriendRequest(from, name)
        editObject(KEY_REQUESTS) { it.put(from, name) }
        // Con la app a la vista sale en grande (MainActivity); si no, o emitiendo, avisa.
        if (users == 0 || BroadcastEngine.stateFlow.value.isRunning) {
            showRequestNotification("👋 $name quiere ser tu amigo", "Toca para aceptar o rechazar.", from)
        }
    }

    /** Contestada: no vuelve a salir. A quien se rechaza no se le dice nada. */
    fun answerRequest(r: FriendRequest, accept: Boolean) {
        requests.value = requests.value.filter { it.id != r.id }
        editObject(KEY_REQUESTS) { it.remove(r.id) }
        editObject(KEY_LATER) { it.remove(r.id) }
        editObject(KEY_ANSWERED) { it.put(r.id, true) }
        appContext?.getSystemService(NotificationManager::class.java)?.cancel(notifIdFor(r.id))
        if (accept) {
            if (nameOf(r.id) == null) save(r.id, r.name)
            sendRequestMessage("friend-accept", r.id)
        }
    }

    private fun showRequestNotification(title: String, text: String, from: String) {
        val ctx = appContext ?: return
        val open = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        notifyMessage(ctx, title, text, from, open)
    }

    /** Añade (o renombra) a un amigo. Si es nuevo, le manda una petición. Devuelve false si el código no vale. */
    fun add(id: String, name: String): Boolean {
        val clean = id.trim().lowercase()
        if (!isValidId(clean) || clean == myId) return false
        val isNew = nameOf(clean) == null
        Safety.unblock(clean) // añadirle a mano es desbloquearle
        save(clean, name)
        if (isNew) {
            // Si te lo había pedido, añadirle es aceptar.
            val asked = requests.value.firstOrNull { it.id == clean }
            if (asked != null) answerRequest(asked, accept = true) else requestFriendship(clean)
        }
        return true
    }

    private fun save(id: String, name: String) {
        val n = name.trim().take(40).ifEmpty { "Amigo" }
        editObject(KEY_REMOVED) { it.remove(id) } // os volvéis a tener: ya no hay que quitarte de su lista
        val old = friends.value.firstOrNull { it.id == id }
        friends.value = friends.value.filter { it.id != id } + Friend(id, n, old?.push ?: "", old?.muted ?: false)
        saveFriends()
        requestPresence()
        if (old == null) sendKey(id)
    }

    /** Quita a un amigo: desaparece de tu lista y tú de la suya. */
    fun remove(id: String) {
        removeHere(id)
        val rid = java.util.UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        // Sin conexión, sale al conectar (resendRemovals).
        editObject(KEY_REMOVED) {
            it.put(id, JSONObject().put("rid", rid).put("since", now).put("last", if (connected.value) now else 0))
        }
        if (connected.value) sendRemoval(id, rid)
    }

    private fun removeHere(id: String) {
        friends.value = friends.value.filter { it.id != id }
        saveFriends()
        deleteFiles(messages(id))
        prefs.edit().remove("msgs_$id").apply()
        editObject(KEY_SENT) { it.remove(id) }
        editObject(KEY_STATS) { it.remove(id) }
        editObject(KEY_KEYS) { it.remove(id) }
        editObject(KEY_KEYS_SENT) { it.remove(id) }
        // Si os volvéis a añadir, la petición sale otra vez. Y la que hubiera sin contestar ya no vale.
        editObject(KEY_ANSWERED) { it.remove(id) }
        editObject(KEY_REQUESTS) { it.remove(id) }
        editObject(KEY_LATER) { it.remove(id) }
        requests.value = requests.value.filter { it.id != id }
        pending.removeAll { it.optString("to") == id && it.optString("type") != "friend-remove-seen" }
        markRead(id)
    }

    fun setMuted(id: String, muted: Boolean) {
        friends.value = friends.value.map { if (it.id == id) it.copy(muted = muted) else it }
        saveFriends()
    }

    // ---- Mensajes ----

    fun messages(id: String): List<FriendMessage> = try {
        val arr = JSONArray(prefs.getString("msgs_$id", "[]"))
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o ->
                FriendMessage(
                    o.optString("id"), o.optBoolean("mine"), o.optString("text"), o.optLong("at"), o.optString("status"),
                    file = fileFrom(o)?.copy(pending = o.optBoolean("pending")),
                    reply = o.optString("replyId").ifEmpty { null }?.let { FriendReply(it, o.optBoolean("replyMine"), o.optString("replyText")) },
                    myReaction = o.optString("react"),
                    theirReaction = o.optString("theirReact"),
                    theirReactionAt = o.optLong("theirReactAt"),
                    plain = o.optBoolean("plain"),
                )
            }
        }
    } catch (e: Exception) { emptyList() }

    private fun fileFrom(o: JSONObject): FriendFile? {
        val id = o.optString("file")
        if (!FriendFiles.isValidId(id)) return null
        return FriendFile(id, o.optString("kind") == "image", o.optInt("w", 1), o.optInt("h", 1), o.optInt("sec", 1).coerceAtLeast(1),
            key = o.optString("fkey"))
    }

    private fun JSONObject.putFile(f: FriendFile): JSONObject {
        put("file", f.id).put("kind", if (f.isImage) "image" else "audio")
        if (f.key.isNotEmpty()) put("fkey", f.key)
        return if (f.isImage) put("w", f.width).put("h", f.height) else put("sec", f.seconds)
    }

    private fun saveMessages(id: String, list: List<FriendMessage>) {
        val arr = JSONArray()
        list.takeLast(MAX_SAVED).forEach { m ->
            val o = JSONObject().put("id", m.msgId).put("mine", m.mine).put("text", m.text).put("at", m.at).put("status", m.status)
            m.file?.let { o.putFile(it); if (it.pending) o.put("pending", true) }
            m.reply?.let { o.put("replyId", it.id).put("replyMine", it.mine).put("replyText", it.text) }
            if (m.plain) o.put("plain", true)
            if (m.myReaction.isNotEmpty()) o.put("react", m.myReaction)
            if (m.theirReactionAt > 0) o.put("theirReact", m.theirReaction).put("theirReactAt", m.theirReactionAt)
            arr.put(o)
        }
        deleteFiles(list.dropLast(MAX_SAVED)) // los que ya no caben en la conversación
        prefs.edit().putString("msgs_$id", arr.toString()).apply()
        messagesVersion.value++
    }

    private fun deleteFiles(list: List<FriendMessage>) {
        appContext?.let { ctx -> FriendFiles.delete(ctx, list.mapNotNull { it.file?.id }) }
    }

    private fun serverBase(ctx: Context) = serverUrl.ifEmpty { PodcastCall.serverUrl(ctx) }

    private val fileKeys = mutableMapOf<String, String>() // archivo subido y aún sin mandar -> su clave

    /** Sube cifrado una foto o un audio para un amigo. Devuelve su dirección en este móvil. */
    suspend fun uploadFile(to: String, data: ByteArray, what: String): String {
        if (!isEncrypted(to)) throw ChatUploadException("Para mandarle $what, ${nameOf(to) ?: "tu amigo"} tiene que abrir antes QuickStream 1.61 o posterior.")
        val ctx = appContext ?: throw ChatUploadException("No se pudo enviar $what. Inténtalo otra vez.")
        val key = FriendCrypto.newFileKey()
        val id = FriendFiles.upload(ctx, serverBase(ctx), mySecret, to, key, data, what)
        fileKeys[id] = FriendCrypto.encode(key)
        return FriendFiles.localUrl(ctx, id)
    }

    /** Descarga las fotos y los audios de una conversación que aún no estén en el móvil. */
    fun fetchFiles(id: String) {
        val ctx = appContext ?: return
        for (m in messages(id)) {
            val file = m.file?.takeIf { it.pending } ?: continue
            FriendFiles.fetch(ctx, serverBase(ctx), mySecret, file.id, file.key) {
                // Si el servidor ya no lo tiene, el chat enseña «no disponible».
                val list = messages(id)
                if (list.any { it.msgId == m.msgId }) {
                    saveMessages(id, list.map { if (it.msgId == m.msgId) it.copy(file = file.copy(pending = false)) else it })
                } else FriendFiles.delete(ctx, listOf(file.id)) // la conversación se borró mientras tanto
            }
        }
    }

    /** Manda un mensaje, con foto o audio ya subidos o no; si tu amigo no está, le espera en el servidor y le llega por Firebase. */
    fun sendMessage(friend: Friend, text: String, file: FriendFile? = null, reply: FriendReply? = null) {
        val t = text.trim().take(if (file == null) MAX_TEXT else 1000)
        if (t.isEmpty() && file == null) return
        val m = FriendMessage(java.util.UUID.randomUUID().toString().take(16), true, t, System.currentTimeMillis(),
            if (isEncrypted(friend.id)) "sending" else "waiting", file?.copy(key = fileKeys.remove(file.id).orEmpty()), reply?.copy(text = reply.text.take(200)))
        saveMessages(friend.id, messages(friend.id) + m)
        // Nunca sale sin cifrar: sin su clave, espera aquí hasta que llegue (learnKey).
        if (m.status == "waiting") sendKey(friend.id) else transmit(friend.id, m)
    }

    /** Cifra un mensaje y lo manda. El servidor solo ve para quién es y qué archivo lleva. */
    private fun transmit(to: String, m: FriendMessage) {
        val inside = JSONObject().put("text", m.text)
        m.file?.let { inside.putFile(it) }
        m.reply?.let { inside.put("replyId", it.id).put("replyOwn", if (it.mine) "1" else "").put("replyText", it.text) }
        val enc = seal(to, "msg:${m.msgId}", inside)
        if (enc == null) { setMessageStatus(to, m.msgId, "failed"); return }
        val json = JSONObject().put("type", "friend-msg").put("to", to).put("msgId", m.msgId).put("enc", enc).put("key", myPublicKey)
            .put("push", friends.value.firstOrNull { it.id == to }?.push.orEmpty())
        m.file?.let { json.put("file", it.id) }
        send(json)
    }

    /** Reacciona a un mensaje de la conversación; vacío, quita la reacción. */
    fun react(friendId: String, msgId: String, emoji: String) {
        val friend = friends.value.firstOrNull { it.id == friendId } ?: return
        val enc = seal(friendId, "react:$msgId", JSONObject().put("emoji", emoji).put("at", System.currentTimeMillis()))
        if (enc == null) {
            appContext?.let { android.widget.Toast.makeText(it, "${friend.name} tiene que abrir antes QuickStream 1.61 o posterior", android.widget.Toast.LENGTH_LONG).show() }
            return
        }
        saveMessages(friendId, messages(friendId).map { if (it.msgId == msgId) it.copy(myReaction = emoji) else it })
        send(JSONObject().put("type", "friend-react").put("to", friendId).put("msgId", msgId).put("enc", enc).put("push", friend.push))
    }

    fun markRead(id: String) {
        appContext?.getSystemService(NotificationManager::class.java)?.cancel(notifIdFor(id))
        if (!unread.value.containsKey(id)) return
        unread.value = unread.value - id
        saveUnread()
    }

    private fun saveUnread() {
        val o = JSONObject()
        unread.value.forEach { (k, v) -> o.put(k, v) }
        prefs.edit().putString(KEY_UNREAD, o.toString()).apply()
    }

    private fun notifIdFor(id: String) = 5000 + (id.hashCode() and 0xFFF)

    /** Llega un mensaje (por la conexión o por Firebase). Solo de gente en tu lista. */
    fun onFriendMessage(raw: JSONObject) {
        val from = raw.optString("from")
        val msgId = raw.optString("msgId")
        val friend = friends.value.firstOrNull { it.id == from } ?: return
        val enc = raw.optString("enc")
        val o = if (enc.isEmpty()) raw else {
            learnKey(from, raw.optString("key"))
            (open(from, "msg:$msgId", enc) ?: JSONObject().put("text", "🔒 No se ha podido descifrar este mensaje.")).apply {
                // Lo de dentro lo dice tu amigo; cuándo llegó, el servidor.
                put("at", raw.optLong("at"))
                if (optString("file") != raw.optString("file")) remove("file")
                if (has("file")) put("caption", optString("text"))
            }
        }
        val file = fileFrom(o)?.copy(pending = true)
        val text = if (file == null) o.optString("text") else o.optString("caption")
        if (msgId.isEmpty() || (text.isEmpty() && file == null)) return
        val list = messages(from)
        if (list.any { it.msgId == msgId }) return // repetido (llegó por los dos caminos)
        val reply = o.optString("replyId").ifEmpty { null }?.let { id ->
            // La cita, con lo que se dijo de verdad si el mensaje sigue aquí.
            list.firstOrNull { it.msgId == id }?.let { FriendReply(id, it.mine, it.summary.take(200)) }
                ?: FriendReply(id, o.optString("replyOwn") != "1", o.optString("replyText"))
        }
        val at = o.optLong("at")
        val m = FriendMessage(msgId, false, text, if (at > 0) at else System.currentTimeMillis(), file = file, reply = reply, plain = enc.isEmpty())
        saveMessages(from, list + m)
        if (file != null) fetchFiles(from) // cuanto antes: el servidor no lo guarda para siempre
        if (openChat == from) return
        unread.value = unread.value + (from to ((unread.value[from] ?: 0) + 1))
        saveUnread()
        showMessageNotification(friend.name.ifEmpty { o.optString("fromName") }, from, m.summary)
    }

    /** Un amigo reacciona a un mensaje de vuestra conversación, o quita su reacción. */
    fun onFriendReaction(o: JSONObject) {
        val from = o.optString("from")
        val friend = friends.value.firstOrNull { it.id == from } ?: return
        val inside = o.optString("enc").let { if (it.isEmpty()) o else open(from, "react:${o.optString("msgId")}", it) ?: return }
        val at = inside.optLong("at")
        val list = messages(from)
        val m = list.firstOrNull { it.msgId == o.optString("msgId") } ?: return
        if (at <= m.theirReactionAt) return // repetida o más antigua
        val emoji = inside.optString("emoji").take(16)
        saveMessages(from, list.map { if (it.msgId == m.msgId) it.copy(theirReaction = emoji, theirReactionAt = at) else it })
        // Sin tapar el aviso de un mensaje sin leer.
        if (emoji.isEmpty() || openChat == from || unread.value.containsKey(from)) return
        showMessageNotification(friend.name, from, "$emoji a «${m.summary.take(80)}»")
    }

    /** Aviso de un mensaje demasiado largo para Firebase: llega entero al abrir la app. */
    fun onLongMessage(from: String, msgId: String) {
        val name = nameOf(from) ?: return
        if (openChat == from || messages(from).any { it.msgId == msgId }) return
        showMessageNotification(name, from, "Mensaje largo: toca para leerlo")
    }

    private fun setMessageStatus(to: String, msgId: String, status: String) {
        val list = messages(to)
        if (list.none { it.msgId == msgId }) return
        saveMessages(to, list.map { if (it.msgId == msgId) it.copy(status = status) else it })
    }

    private fun showMessageNotification(name: String, from: String, text: String) {
        val ctx = appContext ?: return
        val open = FriendChatActivity.intent(ctx, from)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        notifyMessage(ctx, "💬 $name", text, from, open)
    }

    private fun notifyMessage(ctx: Context, title: String, text: String, from: String, open: Intent) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_MESSAGES, "Mensajes de amigos", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Cuando un amigo te escribe"
            }
        )
        val pi = PendingIntent.getActivity(ctx, notifIdFor(from), open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try { nm.notify(notifIdFor(from), n) } catch (e: SecurityException) { Log.w(TAG, "Sin permiso de notificaciones", e) }
    }

    fun nameOf(id: String): String? = friends.value.firstOrNull { it.id == id }?.name

    private fun loadFriends(): List<Friend> = try {
        val arr = JSONArray(prefs.getString(KEY_FRIENDS, "[]"))
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o -> Friend(o.optString("id"), o.optString("name"), o.optString("push"), o.optBoolean("muted")) }
                ?.takeIf { isValidId(it.id) }
        }
    } catch (e: Exception) { emptyList() }

    private fun saveFriends() {
        val arr = JSONArray()
        friends.value.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("push", it.push).put("muted", it.muted)) }
        prefs.edit().putString(KEY_FRIENDS, arr.toString()).apply()
    }

    // ---- Conexión con el servidor (presencia y llamadas) ----

    private var ws: WebSocketClient? = null
    private var wanted = false
    private var serverUrl = ""
    private var retryMs = 2000L

    private val pinger = object : Runnable {
        override fun run() {
            send(JSONObject().put("type", "ping"))
            requestPresence()
            main.postDelayed(this, 25_000)
        }
    }

    private var users = 0

    /**
     * La conexión solo se mantiene mientras se ve alguna pantalla de la app (cada una
     * llama a [acquire] al verse y a [release] al dejar de verse). Fuera de la vista,
     * las llamadas llegan por Firebase: una conexión abierta en una app congelada en
     * segundo plano se las tragaría sin que sonaran.
     */
    fun acquire(serverUrl: String) {
        users++
        connect(serverUrl)
    }

    fun release() {
        users = maxOf(0, users - 1)
        if (users == 0) main.postDelayed({ if (users == 0) disconnect() }, 3000)
    }

    /** Se conecta (si no lo estaba) para saber quién está y recibir llamadas. */
    private fun connect(serverUrl: String) {
        this.serverUrl = serverUrl
        wanted = true
        if (ws != null) return
        val base = serverUrl.trim().removeSuffix("/")
            .replaceFirst(Regex("^https://"), "wss://").replaceFirst(Regex("^http://"), "ws://")
        val client = object : WebSocketClient(URI("$base/ws?role=user&auth=msg&ack=1"), mapOf("X-QuickStream-User" to mySecret)) {
            override fun onOpen(handshakedata: ServerHandshake?) {}
            override fun onMessage(message: String?) {
                val me = this
                message?.let { m -> main.post { handle(m); confirm(me, m) } }
            }
            override fun onClose(code: Int, reason: String?, remote: Boolean) { main.post { onClosed(this) } }
            override fun onError(ex: Exception?) { Log.w(TAG, "presencia: ${ex?.message}") }
        }
        ws = client
        try { client.connect() } catch (e: Exception) { onClosed(client) }
    }

    private fun disconnect() {
        wanted = false
        main.removeCallbacks(pinger)
        try { ws?.close() } catch (e: Exception) { }
        ws = null
        connected.value = false
    }

    /** Le dice al servidor que esto ha llegado; si no, lo guarda y lo manda por Firebase. */
    private fun confirm(client: WebSocketClient, raw: String) {
        if ("\"ack\"" !in raw) return
        val ack = try { JSONObject(raw).optString("ack") } catch (e: Exception) { "" }
        if (ack.isEmpty()) return
        try { client.send(JSONObject().put("type", "got").put("ack", ack).toString()) } catch (e: Exception) { }
    }

    /**
     * Se apunta a su canal de Firebase (el nombre se lo da el servidor): así le llegan los
     * avisos con la app cerrada aunque el servidor se haya reiniciado.
     */
    private fun joinChannel(topic: String) {
        if (topic.isEmpty()) return
        val key = topic + "|" + prefs.getString(KEY_PUSH, "")
        val old = prefs.getString(KEY_CHANNEL, "").orEmpty()
        if (old == key) return
        try {
            val fcm = com.google.firebase.messaging.FirebaseMessaging.getInstance()
            fcm.subscribeToTopic(topic).addOnSuccessListener { prefs.edit().putString(KEY_CHANNEL, key).apply() }
            val before = old.substringBefore('|')
            if (before.isNotEmpty() && before != topic) fcm.unsubscribeFromTopic(before)
        } catch (e: Exception) {
            Log.i(TAG, "Sin Firebase: ${e.message}")
        }
    }

    private fun onClosed(client: WebSocketClient) {
        if (ws !== client) return
        ws = null
        connected.value = false
        main.removeCallbacks(pinger)
        if (!wanted) return
        main.postDelayed({ if (wanted && ws == null) connect(serverUrl) }, retryMs)
        retryMs = minOf(retryMs * 2, 60_000)
    }

    // Lo que se manda sin conexión (p. ej. aceptar una llamada que despertó la app) se
    // guarda y sale en cuanto se conecta.
    private val pending = mutableListOf<JSONObject>()

    /** Te han expulsado: con qué identidad estabas en la llamada. */
    val expelled = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)

    fun onExpelled(identity: String, direct: Boolean, who: String, at: Long) {
        Profile.recordExpulsion(identity, direct, who, at)
        expelled.tryEmit(identity)
    }

    /** Cómo van las llamadas que haces estando invitado (ver [callAsGuest]). */
    val guestCallStatus = kotlinx.coroutines.flow.MutableSharedFlow<GuestCallStatus>(extraBufferCapacity = 8)

    /**
     * Estando invitado en una llamada o en un podcast, llama a un amigo tuyo para que
     * entre también. [token] es el permiso que te dio el servidor al entrar. Devuelve
     * false si ahora no hay conexión.
     */
    fun callAsGuest(room: String, token: String, friend: Friend): Boolean {
        if (!connected.value) return false
        send(JSONObject().put("type", "guest-call").put("room", room).put("token", token).put("to", friend.id)
            .put("callId", java.util.UUID.randomUUID().toString().take(12))
            .put("name", myName.ifEmpty { "Un amigo" }).put("push", friend.push))
        Profile.callMade()
        return true
    }

    /** Para PodcastCall: manda algo por la conexión de amigos (o lo guarda hasta conectar). */
    fun sendRaw(json: JSONObject) = send(json)

    private fun send(json: JSONObject) {
        val c = ws
        if (c != null && c.isOpen && connected.value) {
            try { c.send(json.toString()); return } catch (e: Exception) { }
        }
        val t = json.optString("type")
        if (t == "call-accept" || t == "call-decline" || t == "fcm-token" || t == "pod-join") {
            pending.removeAll { it.optString("type") == t }
            pending += json
        } else if (t == "friend-request" || t == "friend-accept" || t == "friend-seen" || t == "friend-remove-seen" || t == "friend-key") {
            pending.removeAll { it.optString("type") == t && it.optString("to") == json.optString("to") }
            pending += json
        } else if ((t == "friend-msg" || t == "friend-react") && pending.size < 100) {
            pending += json // cada mensaje cuenta: no se sustituyen
        }
    }

    fun requestPresence() {
        val ids = JSONArray()
        friends.value.forEach { ids.put(it.id) }
        send(JSONObject().put("type", "presence").put("ids", ids))
    }

    private fun handle(raw: String) {
        val m = try { JSONObject(raw) } catch (e: Exception) { return }
        when (m.optString("type")) {
            "user-ready" -> {
                connected.value = true
                retryMs = 2000L
                joinChannel(m.optString("topic"))
                friends.value.forEach { fetchFiles(it.id) }
                prefs.getString(KEY_PUSH, null)?.let {
                    ws?.send(JSONObject().put("type", "fcm-token").put("token", it).toString())
                }
                val queued = pending.toList()
                pending.clear()
                queued.forEach { q -> if (q.optString("type") != "fcm-token") ws?.send(q.toString()) }
                resendRequests()
                resendRemovals()
                resendKeys()
                sendProfile()
                reclaimCode()
                main.removeCallbacks(pinger)
                main.post(pinger)
            }
            "presence" -> {
                val arr = m.optJSONArray("online") ?: JSONArray()
                online.value = (0 until arr.length()).map { arr.optString(it) }.toSet()
                // Las direcciones de Firebase de tus amigos, para llamarles con su app cerrada.
                val tokens = m.optJSONObject("tokens")
                if (tokens != null) {
                    var changed = false
                    friends.value = friends.value.map { f ->
                        val t = tokens.optString(f.id)
                        if (t.isNotEmpty() && t != f.push) { changed = true; f.copy(push = t) } else f
                    }
                    if (changed) saveFriends()
                }
            }
            "incoming-call" -> onIncoming(
                IncomingCall(
                    callId = m.optString("callId"),
                    room = m.optString("room"),
                    code = m.optString("code"),
                    fromId = m.optString("fromId"),
                    fromName = m.optString("fromName"),
                    kind = m.optString("kind").ifEmpty { "live" },
                    priv = m.optString("priv") == "1",
                    fromGuest = m.optString("guest") == "1",
                )
            )
            "friend-msg" -> onFriendMessage(m)
            "friend-react" -> onFriendReaction(m)
            "friend-key" -> onFriendKey(m)
            "friend-msg-status" -> setMessageStatus(m.optString("to"), m.optString("msgId"), m.optString("status"))
            "code-claimed" -> onClaimed(m)
            "code-denied" -> onDenied(m)
            "code-lost" -> loseCode()
            "code-found" -> finding?.complete(m)
            "report-ok", "forgotten" -> awaiting[m.optString("type")]?.complete(m)
            "friend-request", "friend-accept", "friend-seen" ->
                onFriendRequest(m.optString("type"), m.optString("from"), m.optString("fromName"), m.optLong("at"))
            "friend-remove" -> onFriendRemoved(m)
            "friend-remove-seen" -> onRemovalSeen(m)
            "expelled" -> onExpelled(m.optString("identity"), m.optString("direct") == "1", m.optString("who"), m.optLong("at"))
            "guest-call-status" -> guestCallStatus.tryEmit(
                GuestCallStatus(m.optString("to"), m.optString("status"), m.optString("message"))
            )
            "pod-token", "pod-call-status", "pod-error" -> serverListener?.invoke(m)
            "call-cancelled" -> {
                val cur = incoming.value
                if (cur != null && cur.callId == m.optString("callId")) dismissIncoming()
            }
        }
    }

    /** Llega una llamada (por la conexión abierta o por una notificación de Firebase). */
    fun onIncoming(call: IncomingCall) {
        // Solo suenan los amigos: un código suelto no basta para molestarte.
        if (nameOf(call.fromId) == null) {
            Log.i(TAG, "Llamada de alguien que no está en tus amigos: ignorada")
            return
        }
        if (call.room.isEmpty() || call.code.isEmpty()) return
        if (friends.value.firstOrNull { it.id == call.fromId }?.muted == true) {
            Log.i(TAG, "Llamada de un amigo silenciado: rechazada")
            answer(call, accept = false)
            return
        }
        if (BroadcastEngine.stateFlow.value.isRunning || GuestCall.currentRoom != null ||
            PodcastRecorder.state.value.status != PodcastStatus.IDLE) {
            // Ya estás en directo o en otra llamada: se rechaza sola.
            answer(call, accept = false)
            return
        }
        incoming.value = call
        showCallNotification(call)
    }

    fun answer(call: IncomingCall, accept: Boolean) {
        send(JSONObject().put("type", if (accept) "call-accept" else "call-decline")
            .put("room", call.room).put("callId", call.callId))
        if (incoming.value?.callId == call.callId) incoming.value = null
        cancelCallNotification()
    }

    fun dismissIncoming() {
        incoming.value = null
        cancelCallNotification()
    }

    private fun showCallNotification(call: IncomingCall) {
        val ctx = appContext ?: return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_CALLS, "Llamadas de amigos", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Cuando un amigo te llama para salir en su directo"
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
                )
                enableVibration(true)
            }
        )
        val open = Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val full = PendingIntent.getActivity(ctx, 1, open, flags)
        val accept = PendingIntent.getActivity(ctx, 2,
            Intent(open).putExtra(CallActivity.EXTRA_ACCEPT, true), flags)
        val decline = PendingIntent.getActivity(ctx, 3,
            Intent(open).putExtra(CallActivity.EXTRA_DECLINE, true), flags)
        val name = nameOf(call.fromId) ?: call.fromName
        val n = NotificationCompat.Builder(ctx, CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(if (call.kind == "podcast") "🎙️ $name te llama" else "📞 $name te llama")
            .setContentText(when {
                call.kind == "podcast" -> if (call.fromGuest) "Para hablar en el podcast en el que está" else "Para hablar en su podcast"
                call.priv -> "🔒 Llamada privada: solo vosotros"
                call.fromGuest -> "Para salir en el directo en el que está"
                else -> "Para salir en su directo"
            })
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(true)
            .setTimeoutAfter(45_000)
            .setContentIntent(full)
            .setFullScreenIntent(full, true)
            .addAction(0, "Rechazar", decline)
            .addAction(0, "Aceptar", accept)
            .build()
        try { nm.notify(NOTIF_CALL, n) } catch (e: SecurityException) { Log.w(TAG, "Sin permiso de notificaciones", e) }
    }

    private fun cancelCallNotification() {
        appContext?.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_CALL)
    }
}
