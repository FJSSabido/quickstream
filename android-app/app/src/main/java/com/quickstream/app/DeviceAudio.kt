package com.quickstream.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * El sonido del propio móvil (música, vídeos, juegos) mientras se comparte la pantalla.
 * Se copia dentro del móvil, sin pasar por el altavoz ni el micro, en estéreo a 48 kHz, y se
 * suma a tu voz justo antes de comprimir (ver [SoundMixer] y WebRtcClient): va en la misma
 * pista que el micro, sincronizado con la imagen, y también a YouTube/Twitch.
 *
 * Hace falta Android 10. Algunas apps no dejan copiar su sonido (Spotify, por ejemplo): de esas llega silencio.
 */
class DeviceAudio(private val context: Context, private val mixer: SoundMixer) {
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false

    val active: Boolean get() = running

    /** Empieza a copiar. False si este móvil no puede: se sigue solo con el micro. */
    @SuppressLint("MissingPermission")
    fun start(projection: MediaProjection): Boolean {
        stop()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val rec = try { open(projection) } catch (e: Exception) {
            Log.w(TAG, "Sin sonido del móvil", e)
            return false
        }
        record = rec
        running = true
        mixer.startDevice()
        thread = Thread({ loop(rec) }, "device-audio").apply { start() }
        Log.i(TAG, "Compartiendo el sonido del móvil")
        return true
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun open(projection: MediaProjection): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(Process.myUid()) // lo que suena en QuickStream (la voz del otro) no vuelve a salir
            .build()
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SoundMixer.RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val rec = AudioRecord.Builder().setAudioFormat(format)
            .setBufferSizeInBytes(SoundMixer.RATE * 4 / 5) // 200 ms
            .setAudioPlaybackCaptureConfig(config).build()
        try {
            rec.startRecording()
            check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "no arranca" }
        } catch (e: Exception) {
            rec.release()
            throw e
        }
        return rec
    }

    private fun loop(rec: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = ShortArray(SoundMixer.RATE / 100 * 2) // 10 ms
        var blocks = 0
        while (running) {
            val n = rec.read(buf, 0, buf.size)
            if (n < 0) { Log.w(TAG, "Fin de la copia del sonido: $n"); break }
            if (blocks++ % 50 == 0) mixer.speakerOn = speakerSounds() // cada medio segundo
            if (n > 0) mixer.pushDevice(buf, n)
        }
    }

    /** El móvil suena por su altavoz (sin auriculares y con el volumen subido): el micro lo oiría. */
    private fun speakerSounds(): Boolean = try {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0 &&
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type in OTHER_OUTPUTS }
    } catch (e: Exception) { false }

    fun stop() {
        if (!running) return
        running = false
        // Primero se para la copia: así la lectura en curso termina en vez de quedarse esperando.
        try { record?.stop() } catch (e: Exception) { }
        thread?.join(1000)
        thread = null
        record?.release()
        record = null
        mixer.stopDevice()
    }

    private companion object {
        const val TAG = "DeviceAudio"
        val OTHER_OUTPUTS = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_HEARING_AID, 26, // 26: auriculares Bluetooth LE (Android 12)
        )
    }
}

/**
 * Suma tu micro y el sonido del móvil dentro del motor WebRTC, en el mismo buffer que se
 * comprime y se envía. Sin sonido del móvil, el micro sale como siempre.
 *
 * [mix] se llama desde el hilo del micro; [pushDevice], desde el de [DeviceAudio].
 */
class SoundMixer {
    /** Tu micro. Apagado, el sonido del móvil sigue saliendo. */
    @Volatile var micOn = true
    /** El altavoz del móvil suena: mientras se oiga algo, el micro se calla (lo repetiría con retraso). */
    @Volatile var speakerOn = false

    private val lock = Any()
    private var queue: StereoQueue? = null
    private var highPass = HighPass()
    private var micGain = 1f
    private var limit = 1f
    private var loudFor = 0

    /** Lo último que ha captado el micro, solo tu voz y en mono: para el podcast y los audios del chat. */
    var micPcm = ByteArray(0)
        private set

    fun startDevice() = synchronized(lock) { queue = StereoQueue(); loudFor = 0 }
    fun stopDevice() = synchronized(lock) { queue = null; speakerOn = false }

    fun pushDevice(s: ShortArray, n: Int) = synchronized(lock) { queue?.push(s, n) ?: Unit }

