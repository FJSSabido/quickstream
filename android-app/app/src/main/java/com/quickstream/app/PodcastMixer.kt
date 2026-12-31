package com.quickstream.app

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Mezcla para el podcast con amigos: tu voz y la de cada amigo llegan por separado
 * desde LiveKit (ver GuestCall.audioTap), cada una a su ritmo. Se guardan en una
 * pequeña cola por persona (ver [VoiceQueue]) y un reloj propio saca, cada 10 ms, justo el sonido que
 * toca de todas a la vez, sumado. Si alguien se retrasa o se corta, en su hueco va
 * silencio: el episodio nunca se acelera ni se desfasa.
 *
 * Antes de sumarlas se iguala el volumen de cada voz (ver [VoiceLeveler]): el ajuste del
 * final (PodcastStore.encode) es el mismo para todas, y la más fuerte no dejaría subir a la más baja.
 *
 * [out] recibe PCM mono de 16 bits a PodcastStore.SAMPLE_RATE.
 */
class PodcastMixer(private val out: (ByteArray) -> Unit) {
    private val rate = PodcastStore.SAMPLE_RATE
    private val lock = Any()
    private val queues = mutableMapOf<String, VoiceQueue>()
    // Aparte de las colas: si alguien silencia y vuelve, se recuerda su volumen.
    private val levelers = mutableMapOf<String, VoiceLeveler>()
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "podcast-mixer").apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
        synchronized(lock) { queues.clear(); levelers.clear() }
    }

    /** Sonido de una persona, tal como lo da WebRTC (16 bits, cualquier frecuencia y canales). */
    fun onAudio(who: String, buf: ByteBuffer, bits: Int, srcRate: Int, channels: Int, frames: Int) {
        if (!running) return
        val samples = Pcm.toMono(buf, bits, srcRate, channels, frames) ?: return
        push(who, samples)
    }

    /** Lo mismo, ya en mono de 16 bits. */
    fun onVoice(who: String, pcm: ShortArray, srcRate: Int) {
        if (!running || pcm.isEmpty()) return
        push(who, if (srcRate == rate) pcm else Pcm.resample(pcm, srcRate))
    }

    private fun push(who: String, samples: ShortArray) = synchronized(lock) {
        val voice = FloatArray(samples.size) { samples[it].toFloat() }
        levelers.getOrPut(who) { VoiceLeveler(rate, expand = true) }.process(voice)
        queues.getOrPut(who) { VoiceQueue(rate) }.push(voice)
    }

    private fun loop() {
        val t0 = System.nanoTime()
        var written = 0L
        while (running) {
            try { Thread.sleep(10) } catch (e: InterruptedException) { break }
            val now = System.nanoTime()
            if (now < t0) continue
            val target = (now - t0) * rate / 1_000_000_000L
            val n = (target - written).toInt()
            if (n <= 0) continue
            write(n)
            written += n
        }
        // Lo que quedaba guardado en las colas: el final de la última frase.
        var left = synchronized(lock) { queues.values.maxOfOrNull { it.pending } ?: 0 }
        while (left > 0) { write(minOf(left, rate / 100)); left -= rate / 100 }
    }

    private fun write(n: Int) {
        val mix = FloatArray(n)
        synchronized(lock) { for (q in queues.values) q.addInto(mix) }
        val pcm = ShortArray(n) { (VoiceLeveler.softClip(mix[it] / 32768f) * 32767f).roundToInt().toShort() }
        try { out(Pcm.toBytes(pcm)) } catch (e: Exception) { Log.w("PodcastMixer", "escribir", e) }
    }
}

/**
 * Cola de la voz de una persona. El sonido llega a golpes (de 10 en 10 ms, o varios juntos)
 * y sale a ritmo fijo: hasta tener [margin] guardado no empieza a sonar, y si se vacía lo
 * vuelve a reunir. Así un retraso deja una pausa corta en vez de un chorro de microcortes.
 * El margen es amplio porque aquí no molesta: retrasa la grabación, no la conversación.
 * Al parar y al arrancar, la voz baja y sube en 5 ms para que no haga «clic».
 *
 * El reloj de cada móvil no va exacto, y en un episodio largo la cola se vacía o se llena
 * poco a poco: se corrige en los silencios, quitando o repitiendo un par de milisegundos.
 */
