package com.quickstream.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/** Un episodio grabado. Todo se guarda en la memoria privada de la app. */
data class Episode(
    val id: String,
    val title: String,
    val description: String,
    val createdAt: Long,
    val durationMs: Long,
    /** Quien grabó marcó «solo hablo yo o quien participa sabe que es para un podcast». */
    val consent: Boolean,
    val consentAt: Long,
    val audio: File,
    /** Duración antes del último recorte; 0 si no hay recorte que deshacer. */
    val undoDurationMs: Long = 0,
    /** Cuándo se publicó en Spreaker (0 si no se ha publicado) y su página allí. */
    val publishedAt: Long = 0,
    val publishedUrl: String = ""
) {
    val published: Boolean get() = publishedAt > 0
    /** Copia de cómo estaba antes del último recorte. */
    val backup: File get() = File(audio.path + ".bak")
    val canUndoTrim: Boolean get() = undoDurationMs > 0 && backup.exists()
}

/**
 * Episodios del podcast: cada uno es un `.m4a` y un `.json` con sus datos en
 * `files/podcast/`. Mientras se graba, el audio va a un `.wav` que se escribe sobre la
 * marcha: si la app se cierra de golpe, lo grabado sigue ahí y se recupera al volver.
 */
object PodcastStore {

    private const val TAG = "PodcastStore"
    const val SAMPLE_RATE = 48000
    private const val BITRATE = 128_000

    fun dir(context: Context) = File(context.filesDir, "podcast").apply { mkdirs() }

    fun wavFile(context: Context, id: String) = File(dir(context), "$id.wav")
    fun audioFile(context: Context, id: String) = File(dir(context), "$id.m4a")
    private fun metaFile(context: Context, id: String) = File(dir(context), "$id.json")

    fun newId(): String = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
        .format(java.util.Date())

    fun defaultTitle(at: Long): String = "Episodio del " +
        java.text.SimpleDateFormat("d/M/yyyy HH:mm", java.util.Locale("es", "ES")).format(java.util.Date(at))

    fun writeMeta(context: Context, id: String, title: String, description: String, createdAt: Long,
                  durationMs: Long, consent: Boolean, consentAt: Long, undoDurationMs: Long = 0,
                  publishedAt: Long = 0, publishedUrl: String = "") {
        val json = JSONObject()
            .put("title", title).put("description", description).put("createdAt", createdAt)
            .put("durationMs", durationMs).put("consent", consent).put("consentAt", consentAt)
            .put("undoDurationMs", undoDurationMs)
            .put("publishedAt", publishedAt).put("publishedUrl", publishedUrl)
        val f = metaFile(context, id)
        val tmp = File(f.path + ".tmp")
        tmp.writeText(json.toString())
        tmp.renameTo(f)
    }

    fun update(context: Context, e: Episode) =
        writeMeta(context, e.id, e.title, e.description, e.createdAt, e.durationMs, e.consent, e.consentAt, e.undoDurationMs,
            e.publishedAt, e.publishedUrl)

    fun list(context: Context): List<Episode> = dir(context).listFiles { f -> f.name.endsWith(".json") }
        .orEmpty()
        .mapNotNull { load(context, it.nameWithoutExtension) }
        .sortedByDescending { it.createdAt }

    fun load(context: Context, id: String): Episode? = try {
        val audio = audioFile(context, id)
        if (!audio.exists()) null else {
            val j = JSONObject(metaFile(context, id).readText())
            Episode(
                id, j.optString("title", defaultTitle(j.optLong("createdAt"))), j.optString("description"),
                j.optLong("createdAt"), j.optLong("durationMs"), j.optBoolean("consent"),
                j.optLong("consentAt"), audio, j.optLong("undoDurationMs"),
                j.optLong("publishedAt"), j.optString("publishedUrl")
            )
        }
    } catch (e: Exception) { null }

    fun delete(context: Context, id: String) {
        audioFile(context, id).delete()
        metaFile(context, id).delete()
        wavFile(context, id).delete()
        File(audioFile(context, id).path + ".bak").delete()
    }

    /** Grabaciones que se quedaron a medias (la app se cerró sin terminar). */
    fun orphanWavs(context: Context, except: String?): List<String> =
        dir(context).listFiles { f -> f.name.endsWith(".wav") }.orEmpty()
            .map { it.nameWithoutExtension }.filter { it != except }

    // ------------------------------------------------------------------------
    // WAV que se va escribiendo

