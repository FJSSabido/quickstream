package com.quickstream.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceQueueTest {
    private val rate = 48000
    private val ms = rate / 1000

    /** Voz constante que llega a golpes de [burst] ms y sale de 10 en 10 ms. */
    private fun play(total: Int, burst: Int, late: IntRange = IntRange.EMPTY): List<Int> {
        val q = VoiceQueue(rate)
        val out = mutableListOf<Int>()
        for (t in 0 until total step 10) {
            if (t % burst == 0 && t !in late) q.push(ShortArray(burst * ms) { 1000 })
            out += IntArray(10 * ms).also { q.addInto(it) }.toList()
        }
        return out
    }

    @Test
    fun `a golpes de 60 ms no hay microcortes`() {
        val out = play(3000, 60).drop(200 * ms)
        assertTrue(out.all { it == 1000 })
    }

    @Test
    fun `un corte largo deja una sola pausa`() {
        val out = play(3000, 20, late = 1000..1300).drop(200 * ms)
        val cuts = out.zipWithNext().count { (a, b) -> a != 0 && b == 0 }
        assertEquals(1, cuts)
        assertEquals(1000, out.last())
    }

    @Test
    fun `si se acumula sonido no se queda atrasado`() {
        val q = VoiceQueue(rate)
        repeat(100) { q.push(ShortArray(10 * ms) { 5 }) } // un segundo de golpe
        var played = 0
        repeat(100) { played += IntArray(10 * ms).also { q.addInto(it) }.count { it != 0 } }
        assertTrue("$played", played <= 400 * ms)
    }
}
