package com.quickstream.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Transformada rápida de Fourier de [n] puntos (potencia de 2), sobre los propios arrays. */
class Fft(private val n: Int) {
    private val cosT = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
    private val sinT = FloatArray(n / 2) { -sin(2 * PI * it / n).toFloat() }
    private val swap = IntArray(n).also { r ->
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            r[i] = j
        }
    }

    fun forward(re: FloatArray, im: FloatArray) {
        for (i in 1 until n) {
            val j = swap[i]
            if (i < j) { val a = re[i]; re[i] = re[j]; re[j] = a; val b = im[i]; im[i] = im[j]; im[j] = b }
        }
        var len = 2
        while (len <= n) {
            val half = len / 2
            val step = n / len
            var s = 0
            while (s < n) {
                for (k in 0 until half) {
                    val wr = cosT[k * step]; val wi = sinT[k * step]
                    val p = s + k; val q = p + half
                    val xr = re[q] * wr - im[q] * wi
                    val xi = re[q] * wi + im[q] * wr
                    re[q] = re[p] - xr; im[q] = im[p] - xi
                    re[p] = re[p] + xr; im[p] = im[p] + xi
                }
                s += len
            }
            len *= 2
        }
    }

    fun inverse(re: FloatArray, im: FloatArray) {
        forward(im, re) // cambiar parte real por imaginaria da la inversa
        val s = 1f / n
        for (i in 0 until n) { re[i] = re[i] * s; im[i] = im[i] * s }
    }
}

/**
 * Quita del micro la música que sale por el altavoz y deja tu voz. Conoce la música original,
 * así que aprende cómo la cambia el camino altavoz-habitación-micro (un filtro de
 * [PARTS] × 10 ms por cada altavoz) y resta el resultado. Lo que el filtro no acierta (el
 * altavoz distorsiona) se atenúa después, solo en las frecuencias donde domina.
 *
 * El filtro es un Kalman por frecuencias: aprende deprisa cuando solo suena la música y casi se
 * para cuando cantas, sin tener que adivinar cuándo lo haces.
 *
 * Trabaja en bloques de [HOP] muestras y devuelve la voz un bloque más tarde.
 */
class EchoCanceller {
    private val fft = Fft(N)
    // De cada altavoz: los últimos bloques de música y el filtro, por frecuencias.
    private val xr = Array(2) { Array(PARTS) { FloatArray(BINS) } }
    private val xi = Array(2) { Array(PARTS) { FloatArray(BINS) } }
    private val wr = Array(2) { Array(PARTS) { FloatArray(BINS) } }
    private val wi = Array(2) { Array(PARTS) { FloatArray(BINS) } }
    /** Cuánto se puede equivocar aún cada parte del filtro. */
    private val doubt = Array(2) { Array(PARTS) { FloatArray(BINS) } }
    private val past = Array(2) { FloatArray(N) }
    private val near = FloatArray(BINS)
    private var newest = 0
    private var tidy = 0
    private val re = FloatArray(N)
    private val im = FloatArray(N)

    // Segundo paso: atenuar los restos.
    private val window = FloatArray(2 * HOP) { sin(PI * (it + 0.5) / (2 * HOP)).toFloat() }
    private val lastError = FloatArray(HOP)
    private val lastEcho = FloatArray(HOP)
    private val tail = FloatArray(HOP)
    private val errorPower = FloatArray(BINS)
    private val echoPower = FloatArray(BINS)
    private val leak = FloatArray(BINS)
    private val gain = FloatArray(BINS)

    init { reset() }

    /** Empieza a aprender de cero (al cambiar el retraso de la música). */
    fun reset() {
        for (c in 0..1) for (p in 0 until PARTS) {
            wr[c][p].fill(0f); wi[c][p].fill(0f); doubt[c][p].fill(START)
        }
        near.fill(0f)
        leak.fill(1f)
        gain.fill(1f)
    }

    /** [mic]: lo captado; sale con tu voz, un bloque después. [music]: estéreo, 10 ms por delante de como llega al micro. */
    fun process(mic: FloatArray, music: FloatArray) {
        newest = (newest + PARTS - 1) % PARTS
        for (c in 0..1) {
            val h = past[c]
            System.arraycopy(h, HOP, h, 0, N - HOP)
            for (i in 0 until HOP) h[N - HOP + i] = music[2 * i + c]
            System.arraycopy(h, 0, re, 0, N); im.fill(0f)
            fft.forward(re, im)
            System.arraycopy(re, 0, xr[c][newest], 0, BINS)
            System.arraycopy(im, 0, xi[c][newest], 0, BINS)
        }
        // Lo que se espera oír de la música.
        re.fill(0f); im.fill(0f)
        for (c in 0..1) for (p in 0 until PARTS) {
            val a = xr[c][(newest + p) % PARTS]; val b = xi[c][(newest + p) % PARTS]
            val u = wr[c][p]; val v = wi[c][p]
            for (k in 0 until BINS) { re[k] += a[k] * u[k] - b[k] * v[k]; im[k] += a[k] * v[k] + b[k] * u[k] }
        }
        mirror()
        fft.inverse(re, im)
        val echo = FloatArray(HOP) { re[N - HOP + it] }
        val error = FloatArray(HOP) { mic[it] - echo[it] }
        learn(error)
        clean(error, echo, mic)
    }