    class WavWriter(val file: File) {
        private val raf = RandomAccessFile(file, "rw")
        var dataBytes = if (raf.length() >= 44) raf.length() - 44 else 0L
            private set

        init {
            if (raf.length() < 44) { raf.setLength(0); raf.write(header(0)) }
            raf.seek(44 + dataBytes)
        }

        fun write(pcm: ByteArray, len: Int = pcm.size) {
            raf.write(pcm, 0, len)
            dataBytes += len
        }

        fun close() {
            try { raf.seek(0); raf.write(header(dataBytes)) } finally { raf.close() }
        }
    }

    private fun header(dataBytes: Long): ByteArray {
        val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt((36 + dataBytes).toInt()).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(dataBytes.toInt())
        return b.array()
    }

    fun bytesToMs(bytes: Long) = bytes / 2 * 1000 / SAMPLE_RATE

    // ------------------------------------------------------------------------
    // De WAV a M4A, con el volumen ajustado

    /**
     * Convierte la grabación a `.m4a` (AAC). Antes ajusta el volumen para que la voz
     * suene a un nivel parecido al de otros podcasts: el micrófono se graba "en crudo"
     * y suele quedar bajo. Los picos sueltos (una tos, un golpe) se suavizan en vez de
     * limitar la subida de todo lo demás.
     */
    fun encode(wav: File, out: File, bitrate: Int = BITRATE, onProgress: (Float) -> Unit) {
        val total = (wav.length() - 44).coerceAtLeast(0)
        val gain = measureGain(wav, total)
        Log.i(TAG, "Codificando ${wav.name}: ${bytesToMs(total)} ms, ganancia x%.2f".format(gain))

        val tmp = File(out.path + ".tmp")
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(tmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        val info = MediaCodec.BufferInfo()
        val raf = RandomAccessFile(wav, "r")
        raf.seek(44)
        val chunk = ByteArray(8192)
        var read = 0L
        var inputDone = false
        var lastReport = 0L
        try {
            // Sin esperas: el codificador de AAC pide trozos muy pequeños (unos 20 ms), y
            // esperar en cada uno hacía que preparar el episodio tardara lo mismo que durarlo.
            var finished = false
            while (!finished) {
                var busy = false
                while (!inputDone) {
                    val i = codec.dequeueInputBuffer(0)
                    if (i < 0) break
                    busy = true
                    val buf = codec.getInputBuffer(i)!!
                    buf.clear()
                    val want = minOf(chunk.size.toLong(), buf.remaining().toLong(), total - read).toInt() and 1.inv()
                    val n = if (want > 0) raf.read(chunk, 0, want) else -1
                    val pts = read / 2 * 1_000_000L / SAMPLE_RATE
                    if (n <= 0) {
                        codec.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        applyGain(chunk, n, gain)
                        buf.put(chunk, 0, n)
                        codec.queueInputBuffer(i, 0, n, pts, 0)
                        read += n
                        if (read - lastReport > SAMPLE_RATE * 2 * 5) {
                            lastReport = read
                            onProgress(read.toFloat() / total.coerceAtLeast(1))
                        }
                    }
                }
                while (true) {
                    val o = codec.dequeueOutputBuffer(info, if (busy) 0 else 5_000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        continue
                    }
                    if (o < 0) break
                    busy = true
                    val buf = codec.getOutputBuffer(o)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && track >= 0) muxer.writeSampleData(track, buf, info)
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { finished = true; break }
                }
            }
        } finally {
            raf.close()
            try { codec.stop() } catch (e: Exception) { }
            codec.release()
            try { muxer.stop() } catch (e: Exception) { }
            muxer.release()
        }
        Log.i(TAG, "Episodio listo: ${out.name}, ${tmp.length() / 1024} KB")
        if (!tmp.renameTo(out)) throw IllegalStateException("No se pudo guardar el episodio")
        onProgress(1f)
    }

