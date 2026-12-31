package com.quickstream.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SoundMixerTest {
    private val rate = SoundMixer.RATE
    private val block = rate / 100

    private fun tone(i: Int, hz: Int, amp: Int) = (amp * sin(2 * PI * hz * i / rate)).toInt().toShort()

    /** Pasa [seconds] de micro por la mezcla; la música (izquierda, derecha) va en [music]. */
    private fun run(m: SoundMixer, seconds: Int, micAmp: Int, channels: Int = 2, words: Boolean = false, music: ((Int) -> Pair<Short, Short>)?): ShortArray {
        val out = ShortArray(seconds * rate * channels)
        val buf = ByteBuffer.allocateDirect(block * 2 * channels).order(ByteOrder.LITTLE_ENDIAN)
        for (b in 0 until seconds * 100) {
            if (music != null) {
                val s = ShortArray(block * 2)
                for (i in 0 until block) music(b * block + i).let { s[2 * i] = it.first; s[2 * i + 1] = it.second }
                m.pushDevice(s, s.size)
            }
            for (i in 0 until block) for (c in 0 until channels) buf.putShort((i * channels + c) * 2,
                if (words && (b * block + i) % rate > rate * 7 / 10) 0 else tone(b * block + i, 440, micAmp))
            m.mix(buf, channels, buf.capacity())
            for (i in 0 until block * channels) out[b * block * channels + i] = buf.getShort(i * 2)
        }
        return out
    }

    @Test
    fun `con dos petacas en un micro externo se oye a las dos personas`() {
        fun levels(external: Boolean): List<Double> {
            val m = SoundMixer().apply { externalMic = external }
            val buf = ByteBuffer.allocateDirect(block * 4).order(ByteOrder.LITTLE_ENDIAN)
            val out = ArrayList<Short>()
            for (b in 0 until 100) {
                for (i in 0 until block) {
                    buf.putShort(i * 4, tone(b * block + i, 400, 8000)); buf.putShort(i * 4 + 2, tone(b * block + i, 1000, 8000))
                }
                m.mix(buf, 2, buf.capacity())
                for (i in 0 until block) out += buf.getShort(i * 4)
            }
            return listOf(400, 1000).map { hz ->
                var re = 0.0; var im = 0.0
                for (i in rate / 2 until rate) { re += out[i] * sin(2 * PI * hz * i / rate); im += out[i] * kotlin.math.cos(2 * PI * hz * i / rate) }
                kotlin.math.hypot(re, im) / (rate / 4)
            }
        }
        val (one, two) = levels(external = true)
        assertTrue("$one $two", one in 3800.0..4200.0 && two in 3800.0..4200.0)
        val (main, second) = levels(external = false) // el del móvil: solo el principal
        assertTrue("$main $second", main in 7700.0..8200.0 && second < 50)
    }

    @Test
    fun `la musica sale identica, en estereo y con todos sus graves`() {
        val m = SoundMixer().apply { startDevice(); micOn = false }
        val music = { i: Int -> tone(i, 40, 30000) to tone(i, 9000, 32767) }
        val out = run(m, 3, 3000, music = music)
        val delay = StereoQueue.DELAY_MS * rate / 1000 + block
        for (i in rate until 3 * rate) {
            val (l, r) = music(i - delay)
            assertEquals(l, out[2 * i]); assertEquals(r, out[2 * i + 1])
        }
    }

    @Test
    fun `sin compartir pantalla solo sale el micro`() {
        val out = run(SoundMixer(), 2, 3000, music = null)
        val left = (rate until 2 * rate).maxOf { abs(out[2 * it].toInt()) }
        assertTrue("$left", left in 2900..3010)
        assertTrue((0 until 2 * rate).all { out[2 * it] == out[2 * it + 1] })
    }

    @Test
    fun `encender y apagar el micro mete y quita la voz, y la musica sigue`() {
        val m = SoundMixer().apply { startDevice(); micOn = false }
        val music = { i: Int -> tone(i, 2000, 8000) to 0.toShort() }
        assertTrue(run(m, 2, 3000, music = music).filterIndexed { i, _ -> i % 2 == 1 }.all { it.toInt() == 0 })
        m.micOn = true
        val on = run(m, 3, 3000, words = true, music = music)
        assertTrue((2 * rate until 3 * rate).maxOf { abs(on[2 * it + 1].toInt()) } > 2000)
        m.micOn = false
        val off = run(m, 2, 3000, music = music)
        assertTrue((rate until 2 * rate).all { off[2 * it + 1].toInt() == 0 })
        assertEquals(8000, (rate until 2 * rate).maxOf { off[2 * it].toInt() })
    }

    @Test
    fun `voz y musica a tope no saturan, y el podcast solo lleva la voz`() {
        val m = SoundMixer().apply { startDevice(); speaker = false }
        val out = run(m, 3, 20000) { i -> tone(i, 300, 32767).let { it to it } }
        val stuck = (2 * rate until 2 * out.size / 2 - 1).count { abs(out[it].toInt()) >= 32767 && out[it] == out[it - 2] && out[it] == out[it - 1] }
        assertTrue("$stuck", stuck < 50)
        val mic = ShortArray(block) { ((m.micPcm[2 * it + 1].toInt() shl 8) or (m.micPcm[2 * it].toInt() and 0xFF)).toShort() }
        assertTrue(mic.maxOf { abs(it.toInt()) } in 19000..20100)
    }

    @Test
    fun `los relojes desviados no cortan la musica en una hora`() {
        for (ppm in listOf(200, -200)) {
            val q = StereoQueue()
            val out = FloatArray(block * 2)
            var owed = 0.0
            var started = false
            for (b in 0 until 360_000) {
                owed += block * (1 + ppm / 1e6)
                val n = owed.toInt(); owed -= n
                q.push(ShortArray(n * 2) { 1000 }, n * 2)
                val on = q.pull(out)
                if (started) assertTrue("$ppm: corte en $b", on && abs(out[0] - 1000f) < 0.01f && abs(out[block * 2 - 1] - 1000f) < 0.01f)
                if (on && b > 100) started = true
            }
            assertTrue("${q.buffered * 1000 / rate} ms", q.buffered * 1000 / rate in StereoQueue.DELAY_MS - 20..StereoQueue.DELAY_MS + 10)
        }
    }
}
