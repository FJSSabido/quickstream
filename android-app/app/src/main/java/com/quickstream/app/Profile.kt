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
data class Expulsion(
    val id: String, val at: Long, val direct: Boolean, val who: String, val sorry: Boolean,
    /** Ya pasaron 3 llamadas sin expulsiones: no deja icono junto al nombre. */
    val cleared: Boolean = false,
) {
    /** Caíste con otro. Sin detalles ([who] vacío) no se sabe: cuenta como directa. */
    val proxy: Boolean get() = !direct && who.isNotEmpty()
}

/** Las cuentas de tu perfil. Los espectadores no te incluyen a ti, igual que el 👁 del directo. */
data class ProfileStats(
    val maxViewers: Int = 0,
    val totalViewers: Int = 0,
    /** Espectadores a la vez, de media, en todo el tiempo que has emitido. */
    val averageViewers: Double = 0.0,
    val callsMade: Int = 0,
    val callsJoined: Int = 0,
    val expulsions: List<Expulsion> = emptyList(),
    /** Llamadas seguidas sin expulsión desde la última. */
    val cleanCalls: Int = 0,
) {
    private val marked get() = expulsions.filter { !it.cleared }
    val needsApology: Boolean get() = expulsions.any { !it.sorry }
    val apologised: Boolean get() = !needsApology && marked.isNotEmpty()
    /** Lo que sale junto al nombre por las expulsiones que aún dejan icono. */
    val icon: String get() = icon(marked.count { !it.proxy }, marked.count { it.proxy })
    /** Cuántas dejan icono (directas, por proximidad): las ya disculpadas o las que faltan. */
    fun marks(sorry: Boolean): Pair<Int, Int> =
        marked.filter { it.sorry == sorry }.let { l -> l.count { !it.proxy } to l.count { it.proxy } }

    /** Te unes a una llamada. En la tercera aún sale el icono; en la siguiente, ya no. */
    fun joined(): ProfileStats {
        val s = copy(callsJoined = callsJoined + 1)
        if (marked.isEmpty()) return s
        val clean = cleanCalls + 1
        return s.copy(cleanCalls = clean, expulsions = if (clean < CLEAN_CALLS) expulsions else expulsions.map { it.copy(cleared = true) })
    }

    /** Apunta [e]; si ya estaba sin detalles, solo los completa. */
    fun expelled(e: Expulsion): ProfileStats {
        val old = expulsions.firstOrNull { it.id == e.id }
        if (old != null && (old.who.isNotEmpty() || e.who.isEmpty())) return this
        val new = if (old == null) e else e.copy(sorry = old.sorry, cleared = old.cleared)
        return copy(cleanCalls = if (old == null) 0 else cleanCalls,
            expulsions = (expulsions.filter { it.id != e.id } + new).sortedBy { it.at }.takeLast(MAX_EXPULSIONS))
    }

    companion object {
        /** 🙏 directas, 🔗 por proximidad; con las dos, cuántas de cada. Igual que en livekit.js. */
        fun icon(direct: Int, proxy: Int) = when {
            direct > 0 && proxy > 0 -> "🙏$direct 🔗$proxy"
            proxy > 0 -> "🔗"
            else -> "🙏"
        }

        private const val MAX_EXPULSIONS = 100
        /** Llamadas sin expulsiones para que se quite el icono. */
        const val CLEAN_CALLS = 3
    }
}

/** Lo que cualquiera puede ver de un perfil: solo números, sin con quién fue cada expulsión. */
data class PublicStats(
    val maxViewers: Int, val totalViewers: Int, val averageViewers: Double,
    val callsMade: Int, val callsJoined: Int, val direct: Int, val proxy: Int,
    /** Cuándo lo mandó su móvil al servidor. */
    val at: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject().put("max", maxViewers).put("total", totalViewers).put("avg", averageViewers)
        .put("made", callsMade).put("joined", callsJoined).put("direct", direct).put("proxy", proxy).put("at", at)

    companion object {
        fun of(s: ProfileStats) = PublicStats(s.maxViewers, s.totalViewers, s.averageViewers, s.callsMade, s.callsJoined,
            s.expulsions.count { !it.proxy }, s.expulsions.count { it.proxy })

        fun parse(o: JSONObject) = PublicStats(o.optInt("max"), o.optInt("total"), o.optDouble("avg", 0.0),
            o.optInt("made"), o.optInt("joined"), o.optInt("direct"), o.optInt("proxy"), o.optLong("at"))
    }
}

/**
 * Tu perfil: espectadores de tus directos, llamadas y expulsiones. Se guarda en este móvil
 * (QuickStream no tiene cuentas) y sus números son públicos: ver [PublicStats] y Friends. Se usa desde el hilo principal.
 */
object Profile {
    private const val KEY = "profile"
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
    fun callJoined() { if (job != null) { stats.value = stats.value.joined(); save() } }

    // ---- Expulsiones y disculpas ----

    /** Te han expulsado y aún no te has disculpado: hay que hacerlo antes de otra llamada. */
    val needsApology: Boolean get() = stats.value.needsApology
    /** Ya te disculpaste y aún no han pasado 3 llamadas: entras con el icono junto al nombre. */
    val apologised: Boolean get() = stats.value.apologised

    /**
     * Apunta una expulsión, una sola vez por llamada: puede saberse por el servidor (con
     * detalles) y porque LiveKit te saca (sin ellos, [who] vacío).
     */
    fun recordExpulsion(id: String, direct: Boolean, who: String, at: Long) {
        if (job == null || id.isEmpty()) return
        stats.value = stats.value.expelled(Expulsion(id, if (at > 0) at else System.currentTimeMillis(), direct, who, false))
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
            callsMade = o.optInt("made"), callsJoined = o.optInt("joined"), cleanCalls = o.optInt("clean"),
            expulsions = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map {
                Expulsion(it.optString("id"), it.optLong("at"), it.optBoolean("direct"), it.optString("who"), it.optBoolean("sorry"), it.optBoolean("cleared"))
            },
        )
    }

    private fun save() {
        val s = stats.value
        val arr = JSONArray()
        s.expulsions.forEach {
            arr.put(JSONObject().put("id", it.id).put("at", it.at).put("direct", it.direct).put("who", it.who).put("sorry", it.sorry).put("cleared", it.cleared))
        }
        prefs.edit().putString(KEY, JSONObject().put("liveMs", liveMs).put("viewerMs", viewerMs).put("max", s.maxViewers)
            .put("total", s.totalViewers).put("made", s.callsMade).put("joined", s.callsJoined).put("clean", s.cleanCalls)
            .put("expulsions", arr).toString()).apply()
    }
}
