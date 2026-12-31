package com.quickstream.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random

class MusicSyncTest {
    private val rate = SoundMixer.RATE
    private val block = rate / 100

    /** Una base: acordes que cambian cada medio segundo y un golpe de caja en cada uno. */
    private fun song(seconds: Int): FloatArray {
        val rnd = Random(3)
        val out = FloatArray(seconds * rate)
        for (n in 0 until seconds * 2) {
            val notes = List(4) { 110 * Math.pow(2.0, rnd.nextInt(36) / 12.0) }
            for (i in 0 until rate / 2) {
                val t = i.toDouble() / rate
                var v = 0.0
                for (f in notes) for (h in 1..4) v += sin(2 * PI * f * h * t) / h
                v = v * 1500 * Math.exp(-3 * t) + (rnd.nextDouble() * 2 - 1) * 9000 * Math.exp(-30 * t)
                out[n * rate / 2 + i] = v.toFloat()
            }
        }
        return out
    }

    /** Alguien cantando: frases con vibrato y silencios. */
    private fun voice(i: Int, amp: Float): Float {
        if (i % (4 * rate) > 5 * rate / 2) return 0f
        val t = i.toDouble() / rate
        val p = 2 * PI * 260 * t + 3 * sin(2 * PI * 5.5 * t)
        return (amp * (sin(p) + 0.5 * sin(2 * p) + 0.3 * sin(3 * p) + 0.2 * sin(5 * p))).toFloat()
    }

    /** El micro oye [music] con [late] ms de retraso, a [bleed] de volumen y con el eco de la habitación. */
    private fun sing(m: SoundMixer, music: FloatArray, late: Int, bleed: Float, amp: Float): FloatArray {
        val rnd = Random(5)
        val out = FloatArray(music.size)
        val buf = ByteBuffer.allocateDirect(block * 4).order(ByteOrder.LITTLE_ENDIAN)
        val d = late * rate / 1000
        fun at(i: Int) = if (i < 0) 0f else music[i]
        for (b in 0 until music.size / block) {
            val s = ShortArray(block * 2) { music[b * block + it / 2].toInt().toShort() }
            m.pushDevice(s, s.size)
            for (k in 0 until block) {
                val i = b * block + k
                val room = at(i - d) + 0.5f * at(i - d - 190) - 0.35f * at(i - d - 530) + 0.25f * at(i - d - 1400)
                val v = room * bleed + voice(i, amp) + (rnd.nextFloat() - 0.5f) * 20
                buf.putShort(4 * k, v.toInt().toShort()); buf.putShort(4 * k + 2, v.toInt().toShort())
            }
            m.mix(buf, 2, block * 4)
            for (k in 0 until block) out[b * block + k] = buf.getShort(4 * k).toFloat()
            if (b % 412 == 411) Thread.sleep(200) // la medida va en otro hilo
        }
        return out
    }

    @Test
    fun `por el altavoz encuentra el retraso aunque se cante encima`() {
        val music = song(24)
        for (late in listOf(120, 283, 410)) {
            val m = SoundMixer().apply { startDevice() }
            sing(m, music, late, 0.05f, 1200f)
            assertTrue("$late: ${m.delayMs}", abs(m.delayMs - late) <= 3)
        }
    }

    @Test
    fun `con auriculares no se inventa el retraso`() {
        val m = SoundMixer().apply { startDevice(); setDelay(333) }
        sing(m, song(24), 100, 0f, 1200f)
        assertEquals(333, m.delayMs)
    }

    @Test
    fun `una cancion que se repite igual no confunde`() {
        val beat = song(1).copyOf(rate / 4)
        val music = FloatArray(6 * rate) { beat[it % beat.size] }
        val n = 32768
        val a = FloatArray(n) { music[6 * it + 24000] }
        val b = FloatArray(n) { music[6 * it + 24000 - 600] }
        val lag = MusicSync.measure(b, a)
        assertTrue("$lag", lag == null || abs(lag - 600) < 12)
    }

    @Test
    fun `sin musica no mide nada`() = assertNull(MusicSync.measure(FloatArray(32768) { it % 7f }, FloatArray(32768)))

    @Test
    fun `tu voz se oye y lo que se cuela del altavoz no se dispara`() {
        val music = song(20)
        val m = SoundMixer().apply { startDevice(); setDelay(200) }
        val out = sing(m, music, 200, 0.05f, 1200f)
        fun db(f: (Int) -> Float, pick: (Int) -> Boolean): Double {
            var e = 0.0; var c = 0
            for (i in 12 * rate until 20 * rate) if (pick(i)) { val v = f(i); e += v * v; c++ }
            return 10 * log10(e / c / 32768 / 32768)
        }
        val d = 200 * rate / 1000
        val own = { i: Int -> out[i] - 0.8f * music[i - d - block] } // lo que no es la base: tu micro
        val singing = db(own) { it % (4 * rate) in rate / 2 until 2 * rate }
        val quiet = db(own) { it % (4 * rate) > 14 * rate / 4 }
        println("cantando %.1f dB, callado %.1f dB".format(singing, quiet))
        assertTrue("voz $singing", singing in -20.0..-13.0)
        assertTrue("callado $quiet", quiet < singing - 14)
    }
}
