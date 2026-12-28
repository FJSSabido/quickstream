package com.quickstream.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** m:ss */
fun audioTime(seconds: Int): String = "%d:%02d".format(seconds / 60, seconds % 60)

/**
 * Graba un audio para el chat. Solo hay chat mientras se emite, y entonces el
 * micrófono ya lo tiene abierto la emisión: se toma una copia de lo que capta, igual
 * que [PodcastRecorder]. El botón Micro no le afecta: con él apagado, el audio se
 * graba y en directo no se oye. Se llama desde el hilo principal.
 */
object ChatVoiceRecorder {
    private const val TAG = "ChatVoiceRecorder"
    const val MAX_MS = 5 * 60 * 1000L

    private val lock = Any()
    private var writer: PodcastStore.WavWriter? = null
    private var client: WebRtcClient? = null

    fun elapsedMs(): Long = synchronized(lock) { writer?.let { PodcastStore.bytesToMs(it.dataBytes) } } ?: 0L

    fun start(context: Context): Boolean {
        val webRtc = BroadcastEngine.currentWebRtc() ?: return false
        val file = File(context.cacheDir, "chat-voz.wav")
        file.delete()
        try {
            synchronized(lock) { writer = PodcastStore.WavWriter(file) }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "No se pudo crear el archivo", e)
            return false
        }
        client = webRtc
        webRtc.setChatVoiceTap { data, rate, channels ->
            if (rate == PodcastStore.SAMPLE_RATE) {
                val pcm = if (channels == 2) PodcastRecorder.downmix(data) else data
                synchronized(lock) {
                    try { writer?.write(pcm) } catch (e: java.io.IOException) { Log.w(TAG, "escribir", e) }
                }
            }
        }
        return true
    }

    /** Termina y devuelve la grabación (WAV), o null si no había ninguna o no se pudo guardar. */
    fun stop(): File? {
        client?.setChatVoiceTap(null)
        client = null
        return synchronized(lock) {
            val w = writer ?: return null
            writer = null
            try { w.close(); w.file } catch (e: java.io.IOException) { null }
        }
    }

    /** Comprime la grabación para mandarla. */
    suspend fun encode(wav: File): ByteArray = withContext(Dispatchers.IO) {
        val out = File(wav.path + ".m4a")
        try {
            PodcastStore.encode(wav, out, bitrate = 64_000) { }
            out.readBytes()
        } finally {
            out.delete()
        }
    }
}

/** Qué audio del chat está sonando y por dónde va. */
data class ChatAudioState(
    val url: String? = null,
    val playing: Boolean = false,
    val positionMs: Int = 0,
    val failed: Boolean = false
)

/** Reproduce los audios del chat, de uno en uno. Se llama desde el hilo principal. */
object ChatAudioPlayer {
    private const val MAX_BYTES = 9 * 1024 * 1024 // algo más que el tope del servidor (CHAT_FILES)
    val state = MutableStateFlow(ChatAudioState())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var player: MediaPlayer? = null
    private var job: Job? = null

    /** Empieza, pausa o sigue. */
    fun toggle(context: Context, url: String) {
        val current = player
        if (state.value.url == url && current != null) {
            if (current.isPlaying) pause() else resume(current)
            return
        }
        if (state.value.url == url && state.value.playing) { stop(); return } // aún descargándose
        stop()
        state.value = ChatAudioState(url, playing = true)
        val app = context.applicationContext
        job = scope.launch {
            val ready = withContext(Dispatchers.IO) { download(app, url)?.let { open(it) } }
            if (state.value.url != url) { ready?.release(); return@launch }
            if (ready == null) { state.value = ChatAudioState(url, failed = true); return@launch }
            player = ready
            ready.setOnCompletionListener {
                if (player === ready) {
                    job?.cancel()
                    ready.seekTo(0)
                    state.value = ChatAudioState(url)
                }
            }
            resume(ready)
        }
    }

    private fun resume(p: MediaPlayer) {
        p.start()
        state.value = state.value.copy(playing = true)
        job = scope.launch {
            while (true) {
                state.value = state.value.copy(positionMs = p.currentPosition)
                delay(200)
            }
        }
    }

    fun pause() {
        val p = player
        if (p == null) { stop(); return }
        job?.cancel()
        if (p.isPlaying) p.pause()
        state.value = state.value.copy(playing = false)
    }

    fun seek(url: String, positionMs: Int) {
        if (state.value.url != url) return
        player?.seekTo(positionMs)
        state.value = state.value.copy(positionMs = positionMs)
    }

    fun stop() {
        job?.cancel()
        player?.release()
        player = null
        state.value = ChatAudioState()
    }

    /** Al terminar la emisión: para y borra los audios descargados. */
    fun clear(context: Context) {
        stop()
        dir(context).deleteRecursively()
    }

    private fun dir(context: Context) = File(context.cacheDir, "chat-audio")

    private fun download(context: Context, url: String): File? {
        val file = File(dir(context).apply { mkdirs() }, url.substringAfterLast('/'))
        if (file.exists()) return file
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            try {
                if (conn.responseCode != 200 || conn.contentLength > MAX_BYTES) return null
                val tmp = File(file.path + ".tmp")
                conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                if (tmp.renameTo(file)) file else null
            } finally {
                conn.disconnect()
            }
        } catch (e: java.io.IOException) {
            null
        }
    }

    private fun open(file: File): MediaPlayer? {
        val p = MediaPlayer()
        return try {
            p.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            p.setDataSource(file.path)
            p.prepare()
            p
        } catch (e: Exception) { // IOException o IllegalStateException, según el móvil
            p.release()
            file.delete()
            null
        }
    }
}