class VoiceQueue(private val rate: Int) {
    private val margin = rate * MARGIN_MS / 1000
    private val slack = rate * 40 / 1000
    private val nudge = rate * 2 / 1000
    private val limit = rate * LIMIT_MS / 1000
    private val fade = rate * 5 / 1000
    private val data = FloatArray(rate)
    private var head = 0
    private var size = 0
    private var playing = false
    private var rising = 0

    /** Lo que falta por sonar (nada, si aún estaba reuniendo el margen y no hay más que restos). */
    val pending: Int get() = if (playing) size else 0

    fun push(s: FloatArray) {
        for (v in s) {
            if (size == data.size) drop(1)
            data[(head + size) % data.size] = v
            size++
        }
        // Un atasco que llega de golpe: se vuelve al margen de una vez.
        if (size > limit) { drop(size - margin); rising = fade }
    }

    private fun drop(n: Int) { head = (head + n) % data.size; size -= n }

    private fun at(i: Int) = data[(head + i + data.size) % data.size]

    /** Suma en [mix] lo que toca; lo que falte se queda en silencio. */
    fun addInto(mix: FloatArray) {
        if (!playing) {
            if (size < margin) return
            playing = true
            rising = fade
        }
        val k = minOf(mix.size, size)
        val ends = size < mix.size
        val shift = if (ends) 0 else drift(k)
        for (i in 0 until k) {
            var v = at(i)
            if (shift != 0) { val w = (i + 1f) / k; v = v * (1 - w) + at(i + shift) * w }
            if (rising > 0) { v = v * (fade - rising) / fade; rising-- }
            if (ends && k - i <= fade) v = v * (k - i) / fade
            mix[i] += v
        }
        drop(k + shift)
        if (ends) playing = false
    }

    /** Muestras que saltar (o repetir, si es negativo) para volver al margen, solo en silencio. */
    private fun drift(k: Int): Int {
        val shift = when {
            size > margin + slack && size >= k + nudge -> nudge
            size < margin - slack && k > nudge -> -nudge
            else -> return 0
        }
        for (i in 0 until k) if (abs(at(i)) > QUIET) return 0
        return shift
    }

    companion object {
        const val MARGIN_MS = 240
        const val LIMIT_MS = 700
        private const val QUIET = 400f // -38 dB
    }
}

/** Pasa el sonido que da WebRTC a mono de 16 bits a PodcastStore.SAMPLE_RATE. */
object Pcm {
    private const val rate = PodcastStore.SAMPLE_RATE

    fun toMono(buf: ByteBuffer, bits: Int, srcRate: Int, channels: Int, frames: Int): ShortArray? {
        if (bits != 16 || frames <= 0 || channels <= 0 || srcRate <= 0) return null
        val b = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        b.rewind()
        val mono = ShortArray(frames)
        for (f in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) {
                val idx = (f * channels + c) * 2
                if (idx + 1 >= b.limit()) break
                sum += b.getShort(idx).toInt()
            }
            mono[f] = (sum / channels).toShort()
        }
        return if (srcRate == rate) mono else resample(mono, srcRate)
    }

    fun toBytes(s: ShortArray): ByteArray = ByteArray(s.size * 2).also { out ->
        for (i in s.indices) {
            val v = s[i].toInt()
            out[2 * i] = v.toByte()
            out[2 * i + 1] = (v shr 8).toByte()
        }
    }

    fun resample(src: ShortArray, srcRate: Int): ShortArray {
        val n = (src.size.toLong() * rate / srcRate).toInt().coerceAtLeast(1)
        val outArr = ShortArray(n)
        for (i in 0 until n) {
            val pos = i.toDouble() * srcRate / rate
            val i0 = pos.toInt().coerceAtMost(src.size - 1)
            val i1 = (i0 + 1).coerceAtMost(src.size - 1)
            val frac = pos - i0
            outArr[i] = (src[i0] * (1 - frac) + src[i1] * frac).toInt().toShort()
        }
        return outArr
    }
}