    /** Cambia [buf] (16 bits, [channels] canales, [bytes] bytes) por la mezcla. */
    fun mix(buf: ByteBuffer, channels: Int, bytes: Int) {
        val b = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val frames = bytes / 2 / channels
        // En estéreo el móvil da dos micros separados: se usa el principal, como en mono.
        val mic = FloatArray(frames) { highPass.next(b.getShort(it * channels * 2).toFloat()) }
        micPcm = Pcm.toBytes(ShortArray(frames) { toShort(mic[it]) })

        val music = FloatArray(frames * 2)
        val playing = synchronized(lock) { queue?.pull(music) == true }
        if (playing && music.any { abs(it) > HEARD }) loudFor = LOUD_BLOCKS else if (loudFor > 0) loudFor--
        val gain = if (micOn && !(speakerOn && loudFor > 0)) 1f else 0f
        val gain0 = micGain
        micGain = gain

        var peak = 0f
        for (i in 0 until frames) {
            val v = mic[i] * (gain0 + (gain - gain0) * (i + 1) / frames)
            music[2 * i] += v
            music[2 * i + 1] += v
            peak = maxOf(peak, abs(music[2 * i]), abs(music[2 * i + 1]))
        }
        // La música ya viene al máximo: si con tu voz se pasa, baja todo un poco en vez de saturar.
        val need = if (peak > MAX) MAX / peak else 1f
        val limit0 = limit
        limit = if (need < limit) need else minOf(need, limit + LIMIT_STEP)
        val ramp = if (need < limit0) minOf(ATTACK, frames) else frames
        for (i in 0 until frames) {
            val g = if (i < ramp) limit0 + (limit - limit0) * (i + 1) / ramp else limit
            val l = music[2 * i] * g
            val r = music[2 * i + 1] * g
            if (channels >= 2) {
                b.putShort(i * channels * 2, toShort(l))
                b.putShort(i * channels * 2 + 2, toShort(r))
            } else b.putShort(i * 2, toShort((l + r) / 2))
        }
    }

    private fun toShort(v: Float) = v.roundToInt().coerceIn(-32768, 32767).toShort()

    /**
     * Quita el runrún del micro (golpes, viento) por debajo de 90 Hz. Lo hacía WebRTC, pero
     * se lo quitaría también a los graves de la música y la dejaría en mono.
     */
    private class HighPass {
        private val w = 2 * PI * 90 / RATE
        private val alpha = sin(w) / (2 * 0.7071)
        private val a0 = 1 + alpha
        private val b0 = (1 + cos(w)) / 2 / a0
        private val a1 = -2 * cos(w) / a0
        private val a2 = (1 - alpha) / a0
        private var z1 = 0.0
        private var z2 = 0.0

        fun next(x: Float): Float {
            val y = b0 * x + z1
            z1 = -2 * b0 * x - a1 * y + z2
            z2 = b0 * x - a2 * y
            return y.toFloat()
        }
    }

    companion object {
        const val RATE = 48000
        private const val MAX = 32767f
        private const val ATTACK = 48        // 1 ms
        private const val LIMIT_STEP = 0.02f
        private const val HEARD = 100f       // -50 dB
        private const val LOUD_BLOCKS = 50   // medio segundo
    }
}

/**
 * Cola del sonido del móvil, en estéreo. Guarda [DELAY_MS] por dos motivos: el micro llega con
 * ese retraso y la página web ya cuenta con él para cuadrar sonido e imagen
 * (SCREEN_AUDIO_LAG_MS en watch.html), y así un tirón del móvil no corta la música.
 *
 * El reloj de la copia y el del micro no van exactos: cuando la cola se aleja de su sitio se
 * salta o se repite UNA muestra, fundida a lo largo de 10 ms. No se oye.
 */
class StereoQueue {
    private val rate = SoundMixer.RATE
    private val target = rate * DELAY_MS / 1000
    private val slack = rate * 15 / 1000
    private val cap = rate
    private val data = ShortArray(cap * 2)
    private var head = 0
    private var size = 0
    private var level = 0f
    private var playing = false
    private var rising = 0

    val buffered: Int get() = size

    fun push(s: ShortArray, n: Int) {
        for (f in 0 until n / 2) {
            if (size == cap) drop(1)
            val at = (head + size) % cap * 2
            data[at] = s[2 * f]
            data[at + 1] = s[2 * f + 1]
            size++
        }
        if (size > target * 2) { drop(size - target); level = target.toFloat(); rising = FADE }
    }

    private fun drop(n: Int) { head = (head + n) % cap; size -= n }

    /** Rellena [out] (estéreo). False mientras no haya sonido. */
    fun pull(out: FloatArray): Boolean {
        val frames = out.size / 2
        if (!playing) {
            if (size < target) return false
            playing = true
            rising = FADE
            level = size.toFloat()
        }
        // La copia llega a golpes: se mira la media de los últimos segundos, no cada momento.
        level += (size - level) * 0.01f
        val k = minOf(frames, size)
        val ends = size < frames
        val shift = when {
            ends -> 0
            level > target + slack && size > frames -> 1
            level < target - slack -> -1
            else -> 0
        }
        for (i in 0 until k) {
            var g = 1f
            if (rising > 0) { g = 1f - rising.toFloat() / FADE; rising-- }
            if (ends && k - i <= FADE) g *= (k - i).toFloat() / FADE
            val a = (head + i) % cap * 2
            if (shift == 0) {
                out[2 * i] = data[a] * g
                out[2 * i + 1] = data[a + 1] * g
            } else {
                val b = (head + i + shift + cap) % cap * 2
                val w = (i + 1f) / k
                out[2 * i] = (data[a] * (1 - w) + data[b] * w) * g
                out[2 * i + 1] = (data[a + 1] * (1 - w) + data[b + 1] * w) * g
            }
        }
        drop(k + shift)
        level -= shift
        if (ends) playing = false
        return true
    }

    companion object {
        const val DELAY_MS = 280
        private const val FADE = 240 // 5 ms
    }
}