    /**
     * Cuánto subir el volumen: que la voz quede en torno a -19 dBFS de media (sin contar
     * los silencios), sin pasar de x16 y sin que más del 0,1 % de las muestras toquen el
     * techo.
     */
    private fun measureGain(wav: File, total: Long): Float {
        val block = SAMPLE_RATE / 20 // 50 ms
        val hist = LongArray(1024)
        var voicedEnergy = 0.0
        var voicedSamples = 0L
        var samples = 0L
        RandomAccessFile(wav, "r").use { raf ->
            raf.seek(44)
            val bytes = ByteArray(block * 2)
            var left = total
            while (left > 1) {
                val n = raf.read(bytes, 0, minOf(bytes.size.toLong(), left).toInt() and 1.inv())
                if (n <= 0) break
                left -= n
                var energy = 0.0
                val count = n / 2
                for (k in 0 until count) {
                    val s = ((bytes[2 * k + 1].toInt() shl 8) or (bytes[2 * k].toInt() and 0xFF)).toShort().toInt()
                    energy += s.toDouble() * s
                    hist[minOf(abs(s) shr 5, 1023)]++
                }
                samples += count
                val rmsDb = 20 * log10(sqrt(energy / count) / 32768 + 1e-9)
                if (rmsDb > -50) { voicedEnergy += energy; voicedSamples += count }
            }
        }
        if (voicedSamples == 0L || samples == 0L) return 1f
        val rmsDb = 20 * log10(sqrt(voicedEnergy / voicedSamples) / 32768)
        var gain = 10.0.pow((-19 - rmsDb) / 20)
        // Percentil 99,9 de la amplitud
        var acc = 0L
        var p999 = 1023
        for (i in 1023 downTo 0) {
            acc += hist[i]
            if (acc > samples / 1000) { p999 = i; break }
        }
        val peak = (p999 + 1) * 32.0 / 32768
        gain = minOf(gain, 0.95 / peak, 16.0)
        return gain.coerceAtLeast(0.5).toFloat()
    }

    /** Sube el volumen y redondea los picos por encima de 0,9 en vez de recortarlos. */
    private fun applyGain(pcm: ByteArray, len: Int, gain: Float) {
        if (gain == 1f) return
        val knee = 0.9f
        for (k in 0 until len / 2) {
            val s = ((pcm[2 * k + 1].toInt() shl 8) or (pcm[2 * k].toInt() and 0xFF)).toShort()
            var x = s / 32768f * gain
            val a = abs(x)
            if (a > knee) x = Math.copySign(knee + (1 - knee) * tanh((a - knee) / (1 - knee)), x)
            val v = (x * 32767f).toInt().coerceIn(-32768, 32767)
            pcm[2 * k] = v.toByte()
            pcm[2 * k + 1] = (v shr 8).toByte()
        }
    }

    // ------------------------------------------------------------------------
    // Recortar

    /** Deja solo lo que hay entre [startMs] y [endMs], sin volver a comprimir. */
    fun trim(context: Context, e: Episode, startMs: Long, endMs: Long): Episode {
        val tmp = File(e.audio.path + ".trim")
        val ex = MediaExtractor()
        ex.setDataSource(e.audio.path)
        ex.selectTrack(0)
        val fmt = ex.getTrackFormat(0)
        val muxer = MediaMuxer(tmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val track = muxer.addTrack(fmt)
        muxer.start()
        val buf = ByteBuffer.allocate(if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 65536)
        val info = MediaCodec.BufferInfo()
        ex.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        var first = -1L
        var last = 0L
        try {
            while (true) {
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                val t = ex.sampleTime
                if (t > endMs * 1000) break
                if (t >= startMs * 1000) {
                    if (first < 0) first = t
                    info.set(0, n, t - first, ex.sampleFlags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(track, buf, info)
                    last = t - first
                }
                ex.advance()
            }
        } finally {
            ex.release()
            try { muxer.stop() } catch (x: Exception) { }
            muxer.release()
        }
        if (first < 0) { tmp.delete(); throw IllegalArgumentException("No queda nada entre esos puntos") }
        // Lo de antes se guarda para poder deshacer este recorte (solo el último).
        e.backup.delete()
        if (!e.audio.renameTo(e.backup)) { tmp.delete(); throw IllegalStateException("No se pudo guardar el recorte") }
        if (!tmp.renameTo(e.audio)) {
            e.backup.renameTo(e.audio)
            throw IllegalStateException("No se pudo guardar el recorte")
        }
        val trimmed = e.copy(durationMs = last / 1000 + 21, undoDurationMs = e.durationMs)
        update(context, trimmed)
        return trimmed
    }

    /** Vuelve a dejar el episodio como estaba antes del último recorte. */
    fun undoTrim(context: Context, e: Episode): Episode {
        if (!e.canUndoTrim) throw IllegalStateException("No hay ningún recorte que deshacer")
        if (!e.backup.renameTo(e.audio)) throw IllegalStateException("No se pudo deshacer el recorte")
        val restored = e.copy(durationMs = e.undoDurationMs, undoDurationMs = 0)
        update(context, restored)
        return restored
    }
}
