package com.quickstream.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow

enum class PodcastStatus { IDLE, RECORDING, PAUSED, SAVING }

data class PodcastState(
    val status: PodcastStatus = PodcastStatus.IDLE,
    /** Tiempo grabado (sin contar las pausas) en el último cambio de estado. */
    val elapsedMs: Long = 0,
    /** Preparando el episodio: de 0 a 1. */
    val progress: Float = 0f
)

/**
 * Graba el micrófono para el podcast, con o sin emisión en marcha.
 *
 * Sin emisión abre el micrófono por su cuenta. Emitiendo, Android no deja abrirlo dos
 * veces de forma fiable, así que toma una copia de lo que capta WebRTC (lo mismo que
 * se reenvía a YouTube/Twitch). Al empezar o parar la emisión se pasa de una fuente a
 * la otra sin cortar el episodio; puede faltar una fracción de segundo en el cambio.
 *
 * El botón Micro de la emisión no le afecta: el podcast tiene su propia pausa.
 * Todo se llama desde el hilo principal, salvo [onSamples].
 */
object PodcastRecorder {

    private const val TAG = "PodcastRecorder"

    val state = MutableStateFlow(PodcastState())

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var appContext: Context? = null
    private var writer: PodcastStore.WavWriter? = null
    @Volatile private var paused = false

    var currentId: String? = null
        private set
    private var createdAt = 0L
    private var consentAt = 0L

    private var ownMic: OwnMic? = null
    private var tapped: WebRtcClient? = null
    private var mixer: PodcastMixer? = null

    /** ¿Grabando la conversación con amigos (ver PodcastCall)? */
    val isMixing: Boolean get() = mixer != null

    /**
     * Con amigos en el podcast, el micro lo lleva LiveKit: se graba la mezcla de tu voz
     * y la de cada amigo (ver PodcastMixer) en vez del micrófono propio.
     */
    fun startMix() {
        if (!isActive() || mixer != null) return
        stopSources()
        val m = PodcastMixer { pcm -> onSamples(pcm, PodcastStore.SAMPLE_RATE, 1) }
        mixer = m
        m.start()
        GuestCall.micTap = { pcm, rate -> m.onVoice("local", pcm, rate) }
        GuestCall.audioTap = { who, buf, bits, rate, ch, frames -> m.onAudio(who, buf, bits, rate, ch, frames) }
        GuestCall.refreshAudioTap()
        Log.i(TAG, "Grabando la conversación con amigos")
    }

    /**
     * Emitiendo, ha entrado alguien en la llamada: su voz llega por LiveKit y no por el
     * micro de la emisión, así que hay que grabar la mezcla o no se le oiría en el episodio.
     */
    fun onLiveGuests() {
        if (!isActive() || mixer != null) return
        startMix()
        GuestCall.notice("🎙️ El podcast graba también a quien está en la llamada. Avísale.")
    }

    /** Se acaba la conversación: vuelve al micrófono propio (o al de la emisión). */
    fun stopMix() {
        val m = mixer ?: return
        mixer = null
        GuestCall.micTap = null
        GuestCall.audioTap = null
        GuestCall.refreshAudioTap()
        m.stop()
        if (isActive()) {
            val webRtc = BroadcastEngine.currentWebRtc()
            if (webRtc != null) attach(webRtc) else startOwnMic()
        }
    }

    /** Tiempo grabado ahora mismo, para el cronómetro de la pantalla. */
    fun elapsedMs(): Long = synchronized(lock) { writer?.let { PodcastStore.bytesToMs(it.dataBytes) } } ?: 0L

