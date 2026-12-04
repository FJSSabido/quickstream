package com.quickstream.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CopyOnWriteArrayList

private const val TAG = "Restreamer"

/** Plataformas a las que se puede reenviar la emisión. */
enum class StreamPlatform(
    val label: String,
    // Se prueba en orden: primero la conexión cifrada (RTMPS) y, si la red no la
    // deja pasar, la normal.
    val ingestUrls: List<String>,
    /** Página donde cada plataforma enseña la clave de retransmisión. */
    val keyHelpUrl: String
) {
    YOUTUBE(
        "YouTube",
        // Solo cifrado: antes, si fallaba RTMPS se reintentaba por rtmp:// y la
        // clave viajaba en claro (alguien en la red podía forzar ese fallo).
        listOf("rtmps://a.rtmps.youtube.com:443/live2"),
        "https://www.youtube.com/live_dashboard"
    ),
    TWITCH(
        "Twitch",
        listOf("rtmps://ingest.global-contribute.live-video.net:443/app"),
        "https://dashboard.twitch.tv/settings/stream"
    );

    /**
     * Enlace público del directo a partir de lo que escriba el usuario: el nombre
     * del canal, su @usuario o la dirección completa. La clave de retransmisión no
     * dice de qué canal es, así que hay que pedírselo una vez.
     *  - Twitch: twitch.tv/usuario (siempre muestra el directo si lo hay).
     *  - YouTube: youtube.com/@canal/live, que lleva al directo en curso del canal.
     *    Si se pega el enlace de un directo concreto (watch?v=…, youtu.be/…), se usa tal cual.
     */
    fun publicUrl(input: String): String? {
        val s = input.trim().removeSuffix("/")
        if (s.isEmpty() || s.contains(' ')) return null
        val path = s.replace(Regex("^(?i)(https?://)?(www\\.|m\\.)?"), "")
        return when (this) {
            TWITCH -> {
                val name = path.removePrefix("twitch.tv/").removePrefix("@").substringBefore('/').substringBefore('?')
                if (!name.matches(Regex("[A-Za-z0-9_]{3,25}"))) null else "https://www.twitch.tv/${name.lowercase()}"
            }
            YOUTUBE -> when {
                path.startsWith("youtu.be/", true) || path.contains("watch?v=") || path.contains("/live/") ->
                    "https://${if (path.startsWith("youtu.be/", true)) "" else "www."}$path"
                path.startsWith("youtube.com/", true) -> {
                    val rest = path.substring("youtube.com/".length).removeSuffix("/live")
                    if (rest.isEmpty()) null else "https://www.youtube.com/$rest/live"
                }
                path.startsWith("UC") && path.length == 24 -> "https://www.youtube.com/channel/$path/live"
                path.contains('/') -> null
                else -> "https://www.youtube.com/@${path.removePrefix("@")}/live"
            }
        }
    }
}

enum class RestreamStatus { OFF, READY, CONNECTING, LIVE, RETRYING, ERROR }

data class RestreamDestination(
    val enabled: Boolean = false,
    val status: RestreamStatus = RestreamStatus.OFF,
    val message: String? = null
)

/**
 * Reenvía la emisión a YouTube y/o Twitch a la vez que a los espectadores del
 * enlace. Se comprime una sola vez ([RestreamEncoder]) y se manda a cada
 * plataforma activa por su propia conexión RTMP ([RtmpPublisher]).
 *
 * Cada plataforma se puede encender o apagar en cualquier momento: antes de
 * empezar (se conectará al iniciar la transmisión) o en pleno directo. Si la
 * conexión se corta, se reintenta sola mientras siga encendida.
 */
object Restreamer {

    val state = MutableStateFlow(StreamPlatform.values().associateWith { RestreamDestination() })

    private val main = Handler(Looper.getMainLooper())
    private var prefs: SharedPreferences? = null
    private var client: WebRtcClient? = null
    private var encoder: RestreamEncoder? = null
    @Volatile private var streamInfo: RtmpPublisher.StreamInfo? = null
    @Volatile private var micMuted = false
    @Volatile private var hasVideo = true

