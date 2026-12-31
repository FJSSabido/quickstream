package com.quickstream.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VoiceQueueTest {
    private val rate = 48000
    private val ms = rate / 1000

    /** Voz constante que llega a golpes de [burst] ms y sale de 10 en 10 ms. */
    private fun play(total: Int, burst: Int, late: IntRange = IntRange.EMPTY): List<Float> {
        val q = VoiceQueue(rate)
        val out = mutableListOf<Float>()
        for (t in 0 until total step 10) {
            if (t % burst == 0 && t !in late) q.push(FloatArray(burst * ms) { 1000f })
            out += FloatArray(10 * ms).also { q.addInto(it) }.toList()
        }
        return out
    }

    @Test
    fun `a golpes de 60 ms no hay microcortes`() {
        assertTrue(play(3000, 60).drop(300 * ms).all { it == 1000f })
    }

    @Test
    fun `un retraso de 150 ms no se nota`() {
        val q = VoiceQueue(rate)
        val out = mutableListOf<Float>()
        for (t in 0 until 3000 step 10) {
            if (t !in 1000 until 1150) q.push(FloatArray(10 * ms) { 1000f })
            if (t == 1150) q.push(FloatArray(150 * ms) { 1000f }) // lo atrasado, junto
            out += FloatArray(10 * ms).also { q.addInto(it) }.toList()
        }
        assertTrue(out.drop(300 * ms).all { it == 1000f })
    }

    @Test
    fun `un corte largo deja una sola pausa`() {
        val out = play(3000, 20, late = 1000..1500).drop(300 * ms)
        val cuts = out.zipWithNext().count { (a, b) -> a != 0f && b == 0f }
        assertEquals(1, cuts)
        assertEquals(1000f, out.last())
    }

    @Test
    fun `si se acumula sonido no se queda atrasado`() {
        val q = VoiceQueue(rate)
        repeat(100) { q.push(FloatArray(10 * ms) { 1000f }) } // un segundo de golpe
        assertTrue("${q.pending}", run { q.addInto(FloatArray(1)); q.pending } <= VoiceQueue.LIMIT_MS * ms)
    }

    /** Una hora con el reloj del otro móvil desviado [ppm]: habla 3 s y calla 1 s. */
    private fun hour(ppm: Int): Int {
        val q = VoiceQueue(rate)
        var cuts = 0
        var before = 0f
        var owed = 0.0
        val block = 10 * ms
        for (b in 0 until 360_000) {
            owed += block * (1 + ppm / 1e6)
            val n = owed.toInt()
            owed -= n
            q.push(FloatArray(n) { if (b % 400 < 300) 1000f else 50f })
            val out = FloatArray(block).also { q.addInto(it) }
            if (b > 30) for (v in out) { if (abs(v - before) > 400 && v == 0f) cuts++; before = v }
        }
        assertTrue("cola ${q.pending / ms} ms", q.pending / ms in 150..350)
        return cuts
    }

    @Test
    fun `el desvio de los relojes se corrige en los silencios`() {
        assertEquals(0, hour(150))
        assertEquals(0, hour(-150))
    }
}
