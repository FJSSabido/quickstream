package com.quickstream.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class VoiceLevelerTest {
    private val rate = 48000

    /** Frases de 1,5 s con pausas de 0,8 s, a [voiceDb], sobre un fondo a [noiseDb]. */
    private fun speech(seconds: Int, voiceDb: Double, noiseDb: Double): FloatArray {
        val rnd = Random(1)
        val v = 32768 * 10.0.pow(voiceDb / 20) * sqrt(2.0)
        val z = 32768 * 10.0.pow(noiseDb / 20) * sqrt(3.0)
        return FloatArray(seconds * rate) { i ->
            val talk = talking(i)
            ((if (talk) v * sin(2 * PI * 220 * i / rate) else 0.0) + z * (rnd.nextDouble() * 2 - 1)).toFloat()
        }
    }
    private fun talking(i: Int) = i % (rate * 23 / 10) < rate * 3 / 2

    private fun db(x: FloatArray, from: Int, keep: (Int) -> Boolean): Double {
        val s = (from until x.size).filter(keep)
        return 10 * log10(s.sumOf { x[it].toDouble() * x[it] } / s.size / 32768 / 32768)
    }

    @Test
    fun `una voz baja y otra alta acaban igual de fuertes`() {
        val low = speech(20, -42.0, -75.0).also { VoiceLeveler(rate, true).process(it) }
        val high = speech(20, -12.0, -60.0).also { VoiceLeveler(rate, true).process(it) }
        val a = db(low, 10 * rate, ::talking)
        val b = db(high, 10 * rate, ::talking)
        assertEquals(-20.0, a, 1.5)
        assertEquals(-20.0, b, 1.5)
    }

    @Test
    fun `en las pausas baja el fondo y no sube la voz`() {
        val raw = speech(20, -30.0, -60.0)
        val out = raw.copyOf().also { VoiceLeveler(rate, true).process(it) }
        // El final de cada pausa, con la puerta ya cerrada.
        val pause = { i: Int -> i % (rate * 23 / 10) > rate * 22 / 10 }
        val voiceGain = db(out, 10 * rate, ::talking) - db(raw, 10 * rate, ::talking)
        val noiseGain = db(out, 10 * rate, pause) - db(raw, 10 * rate, pause)
        assertEquals(12.0, voiceGain - noiseGain, 1.0)
    }

    @Test
    fun `solo ruido no se amplifica`() {
        val raw = speech(20, -120.0, -55.0)
        val out = raw.copyOf().also { VoiceLeveler(rate, false).process(it) }
        assertTrue(db(out, rate) { true } <= db(raw, rate) { true } + 1)
    }

    @Test
    fun `un golpe no satura`() {
        val x = speech(10, -40.0, -75.0)
        for (i in 8 * rate until 8 * rate + rate / 10) x[i] = (20000 * sin(2 * PI * 300 * i / rate)).toFloat()
        VoiceLeveler(rate, true).process(x)
        assertTrue(x.all { abs(it) <= 32768f })
        // Pasado el primer milisegundo queda por debajo del techo, sin redondear.
        assertTrue((8 * rate + rate / 500 until 8 * rate + rate / 10).all { abs(x[it]) < 0.9f * 32768 })
    }
}