    private fun learn(error: FloatArray) {
        re.fill(0f); im.fill(0f)
        System.arraycopy(error, 0, re, N - HOP, HOP)
        fft.forward(re, im)
        val share = HOP.toFloat() / N
        for (k in 0 until BINS) {
            val e = re[k] * re[k] + im[k] * im[k]
            near[k] = if (near[k] == 0f) e else near[k] * 0.9f + e * 0.1f
            var d = near[k] + 1f
            for (c in 0..1) for (p in 0 until PARTS) {
                val q = (newest + p) % PARTS
                val a = xr[c][q][k]; val b = xi[c][q][k]
                d += share * doubt[c][p][k] * (a * a + b * b)
            }
            for (c in 0..1) for (p in 0 until PARTS) {
                val q = (newest + p) % PARTS
                val a = xr[c][q][k]; val b = xi[c][q][k]
                val g = doubt[c][p][k] / d
                wr[c][p][k] += g * (a * re[k] + b * im[k])
                wi[c][p][k] += g * (a * im[k] - b * re[k])
                val w2 = wr[c][p][k] * wr[c][p][k] + wi[c][p][k] * wi[c][p][k]
                doubt[c][p][k] = KEEP * (1 - share * g * (a * a + b * b)) * doubt[c][p][k] + (1 - KEEP) * w2 + 1e-9f
            }
        }
        // Cada parte solo puede durar un bloque; se repasan unas pocas cada vez, por turnos.
        repeat(4) {
            val c = tidy % 2; val p = tidy / 2 % PARTS
            tidy = (tidy + 1) % (2 * PARTS)
            System.arraycopy(wr[c][p], 0, re, 0, BINS); System.arraycopy(wi[c][p], 0, im, 0, BINS)
            mirror()
            fft.inverse(re, im)
            for (i in HOP until N) re[i] = 0f
            im.fill(0f)
            fft.forward(re, im)
            System.arraycopy(re, 0, wr[c][p], 0, BINS); System.arraycopy(im, 0, wi[c][p], 0, BINS)
        }
    }

    private fun clean(error: FloatArray, echo: FloatArray, out: FloatArray) {
        // El eco esperado y lo que queda, en ventanas de dos bloques.
        re.fill(0f); im.fill(0f)
        for (i in 0 until HOP) { re[i] = lastEcho[i] * window[i]; re[HOP + i] = echo[i] * window[HOP + i] }
        fft.forward(re, im)
        for (k in 0 until BINS) echoPower[k] += (re[k] * re[k] + im[k] * im[k] - echoPower[k]) * 0.4f
        re.fill(0f); im.fill(0f)
        for (i in 0 until HOP) { re[i] = lastError[i] * window[i]; re[HOP + i] = error[i] * window[HOP + i] }
        fft.forward(re, im)
        for (k in 0 until BINS) {
            errorPower[k] += (re[k] * re[k] + im[k] * im[k] - errorPower[k]) * 0.4f
            if (echoPower[k] > 1e3f) {
                // La parte de eco que siempre queda: lo mínimo que se ve cuando no cantas.
                val r = errorPower[k] / echoPower[k]
                leak[k] = if (r < leak[k]) leak[k] + (r - leak[k]) * 0.15f else minOf(1f, leak[k] * 1.0006f)
            }
            val rest = 6 * leak[k] * echoPower[k]
            val want = ((errorPower[k] - rest) / (errorPower[k] + 1f)).coerceIn(FLOOR, 1f)
            gain[k] += (want - gain[k]) * (if (want > gain[k]) 0.6f else 0.3f)
        }
        for (k in 0 until BINS) {
            val g = (gain[maxOf(0, k - 1)] + gain[k] * 2 + gain[minOf(BINS - 1, k + 1)]) / 4
            re[k] *= g; im[k] *= g
        }
        mirror()
        fft.inverse(re, im)
        for (i in 0 until HOP) { out[i] = tail[i] + re[i] * window[i]; tail[i] = re[HOP + i] * window[HOP + i] }
        System.arraycopy(error, 0, lastError, 0, HOP)
        System.arraycopy(echo, 0, lastEcho, 0, HOP)
    }

    /** La mitad de arriba del espectro de un sonido es el reflejo de la de abajo. */
    private fun mirror() {
        im[0] = 0f; im[N / 2] = 0f
        for (k in 1 until N / 2) { re[N - k] = re[k]; im[N - k] = -im[k] }
    }

    companion object {
        const val HOP = 480 // 10 ms
        private const val N = 1024
        private const val BINS = N / 2 + 1
        private const val PARTS = 12
        private const val START = 0.01f
        private const val KEEP = 0.9995f
        private const val FLOOR = 0.05f // -26 dB
    }
}
