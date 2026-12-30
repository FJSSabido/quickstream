package com.quickstream.app

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Una expulsión recibida. [id]: con qué identidad estabas en la llamada. [direct]: te
 * expulsaron a ti; si no, caíste con [who] (le invitaste, o entraste por la misma rama).
 */
data class Expulsion(val id: String, val at: Long, val direct: Boolean, val who: String, val sorry: Boolean)

/** Las cuentas de tu perfil. Los espectadores no te incluyen a ti, igual que el 👁 del directo. */
data class ProfileStats(
    val maxViewers: Int = 0,
    val totalViewers: Int = 0,
    /** Espectadores a la vez, de media, en todo el tiempo que has emitido. */
    val averageViewers: Double = 0.0,
    val callsMade: Int = 0,
    val callsJoined: Int = 0,
    val expulsions: List<Expulsion> = emptyList(),
)

/**
 * Tu perfil: espectadores de tus directos, llamadas y expulsiones. Se guarda solo en este
 * móvil (QuickStream no tiene cuentas). Se usa desde el hilo principal.
 */
object Profile {
    private const val KEY = "profile"
    private const val MAX_EXPULSIONS = 100
    private lateinit var prefs: SharedPreferences
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    val stats = MutableStateFlow(ProfileStats())
    private var liveMs = 0L
    private var viewerMs = 0L

    // El directo en marcha.
    private val seen = HashSet<String>()
    private var current = 0
    private var since = 0L

    fun init(context: Context) {
        if (job != null) return
        prefs = context.applicationContext.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
        load()
        job = scope.launch {
            BroadcastEngine.stateFlow.collect { s ->
                addTime()
                if (s.isLive) {
                    current = maxOf(0, s.viewerCount - 1)
                    since = SystemClock.elapsedRealtime()
                    if (current > stats.value.maxViewers) { stats.value = stats.value.copy(maxViewers = current); save() }
                } else if (since != 0L && !s.isRunning) {
                    since = 0L
                    current = 0
                    seen.clear()
                    save()
                }
            }
        }
    }

    private fun addTime() {
        if (since == 0L) return
        val now = SystemClock.elapsedRealtime()
        val dt = now - since
        since = now
        liveMs += dt
        viewerMs += dt * current
        if (liveMs > 0) stats.value = stats.value.copy(averageViewers = viewerMs.toDouble() / liveMs)
    }

    /** Al abrir el perfil en pleno directo: cuenta el tiempo hasta ahora. */
    fun refresh() { addTime(); save() }

    /** Entra un espectador. El primero de cada directo no suma: se cuenta como tu propio visor. */
    fun viewerJoined(viewerId: String) {
        if (job == null || !seen.add(viewerId) || seen.size == 1) return
        stats.value = stats.value.copy(totalViewers = stats.value.totalViewers + 1)
        addTime()
        save()
    }

    fun callMade() { if (job != null) { stats.value = stats.value.copy(callsMade = stats.value.callsMade + 1); save() } }
    fun callJoined() { if (job != null) { stats.value = stats.value.copy(callsJoined = stats.value.callsJoined + 1); save() } }

    // ---- Expulsiones y disculpas ----

    /** Te han expulsado y aún no te has disculpado: hay que hacerlo antes de otra llamada. */
    val needsApology: Boolean get() = stats.value.expulsions.any { !it.sorry }
    /** Ya te disculpaste: entras en las llamadas con 🙏 junto al nombre. */
    val apologised: Boolean get() = stats.value.expulsions.isNotEmpty() && !needsApology

    /**
     * Apunta una expulsión, una sola vez por llamada: puede saberse por el servidor (con
     * detalles) y porque LiveKit te saca (sin ellos, [who] vacío).
     */
    fun recordExpulsion(id: String, direct: Boolean, who: String, at: Long) {
        if (job == null || id.isEmpty()) return
        val list = stats.value.expulsions
        val old = list.firstOrNull { it.id == id }
        if (old != null && (old.who.isNotEmpty() || who.isEmpty())) return
        val e = Expulsion(id, if (at > 0) at else System.currentTimeMillis(), direct, who, old?.sorry ?: false)
        stats.value = stats.value.copy(expulsions = (list.filter { it.id != id } + e).sortedBy { it.at }.takeLast(MAX_EXPULSIONS))
        save()
    }

    fun apologise() {
        stats.value = stats.value.copy(expulsions = stats.value.expulsions.map { it.copy(sorry = true) })
        save()
    }

    fun describe(id: String): String {
        val e = stats.value.expulsions.firstOrNull { it.id == id }
        return when {
            e == null || e.who.isEmpty() -> "Te han expulsado de la llamada."
            e.direct -> "Te han expulsado a ti de la llamada."
            else -> "Han expulsado a ${e.who} y, como estabais relacionados por las invitaciones, también has salido tú."
        }
    }

    private fun load() {
        val o = try { JSONObject(prefs.getString(KEY, "{}")!!) } catch (e: Exception) { JSONObject() }
        liveMs = o.optLong("liveMs")
        viewerMs = o.optLong("viewerMs")
        val arr = o.optJSONArray("expulsions") ?: JSONArray()
        stats.value = ProfileStats(
            maxViewers = o.optInt("max"), totalViewers = o.optInt("total"),
            averageViewers = if (liveMs > 0) viewerMs.toDouble() / liveMs else 0.0,
            callsMade = o.optInt("made"), callsJoined = o.optInt("joined"),
            expulsions = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map {
                Expulsion(it.optString("id"), it.optLong("at"), it.optBoolean("direct"), it.optString("who"), it.optBoolean("sorry"))
            },
        )
    }

    private fun save() {
        val s = stats.value
        val arr = JSONArray()
        s.expulsions.forEach {
            arr.put(JSONObject().put("id", it.id).put("at", it.at).put("direct", it.direct).put("who", it.who).put("sorry", it.sorry))
        }
        prefs.edit().putString(KEY, JSONObject().put("liveMs", liveMs).put("viewerMs", viewerMs).put("max", s.maxViewers)
            .put("total", s.totalViewers).put("made", s.callsMade).put("joined", s.callsJoined)
            .put("expulsions", arr).toString()).apply()
    }
}
