package com.quickstream.app

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Mezcla para el podcast con amigos: tu voz y la de cada amigo llegan por separado
 * desde LiveKit (ver GuestCall.audioTap), cada una a su ritmo. Se guardan en una
 * pequeña cola por persona y un reloj propio saca, cada 10 ms, justo el sonido que
 * toca de todas a la vez, sumado. Si alguien se retrasa o se corta, en su hueco va
 * silencio: el episodio nunca se acelera ni se desfasa.
 *
 * [out] recibe PCM mono de 16 bits a PodcastStore.SAMPLE_RATE.
 */
class PodcastMixer(private val out: (ByteArray) -> Unit) {
    private val rate = PodcastStore.SAMPLE_RATE
    private val lock = Any()
    private val queues = mutableMapOf<String, Fifo>()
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
        synchronized(lock) { queues.getOrPut(who) { Fifo(rate) }.push(samples) }
    }

    private fun loop() {
        // 200 ms de margen para que las voces que llegan por internet estén a tiempo.
        val t0 = System.nanoTime() + 200_000_000L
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

    /** Cola circular de hasta un segundo; si se llena, se tira lo más viejo. */
    private class Fifo(capacity: Int) {
        private val data = ShortArray(capacity)
        private var head = 0
        private var size = 0

        fun push(s: ShortArray) {
            for (v in s) {
                if (size == data.size) { head = (head + 1) % data.size; size-- }
                data[(head + size) % data.size] = v
                size++
            }
        }

        /** Suma en [mix] lo que haya; lo que falte se queda en silencio. */
        fun addInto(mix: IntArray) {
            val k = minOf(mix.size, size)
            for (i in 0 until k) mix[i] += data[(head + i) % data.size].toInt()
            head = (head + k) % data.size
            size -= k
        }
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

    private fun resample(src: ShortArray, srcRate: Int): ShortArray {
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