    private class Active(val platform: StreamPlatform, val publisher: RtmpPublisher)
    private val publishers = CopyOnWriteArrayList<Active>()
    private val retryCount = mutableMapOf<StreamPlatform, Int>()

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
        state.value = StreamPlatform.values().associateWith { p ->
            val on = prefs?.getBoolean("restream_on_${p.name}", false) == true && hasKey(p)
            RestreamDestination(enabled = on, status = if (on) RestreamStatus.READY else RestreamStatus.OFF)
        }
    }

    fun streamKey(p: StreamPlatform): String? = prefs?.getString("streamKey_${p.name}", null)?.takeIf { it.isNotBlank() }

    fun hasKey(p: StreamPlatform) = streamKey(p) != null

    /** Enlace público donde se ve el directo en la plataforma (null = aún no se ha indicado el canal). */
    fun channelUrl(p: StreamPlatform): String? =
        prefs?.getString("channel_${p.name}", null)?.takeIf { it.isNotBlank() }

    /** Lo que escribió el usuario como canal, tal cual, para volver a mostrárselo. */
    fun channelInput(p: StreamPlatform): String? =
        prefs?.getString("channelInput_${p.name}", null)?.takeIf { it.isNotBlank() }

    /** Guarda el canal; devuelve false si no se entiende lo escrito. */
    fun saveChannel(p: StreamPlatform, input: String?): Boolean {
        val raw = input?.trim().orEmpty()
        if (raw.isEmpty()) {
            prefs?.edit()?.remove("channel_${p.name}")?.remove("channelInput_${p.name}")?.apply()
            return true
        }
        val url = p.publicUrl(raw) ?: return false
        prefs?.edit()?.putString("channel_${p.name}", url)?.putString("channelInput_${p.name}", raw)?.apply()
        return true
    }

    fun saveKey(p: StreamPlatform, key: String?) {
        val clean = key?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null && clean == streamKey(p)) return // sin cambios: no se reconecta
        prefs?.edit()?.apply { if (clean == null) remove("streamKey_${p.name}") else putString("streamKey_${p.name}", clean) }?.apply()
        if (clean == null) setEnabled(p, false)
        else if (state.value[p]?.enabled == true) {
            // Clave cambiada con la plataforma encendida: se reconecta con la nueva.
            setEnabled(p, false); setEnabled(p, true)
        }
    }

    /** Enciende o apaga una plataforma (con o sin la emisión en marcha). */
    fun setEnabled(p: StreamPlatform, on: Boolean) {
        if (on && !hasKey(p)) return
        prefs?.edit()?.putBoolean("restream_on_${p.name}", on)?.apply()
        retryCount.remove(p)
        if (!on) {
            stopPublisher(p)
            update(p, RestreamDestination())
            if (publishers.isEmpty() && state.value.values.none { it.enabled }) stopEncoder()
            return
        }
        update(p, RestreamDestination(enabled = true, status = RestreamStatus.READY))
        if (client != null) startPlatform(p)
    }

    fun setMicMuted(muted: Boolean) {
        micMuted = muted
        encoder?.micMuted = muted
    }

    /** Con false, las plataformas ven la pantalla de «solo sonido» en vez de la imagen. */
    fun setHasVideo(on: Boolean) {
        hasVideo = on
        encoder?.hasVideo = on
    }

    /** La emisión acaba de arrancar (cámara/micrófono ya en marcha). */
    fun onBroadcastStarted(webRtc: WebRtcClient, micEnabled: Boolean, videoEnabled: Boolean) {
        client = webRtc
        micMuted = !micEnabled
        hasVideo = videoEnabled
        state.value.filter { it.value.enabled }.keys.forEach { startPlatform(it) }
    }

    /** La emisión se ha parado: se cierran las conexiones, pero se recuerda qué estaba encendido. */
    fun onBroadcastStopped() {
        main.removeCallbacksAndMessages(null)
        publishers.forEach { it.publisher.stop() }
        publishers.clear()
        stopEncoder()
        client = null
        state.value = state.value.mapValues { (_, d) ->
            if (d.enabled) RestreamDestination(true, RestreamStatus.READY) else RestreamDestination()
        }
    }

    // ------------------------------------------------------------------------

    private fun update(p: StreamPlatform, d: RestreamDestination) {
        state.value = state.value.toMutableMap().apply { put(p, d) }
    }

    private fun startPlatform(p: StreamPlatform) {
        val saved = streamKey(p) ?: return
        if (publishers.any { it.platform == p }) return
        ensureEncoder() ?: return
        update(p, RestreamDestination(true, RestreamStatus.CONNECTING, "Conectando…"))
        // También vale pegar la dirección completa (rtmp://servidor/app/clave), por
        // si la plataforma da otro servidor de entrada.
        val (urls, key) = if (saved.startsWith("rtmp://", true) || saved.startsWith("rtmps://", true)) {
            listOf(saved.substringBeforeLast('/')) to saved.substringAfterLast('/')
        } else p.ingestUrls to saved
        lateinit var pub: RtmpPublisher
        pub = RtmpPublisher(urls, key, object : RtmpPublisher.Listener {
            override fun onConnecting() {}
            override fun onPublishing() {
                main.post {
                    if (publishers.none { it.publisher === pub }) return@post
                    retryCount.remove(p)
                    update(p, RestreamDestination(true, RestreamStatus.LIVE, "En directo"))
                    encoder?.requestKeyFrame()
                }
            }
            override fun onFailed(message: String, authProblem: Boolean) {
                main.post {
                    if (publishers.none { it.publisher === pub }) return@post
                    stopPublisher(p)
                    if (authProblem) {
                        // Clave mala: reintentar no sirve de nada.
                        prefs?.edit()?.putBoolean("restream_on_${p.name}", false)?.apply()
                        update(p, RestreamDestination(false, RestreamStatus.ERROR, message))
                        return@post
                    }
                    val attempt = (retryCount[p] ?: 0) + 1
                    retryCount[p] = attempt
                    val delay = minOf(2000L shl minOf(attempt - 1, 3), 15000L)
                    update(p, RestreamDestination(true, RestreamStatus.RETRYING, "$message · reintentando…"))
                    main.postDelayed({
                        if (client != null && state.value[p]?.enabled == true) startPlatform(p)
                    }, delay)
                }
            }
        })
        publishers.add(Active(p, pub))
        // Sin los datos del códec todavía (el codificador acaba de arrancar), la
        // conexión se abre en cuanto lleguen: ver onStreamInfo.
        streamInfo?.let { pub.setStreamInfo(it); pub.start() }
    }

    private fun stopPublisher(p: StreamPlatform) {
        publishers.filter { it.platform == p }.forEach {
            it.publisher.stop()
            publishers.remove(it)
        }
    }

    private fun ensureEncoder(): RestreamEncoder? {
        encoder?.let { return it }
        val c = client ?: return null
        val enc = try {
            RestreamEncoder(c.eglContext(), object : RestreamEncoder.Output {
                override fun onStreamInfo(info: RtmpPublisher.StreamInfo) {
                    streamInfo = info
                    main.post {
                        publishers.forEach { a ->
                            if (!a.publisher.isPublishing) { a.publisher.setStreamInfo(info); a.publisher.start() }
                        }
                    }
                }
                override fun onVideoConfig(avcConfig: ByteArray) {
                    streamInfo = streamInfo?.copy(avcConfig = avcConfig)
                    val ts = lastVideoTs
                    publishers.forEach { it.publisher.updateVideoConfig(avcConfig, ts) }
                    encoder?.requestKeyFrame()
                }
                override fun onVideo(timestampMs: Int, data: ByteArray, keyFrame: Boolean) {
                    lastVideoTs = timestampMs
                    var needKey = false
                    publishers.forEach {
                        it.publisher.sendVideo(timestampMs, data, keyFrame)
                        if (it.publisher.needsKeyFrame) needKey = true
                    }
                    if (needKey) encoder?.requestKeyFrame()
                }
                override fun onAudio(timestampMs: Int, data: ByteArray) {
                    publishers.forEach { it.publisher.sendAudio(timestampMs, data) }
                }
            }).also { it.micMuted = micMuted; it.hasVideo = hasVideo; it.start() }
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo preparar el codificador", e)
            state.value.filter { it.value.enabled }.keys.forEach {
                update(it, RestreamDestination(true, RestreamStatus.ERROR, "Este móvil no puede comprimir el vídeo"))
            }
            return null
        }
        encoder = enc
        c.setRestreamTap(enc)
        main.removeCallbacks(bitrateControl)
        main.postDelayed(bitrateControl, 1000)
        return enc
    }

    @Volatile private var lastVideoTs = 0
    private var calmSeconds = 0

    /**
     * Control de congestión, como el "bitrate dinámico" de OBS: cada segundo se mira
     * si lo que hay que mandar se está acumulando (la red no da para el bitrate
     * actual). Si se acumula, se baja el bitrate un 25 %; si la red va holgada un
     * buen rato, se va subiendo poco a poco hasta el de partida.
     */
    private val bitrateControl = object : Runnable {
        override fun run() {
            val enc = encoder ?: return
            val backlog = publishers.filter { it.publisher.isPublishing }.maxOfOrNull { it.publisher.backlogMs() } ?: 0L
            val current = enc.videoBitrate
            if (backlog > 400) {
                calmSeconds = 0
                val lower = maxOf(MIN_BITRATE, (current * 0.75).toInt())
                if (lower != current) {
                    Log.i(TAG, "Red justa (retraso ${backlog} ms): vídeo a ${lower / 1000} kbps")
                    enc.setVideoBitrate(lower)
                }
            } else if (backlog < 100) {
                calmSeconds++
                if (calmSeconds >= 8 && current < RestreamEncoder.VIDEO_BITRATE) {
                    calmSeconds = 0
                    val higher = minOf(RestreamEncoder.VIDEO_BITRATE, (current * 1.15).toInt())
                    Log.i(TAG, "Red holgada: vídeo a ${higher / 1000} kbps")
                    enc.setVideoBitrate(higher)
                }
            }
            main.postDelayed(this, 1000)
        }
    }

    private const val MIN_BITRATE = 600_000

    private fun stopEncoder() {
        main.removeCallbacks(bitrateControl)
        val enc = encoder ?: return
        encoder = null
        streamInfo = null
        client?.setRestreamTap(null)
        enc.stop()
    }
}