    fun start(context: Context): Boolean {
        if (state.value.status != PodcastStatus.IDLE) return false
        val ctx = context.applicationContext
        appContext = ctx
        val id = PodcastStore.newId()
        createdAt = System.currentTimeMillis()
        consentAt = createdAt
        // Los datos van desde el principio: si la app se cierra, el episodio se recupera con ellos.
        PodcastStore.writeMeta(ctx, id, PodcastStore.defaultTitle(createdAt), "", createdAt, 0, true, consentAt)
        synchronized(lock) { writer = PodcastStore.WavWriter(PodcastStore.wavFile(ctx, id)) }
        currentId = id
        paused = false
        state.value = PodcastState(PodcastStatus.RECORDING)
        val webRtc = BroadcastEngine.currentWebRtc()
        when {
            BroadcastEngine.stateFlow.value.guestMode -> onLiveGuests() // ya hay alguien en la llamada
            webRtc != null -> attach(webRtc)
            else -> startOwnMic()
        }
        return true
    }

    fun pause() {
        if (state.value.status != PodcastStatus.RECORDING) return
        paused = true
        state.value = PodcastState(PodcastStatus.PAUSED, elapsedMs())
    }

    fun resume() {
        if (state.value.status != PodcastStatus.PAUSED) return
        paused = false
        state.value = PodcastState(PodcastStatus.RECORDING, elapsedMs())
    }

    /**
     * Deja de grabar y prepara el `.m4a` en un hilo aparte. [done] llega en el hilo
     * principal con el episodio, o null si no se pudo (o no había nada grabado).
     */
    fun finish(done: (Episode?) -> Unit) {
        val s = state.value.status
        if (s != PodcastStatus.RECORDING && s != PodcastStatus.PAUSED) return
        val ctx = appContext ?: return
        val id = currentId ?: return
        PodcastCall.end() // los amigos salen de la conversación
        stopSources()
        val w = synchronized(lock) { writer.also { writer = null } }
        try { w?.close() } catch (e: Exception) { Log.w(TAG, "cerrar wav", e) }
        state.value = PodcastState(PodcastStatus.SAVING, PodcastStore.bytesToMs(w?.dataBytes ?: 0))
        Thread({
            val ep = convert(ctx, id, createdAt, consentAt) { p ->
                main.post { if (state.value.status == PodcastStatus.SAVING) state.value = state.value.copy(progress = p) }
            }
            main.post {
                currentId = null
                state.value = PodcastState()
                done(ep)
            }
        }, "podcast-encode").start()
    }

    /** De `.wav` a `.m4a`. También sirve para las grabaciones que se quedaron a medias. */
    fun convert(ctx: Context, id: String, createdAt: Long? = null, consentAt: Long? = null,
                onProgress: (Float) -> Unit = {}): Episode? {
        val wav = PodcastStore.wavFile(ctx, id)
        val bytes = (wav.length() - 44).coerceAtLeast(0)
        if (bytes < PodcastStore.SAMPLE_RATE * 2) { // menos de un segundo: no hay episodio
            PodcastStore.delete(ctx, id)
            return null
        }
        return try {
            PodcastStore.encode(wav, PodcastStore.audioFile(ctx, id), onProgress = onProgress)
            val old = try {
                org.json.JSONObject(java.io.File(PodcastStore.dir(ctx), "$id.json").readText())
            } catch (e: Exception) { null }
            val created = createdAt ?: old?.optLong("createdAt")?.takeIf { it > 0 } ?: wav.lastModified()
            PodcastStore.writeMeta(
                ctx, id, old?.optString("title")?.takeIf { it.isNotBlank() } ?: PodcastStore.defaultTitle(created),
                old?.optString("description").orEmpty(), created, PodcastStore.bytesToMs(bytes),
                old?.optBoolean("consent") ?: true, consentAt ?: old?.optLong("consentAt") ?: created
            )
            wav.delete()
            PodcastStore.load(ctx, id)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo preparar el episodio $id", e)
            PodcastStore.audioFile(ctx, id).delete()
            null // el .wav se queda: se vuelve a intentar la próxima vez
        }
    }

    // ------------------------------------------------------------------------
    // De dónde llega el sonido

    /** La emisión acaba de preparar WebRTC: se deja el micrófono propio y se toma su copia. */
    fun onWebRtcReady(client: WebRtcClient) {
        if (!isActive() || mixer != null) return
        attach(client)
    }

