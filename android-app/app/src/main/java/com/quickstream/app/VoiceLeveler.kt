package com.quickstream.app

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Iguala el volumen de la voz de una persona, como haría un técnico con su mando: mide solo
 * cuando habla y mueve la ganancia despacio, sin el «bombeo» del volumen automático de las
 * llamadas. Los picos se bajan justo lo necesario.
 *
 * Con [expand], mientras esa persona calla se atenúa su fondo ([CLOSED_DB]): con varios en la
 * llamada, si no, se oiría sumado el ruido de todas las habitaciones.
 *
 * Trabaja en trozos de 10 ms, en coma flotante y con la escala de 16 bits.
 */
class VoiceLeveler(rate: Int, private val expand: Boolean) {
    private val block = rate / 100
    private val attack = rate / 1000 // 1 ms

    /** Fondo de la habitación en dB; NaN hasta oír algo. */
    private var floorDb = Float.NaN
    private var energy = 0.0
    private var voiced = 0
    private var hold = 0
    private var levelDb = 0f
    private var gate = 1f
    private var limit = 1f
    private var last = 1f

    /** Lo que el micro capta de la música del altavoz, en dB: por debajo de eso no es tu voz. */
    var bleedDb = -200f

    /** Lo último que ha pasado era voz (o acababa de serlo). */
    val speaking: Boolean get() = hold > 0

    fun process(x: FloatArray, n: Int = x.size) {
        var i = 0
        while (i < n) {
            val len = minOf(block, n - i)
            processBlock(x, i, len)
            i += len
        }
    }

    private fun processBlock(x: FloatArray, from: Int, len: Int) {
        var sum = 0.0
        var peak = 0f
        for (i in from until from + len) {
            sum += x[i].toDouble() * x[i]
            peak = maxOf(peak, abs(x[i]))
        }
        val power = sum / len / FULL / FULL
        val db = (10 * log10(power + 1e-12)).toFloat()
        measure(db, power)

        gate = when {
            !expand || speaking -> 1f
            else -> maxOf(CLOSED, gate * GATE_STEP)
        }
        val want = 10f.pow(levelDb / 20) * gate
        // Los picos: baja al momento y se recupera en unas décimas de segundo.
        val need = if (peak * want > CEILING) CEILING / (peak * want) else 1f
        limit = if (need < limit) need else minOf(need, limit + LIMIT_STEP)
        val target = want * limit
        // La ganancia va en rampa para no hacer «clic»; si hay que bajar un pico, en 1 ms.
        val ramp = if (need < 1f) minOf(attack, len) else len
        val start = last
        for (k in 0 until len) {
            val g = if (k < ramp) start + (target - start) * (k + 1) / ramp else target
            x[from + k] = softClip(x[from + k] * g / FULL) * FULL
        }
        last = target
    }

    /** Decide si es voz y, si lo es, acerca la ganancia a la que le toca. */
    private fun measure(db: Float, power: Double) {
        if (db < SILENCE_DB) { if (hold > 0) hold--; return } // micro cerrado: no dice nada del fondo
        floorDb = if (floorDb.isNaN() || db < floorDb) db else floorDb + FLOOR_RISE
        val isVoice = db > floorDb + (if (speaking) 6 else 10) && db > MIN_VOICE_DB && db > bleedDb
        if (isVoice) hold = HOLD else if (hold > 0) hold--
        if (!isVoice) return
        // Lo que suena mucho más bajo que su voz (alguien al fondo) no cuenta para medirla.
        if (voiced > 0 && 10 * log10(power) < 10 * log10(energy) - 20) return
        voiced++
        // Al principio, la media de lo que lleva hablado; luego, la de los últimos segundos.
        energy += (power - energy) / minOf(voiced, MEMORY)
        if (voiced < 5) return
        val rmsDb = 20 * log10(sqrt(energy)).toFloat()
        val target = (TARGET_DB - rmsDb).coerceIn(-12f, MAX_GAIN_DB)
        val step = if (voiced < FAST) 0.3f else 0.03f // 30 dB/s al empezar a hablar, luego 3 dB/s
        levelDb += (target - levelDb).coerceIn(-step, step)
    }

    companion object {
        private const val FULL = 32768f
        /** Volumen medio de la voz mientras habla. */
        const val TARGET_DB = -20f
        private const val MAX_GAIN_DB = 24f
        private const val CEILING = 0.85f * FULL
        private const val SILENCE_DB = -90f
        private const val MIN_VOICE_DB = -58f
        private const val FLOOR_RISE = 0.015f // 1,5 dB/s
        private const val HOLD = 40           // 400 ms
        private const val MEMORY = 300        // 3 s de voz
        private const val FAST = 200          // 2 s de voz
        private const val CLOSED = 0.25f      // -12 dB
        private const val GATE_STEP = 0.93f   // unos 200 ms en cerrarse
        private const val LIMIT_STEP = 0.05f

        /** Redondea lo que pasa de 0,9 (de 1) en vez de recortarlo. */
        fun softClip(x: Float): Float {
            val a = abs(x)
            if (a <= KNEE) return x
            return Math.copySign(KNEE + (1 - KNEE) * tanh((a - KNEE) / (1 - KNEE)), x)
        }
        private const val KNEE = 0.9f
    }
}
