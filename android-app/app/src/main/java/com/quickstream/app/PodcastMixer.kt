package com.quickstream.app

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Mezcla para el podcast con amigos: tu voz y la de cada amigo llegan por separado
 * desde LiveKit (ver GuestCall.audioTap), cada una a su ritmo. Se guardan en una
 * pequeña cola por persona (ver [VoiceQueue]) y un reloj propio saca, cada 10 ms, justo el sonido que
 * toca de todas a la vez, sumado. Si alguien se retrasa o se corta, en su hueco va
 * silencio: el episodio nunca se acelera ni se desfasa.
 *
 * [out] recibe PCM mono de 16 bits a PodcastStore.SAMPLE_RATE.
 */
class PodcastMixer(private val out: (ByteArray) -> Unit) {
    private val rate = PodcastStore.SAMPLE_RATE
    private val lock = Any()
    private val queues = mutableMapOf<String, VoiceQueue>()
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
        synchronized(lock) { queues.clear() }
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

    private fun push(who: String, samples: ShortArray) =
        synchronized(lock) { queues.getOrPut(who) { VoiceQueue(rate) }.push(samples) }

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
            val mix = IntArray(n)
            synchronized(lock) {
                for (q in queues.values) q.addInto(mix)
            }
            val bytes = ByteArray(n * 2)
            for (i in 0 until n) {
                val v = mix[i].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                bytes[2 * i] = v.toByte()
                bytes[2 * i + 1] = (v shr 8).toByte()
            }
            written += n
            try { out(bytes) } catch (e: Exception) { Log.w("PodcastMixer", "escribir", e) }
        }
    }
}

/**
 * Cola de la voz de una persona. El sonido llega a golpes (de 10 en 10 ms, o varios juntos)
 * y sale a ritmo fijo: hasta tener [margin] guardado no empieza a sonar, y si se vacía lo
 * vuelve a reunir. Así un retraso deja una pausa corta en vez de un chorro de microcortes.
 * Al parar y al arrancar, la voz baja y sube en 5 ms para que no haga «clic».
 */
class VoiceQueue(private val rate: Int) {
    private val margin = rate * 120 / 1000
    private val limit = rate * 400 / 1000
    private val fade = rate * 5 / 1000
    private val data = ShortArray(rate)
    private var head = 0
    private var size = 0
    private var playing = false
    private var rising = 0

    fun push(s: ShortArray) {
        for (v in s) {
            if (size == data.size) drop(1)
            data[(head + size) % data.size] = v
            size++
        }
        // Los relojes no van exactos: si se acumula demasiado, se vuelve al margen de una vez.
        if (size > limit) { drop(size - margin); rising = fade }
    }

    private fun drop(n: Int) { head = (head + n) % data.size; size -= n }

    /** Suma en [mix] lo que toca; lo que falte se queda en silencio. */
    fun addInto(mix: IntArray) {
        if (!playing) {
            if (size < margin) return
            playing = true
            rising = fade
        }
        val k = minOf(mix.size, size)
        val ends = size < mix.size
        for (i in 0 until k) {
            var v = data[(head + i) % data.size].toInt()
            if (rising > 0) { v = v * (fade - rising) / fade; rising-- }
            if (ends && k - i <= fade) v = v * (k - i) / fade
            mix[i] += v
        }
        drop(k)
        if (ends) playing = false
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