    /** WebRTC ya se ha liberado: el podcast vuelve a abrir el micrófono por su cuenta. */
    fun onWebRtcReleased() {
        tapped = null
        // Con invitados en el directo se grababa la mezcla: también se ha acabado.
        if (mixer != null) stopMix() else if (isActive()) startOwnMic()
    }

    private fun isActive() = state.value.status == PodcastStatus.RECORDING || state.value.status == PodcastStatus.PAUSED

    private fun attach(client: WebRtcClient) {
        stopOwnMic()
        tapped?.takeIf { it !== client }?.setPodcastTap(null)
        tapped = client
        client.setPodcastTap { data, rate, channels -> if (tapped === client) onSamples(data, rate, channels) }
        Log.i(TAG, "Grabando desde la emisión")
    }

    private fun stopSources() {
        mixer?.let { m ->
            mixer = null
            GuestCall.micTap = null
            GuestCall.audioTap = null
            GuestCall.refreshAudioTap()
            m.stop()
        }
        stopOwnMic()
        tapped?.setPodcastTap(null)
        tapped = null
    }

    private fun startOwnMic() {
        if (ownMic != null) return
        ownMic = try { OwnMic { onSamples(it, PodcastStore.SAMPLE_RATE, 1) }.also { it.start() } } catch (e: Exception) {
            Log.e(TAG, "No se pudo abrir el micrófono", e)
            null
        }
        Log.i(TAG, "Grabando con el micrófono propio: ${ownMic != null}")
    }

    private fun stopOwnMic() {
        ownMic?.stop()
        ownMic = null
    }

    private fun onSamples(data: ByteArray, rate: Int, channels: Int) {
        if (paused || rate != PodcastStore.SAMPLE_RATE) return
        val pcm = if (channels == 2) downmix(data) else data
        synchronized(lock) {
            try { writer?.write(pcm) } catch (e: Exception) { Log.w(TAG, "escribir", e) }
        }
    }

    fun downmix(st: ByteArray): ByteArray {
        val out = ByteArray(st.size / 2)
        for (k in 0 until st.size / 4) {
            val l = ((st[4 * k + 1].toInt() shl 8) or (st[4 * k].toInt() and 0xFF)).toShort().toInt()
            val r = ((st[4 * k + 3].toInt() shl 8) or (st[4 * k + 2].toInt() and 0xFF)).toShort().toInt()
            val m = (l + r) / 2
            out[2 * k] = m.toByte(); out[2 * k + 1] = (m shr 8).toByte()
        }
        return out
    }
}

/**
 * El micrófono abierto por la app (podcast y audios del chat), con la misma ruta que usa la emisión
 * (VOICE_RECOGNITION, sin procesado del fabricante) para que suene igual al pasar
 * de una a otra.
 */
class OwnMic(private val onPcm: (ByteArray) -> Unit) {
    @Volatile private var running = true
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private val followMic: (android.media.AudioDeviceInfo?) -> Unit = { record?.setPreferredDevice(it) }

    @SuppressLint("MissingPermission")
    fun start() {
        val min = AudioRecord.getMinBufferSize(
            PodcastStore.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, PodcastStore.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 9600) * 2
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); throw IllegalStateException("AudioRecord") }
        record = rec
        rec.preferredDevice = ExternalMic.current
        rec.startRecording()
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            rec.release(); record = null
            throw IllegalStateException("Micrófono ocupado")
        }
        thread = Thread({
            val buf = ByteArray(1920) // 20 ms
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) onPcm(if (n == buf.size) buf else buf.copyOf(n))
                else if (n < 0) break
            }
        }, "own-mic").apply { start() }
        ExternalMic.follow(followMic)
    }

    fun stop() {
        running = false
        ExternalMic.unfollow(followMic)
        try { record?.stop() } catch (e: Exception) { }
        thread?.join(500)
        record?.release()
        record = null
    }
}
