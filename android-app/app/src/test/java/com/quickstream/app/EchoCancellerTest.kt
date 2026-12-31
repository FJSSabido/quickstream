package com.quickstream.app

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

class EchoCancellerTest {
    private val rate = SoundMixer.RATE
    private val hop = EchoCanceller.HOP
    private val seconds = 20

    private fun db(x: FloatArray, pick: (Int) -> Boolean): Double {
        var e = 0.0; var c = 0
        for (i in 10 * rate until x.size) if (pick(i)) { e += x[i].toDouble() * x[i]; c++ }
        return 10 * log10(e / c / 32768 / 32768 + 1e-12)
    }

    private fun singing(i: Int) = i % (4 * rate) < 5 * rate / 2

    @Test
    fun `quita la musica del altavoz y deja la voz`() {
        val rnd = Random(9)
        val n = seconds * rate
        // Dos canales con notas y golpes, distintos en cada lado.
        val left = FloatArray(n); val right = FloatArray(n)
        for (b in 0 until seconds * 4) {
            val notes = List(5) { 80 * Math.pow(2.0, rnd.nextInt(48) / 12.0) }
            val pan = rnd.nextFloat()
            for (i in 0 until rate / 4) {
                val t = i.toDouble() / rate
                var v = 0.0
                for (f in notes) for (h in 1..6) v += sin(2 * PI * f * h * t) / h
                v = v * 2200 * Math.exp(-3 * t) + (rnd.nextDouble() * 2 - 1) * 9000 * Math.exp(-25 * t)
                left[b * rate / 4 + i] = (v * (0.4 + 0.6 * pan)).toFloat()
                right[b * rate / 4 + i] = (v * (1 - 0.6 * pan)).toFloat()
            }
        }
        // La habitación: cada altavoz con su eco, y una pizca de distorsión del altavoz.
        fun room(seed: Int) = Random(seed).let { r -> List(60) { (240 + r.nextInt(2400)) to (r.nextFloat() - 0.5f) * 0.12f * Math.exp(-it / 20.0).toFloat() } }
        val rl = room(1); val rr = room(2)
        fun out(x: FloatArray, i: Int) = if (i < 0) 0f else tanh(x[i] / 40000f) * 40000f
        val echo = FloatArray(n) { i -> var v = 0f; for ((d, g) in rl) v += g * out(left, i - d); for ((d, g) in rr) v += g * out(right, i - d); v }
        val voice = FloatArray(n) { i ->
            if (!singing(i)) 0f else {
                val t = i.toDouble() / rate
                val p = 2 * PI * 260 * t + 3 * sin(2 * PI * 5.5 * t)
                (1200 * (sin(p) + 0.5 * sin(2 * p) + 0.3 * sin(3 * p) + 0.2 * sin(7 * p))).toFloat()
            }
        }
        val result = FloatArray(n)
        val c = EchoCanceller()
        val t0 = System.nanoTime()
        for (b in 0 until n / hop) {
            val mic = FloatArray(hop) { echo[b * hop + it] + voice[b * hop + it] + (rnd.nextFloat() - 0.5f) * 10 }
            c.process(mic, FloatArray(2 * hop) { if (it % 2 == 0) left[b * hop + it / 2] else right[b * hop + it / 2] })
            System.arraycopy(mic, 0, result, b * hop, hop)
        }
        val us = (System.nanoTime() - t0) / 1000 / (n / hop)
        val pause = { i: Int -> i % (4 * rate) in 11 * rate / 4 until 31 * rate / 8 }
        val before = db(echo, pause); val after = db(result, pause)
        // La voz que sale, frente a la que entró (un bloque antes).
        val lost = FloatArray(n) { if (it < hop) 0f else result[it] - voice[it - hop] }
        val sung = { i: Int -> i % (4 * rate) in rate / 4 until 9 * rate / 4 }
        val clean = db(voice, sung) - db(lost, sung)
        println("eco %.1f -> %.1f dB; voz %.1f dB sobre lo que sobra (antes %.1f); $us us".format(before, after, clean, db(voice, sung) - db(echo, sung)))
        assertTrue("$before -> $after", after < before - 18)
        assertTrue("$clean", clean > 20)
    }

    @Test
    fun `sin musica la voz pasa intacta`() {
        val c = EchoCanceller()
        val x = FloatArray(2 * rate) { (3000 * sin(2 * PI * 440 * it / rate)).toFloat() }
        for (b in 0 until x.size / hop) {
            val mic = x.copyOfRange(b * hop, (b + 1) * hop)
            c.process(mic, FloatArray(2 * hop))
            if (b > 2) for (i in 0 until hop) assertTrue(kotlin.math.abs(mic[i] - x[(b - 1) * hop + i]) < 3f)
        }
    }
}
