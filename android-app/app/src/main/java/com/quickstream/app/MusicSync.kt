package com.quickstream.app

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Mide cuánto se desvía tu voz de la música que se envía. Cantas con lo que oyes, y eso sale
 * del móvil y vuelve por el micro con un retraso distinto en cada uno. Por el altavoz, el
 * micro capta también la música: comparándola con la original se ve el retraso exacto.
 *
 * Se comparan [SECONDS] segundos a la vez, dando el mismo peso a todas las frecuencias (así la
 * medida es fina aunque la música se oiga bajita y haya alguien cantando encima).
 */
class MusicSync {
    private val mic = FloatArray(SIZE)
    private val music = FloatArray(SIZE)
    private var filled = 0
    private var skip = 0
    private var micSum = 0f
    private var musicSum = 0f

    /** Lo último medido, a la espera de que otra medida lo confirme. */
    private var candidate: Int? = null

    fun reset() { filled = 0; skip = 0; micSum = 0f; musicSum = 0f; candidate = null }

    /** Añade lo captado y lo enviado a la vez ([sent], estéreo). True cuando ya hay bastante para medir. */
    fun add(heard: FloatArray, sent: FloatArray): Boolean {
        for (i in heard.indices) {
            micSum += heard[i]
            musicSum += (sent[2 * i] + sent[2 * i + 1]) / 2
            if (++skip == STEP) {
                if (filled < SIZE) { mic[filled] = micSum / STEP; music[filled] = musicSum / STEP; filled++ }
                skip = 0; micSum = 0f; musicSum = 0f
            }
        }
        return filled == SIZE
    }

    /** Copia de lo guardado para medirlo en otro hilo; empieza a reunir lo siguiente. */
    fun take(): Pair<FloatArray, FloatArray> {
        filled = 0
        return mic.copyOf() to music.copyOf()
    }

    /**
     * Con dos medidas seguidas iguales, cuántas muestras (a 48 kHz) hay que retrasar más la
     * música; negativo si va tarde. Null si no está claro.
     */
    fun confirm(found: Int?): Int? {
        val before = candidate
        candidate = found
        return if (found != null && before != null && abs(found - before) <= CONFIRM * STEP) found else null
    }

    companion object {
        private const val STEP = 6 // de 48 a 8 kHz
        private const val SIZE = 32768
        const val SECONDS = SIZE * STEP / SoundMixer.RATE
        private const val CONFIRM = 16 // 2 ms
        private const val MAX_LAG = 3200 // 400 ms

        /** Cuántas muestras a 48 kHz llega [mic] después de [music]; null si no se oye la música. */
        fun measure(mic: FloatArray, music: FloatArray): Int? {
            if (rms(music) < 50 || rms(mic) < 1) return null
            val n = SIZE * 2 // con ceros detrás, para que el final no se mezcle con el principio
            val ar = mic.copyOf(n); val ai = FloatArray(n)
            val br = music.copyOf(n); val bi = FloatArray(n)
            val fft = Fft(n)
            fft.forward(ar, ai); fft.forward(br, bi)
            // De 200 a 3400 Hz: por debajo el altavoz no suena, y por encima ya no hay señal.
            val lo = n * 200 / 8000; val hi = n * 3400 / 8000
            for (k in 0 until n) {
                val f = if (k <= n / 2) k else n - k
                val re = ar[k] * br[k] + ai[k] * bi[k]
                val im = ai[k] * br[k] - ar[k] * bi[k]
                val m = hypot(re, im)
                if (f < lo || f > hi || m < 1e-6f) { ar[k] = 0f; ai[k] = 0f } else { ar[k] = re / m; ai[k] = -im / m }
            }
            fft.forward(ar, ai) // la inversa (con el signo ya cambiado)
            fun at(lag: Int) = abs(ar[(lag + n) % n])
            var best = 0
            var sum = 0.0
            for (l in -MAX_LAG..MAX_LAG) {
                if (at(l) > at(best)) best = l
                sum += at(l).toDouble() * at(l)
            }
            val typical = sqrt(sum / (2 * MAX_LAG + 1)).toFloat()
            // En música muy repetida, un compás más tarde también se parece: si hay duda, no se toca.
            val second = (-MAX_LAG..MAX_LAG).maxOf { if (abs(it - best) > 160) at(it) else 0f }
            if (at(best) < 7 * typical || at(best) < 1.5f * second) return null
            return best * STEP
        }

        private fun rms(x: FloatArray) = sqrt(x.sumOf { it.toDouble() * it } / x.size)
    }
}
