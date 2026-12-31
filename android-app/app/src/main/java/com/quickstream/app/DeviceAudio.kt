package com.quickstream.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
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
        val output = try { OutputLatency() } catch (e: Exception) { null }
        var blocks = 0
        try {
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) { Log.w(TAG, "Fin de la copia del sonido: $n"); break }
                if (n > 0) mixer.pushDevice(buf, n)
                output?.feed()
                if (blocks++ % 100 == 0) followOutput(output) // cada segundo
            }
        } finally { output?.release() }
    }

    // ---- Tu voz, a la vez que la música ----
    private val prefs = context.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE)
    private var route = ""
    private val latencies = ArrayDeque<Int>()

    init { mixer.onSynced = { ms -> saveDelay(ms) } }

    /** Medido por el altavoz (ver [MusicSync]): se guarda para acertar desde el principio la próxima vez. */
    private fun saveDelay(ms: Int) {
        Log.i(TAG, "Voz y música cuadradas por $route: $ms ms")
        if (route.isNotEmpty()) prefs.edit().putInt("musicDelay_$route", ms).apply()
    }

    /**
     * Cada salida (altavoz, cable, Bluetooth) tarda distinto en sonar. Si por una no se ha
     * podido medir, se parte de lo medido por el altavoz y se le suma lo que Android dice que
     * tarda de más.
     */
    private fun followOutput(output: OutputLatency?) {
        val read = output?.ms()
        val out = outputRoute(output?.device)
        val onSpeaker = out == SPEAKER
        // Un micro externo tarda distinto que el del móvil: su retraso se guarda aparte.
        val mic = if (ExternalMic.current != null) "_usb" else ""
        val now = out + mic
        if (now != route) latencies.clear()
        read?.let { latencies += it; if (latencies.size > 15) latencies.removeFirst() }
        // Cada lectura baila unos 30 ms: se usa la del medio de las últimas.
        val latency = if (latencies.size < 5) null else latencies.sorted()[latencies.size / 2]
        val speaker = prefs.getInt("musicDelay_$SPEAKER$mic", prefs.getInt("musicDelay_$SPEAKER", StereoQueue.DELAY_MS))
        if (latency != null && onSpeaker && abs(latency - prefs.getInt(KEY_SPEAKER_LATENCY, 0)) > 10) {
            prefs.edit().putInt(KEY_SPEAKER_LATENCY, latency).apply()
        }
        val measured = prefs.getInt("musicDelay_$now", 0)
        val base = prefs.getInt(KEY_SPEAKER_LATENCY, 0)
        val want = when {
            measured > 0 -> measured
            onSpeaker || latency == null || base == 0 -> speaker
            else -> speaker + latency - base
        }
        if (now != route || (measured == 0 && !onSpeaker && abs(want - mixer.delayMs) > 30)) {
            route = now
            mixer.speaker = onSpeaker
            mixer.setDelay(want)
            Log.i(TAG, "Salida $now: música a ${mixer.delayMs} ms (Android dice $latency ms)")
        }
    }

    /**
     * [real]: por dónde está sonando, si Android lo dice. Si no, se deduce de lo conectado, que
     * puede engañar: el receptor de un micro USB a veces se presenta también como auriculares.
     */
    private fun outputRoute(real: AudioDeviceInfo?): String = try {
        val types = real?.let { arrayOf(it) } ?: (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        types.firstOrNull { it.type in BLUETOOTH }?.let { "bt_${it.productName}" }
            ?: if (types.any { it.type in WIRED }) "cable" else SPEAKER
    } catch (e: Exception) { SPEAKER }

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
        const val SPEAKER = "altavoz"
        const val KEY_SPEAKER_LATENCY = "speakerLatency"
        val BLUETOOTH = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HEARING_AID, 26, 27) // 26 y 27: Bluetooth LE
        val WIRED = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
        )
    }
}

/**
 * Lo que tarda en oírse lo que suena en el móvil, según Android. Hace falta algo sonando para
 * preguntarlo, así que reproduce silencio.
 */
private class OutputLatency {
    private val silence = ShortArray(SoundMixer.RATE / 50)
    private val stamp = AudioTimestamp()
    private val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SoundMixer.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(SoundMixer.RATE / 5 * 2).build().apply { play() }

    fun feed() { track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING) }

    /** Por dónde suena. */
    val device: AudioDeviceInfo? get() = track.routedDevice

    /** Null mientras no se sepa. */
    fun ms(): Int? {
        if (!track.getTimestamp(stamp) || stamp.framePosition <= 0) return null
        val heard = stamp.framePosition + (System.nanoTime() - stamp.nanoTime) * SoundMixer.RATE / 1_000_000_000L
        val taken = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        return ((taken - heard) * 1000 / SoundMixer.RATE).toInt().takeIf { it in 0..1000 }
    }

    fun release() { try { track.stop() } catch (e: Exception) { }; track.release() }
}

/**
 * Suma tu micro y el sonido del móvil dentro del motor WebRTC, en el mismo buffer que se
 * comprime y se envía. Sin sonido del móvil, el micro sale como siempre. Con él, y el micro
 * encendido, tu voz se iguala (ver [VoiceLeveler]) y la música baja un poco para dejarle sitio;
 * si suena por el altavoz, antes se quita del micro la que se cuela (ver [EchoCanceller]);
 * con el micro apagado, la música sale tal cual.
 *
 * [mix] se llama desde el hilo del micro; [pushDevice], desde el de [DeviceAudio].
 */
class SoundMixer {
    /** Tu micro. Apagado, el sonido del móvil sigue saliendo. */
    @Volatile var micOn = true
    /** Se ha medido el retraso entre tu voz y la música (ver [MusicSync]) y ya van a la vez: en ms. */
    @Volatile var onSynced: ((Int) -> Unit)? = null
    @Volatile var delayMs = StereoQueue.DELAY_MS
        private set

    /** El micro es uno conectado por USB-C (ver [ExternalMic]). */
    @Volatile var externalMic = false
        set(on) { if (field != on) synchronized(lock) { field = on; bleed = Float.NaN; canceller.reset(); sync.reset() } }

    private val lock = Any()
    private var queue: StereoQueue? = null
    private var highPass = HighPass()
    private var micGain = 1f
    private var limit = 1f
    private var musicGain = 1f
    private var leveler = VoiceLeveler(RATE, expand = true)
    private var bleed = Float.NaN
    private var micPower = 0f
    private var musicPower = 0f
    /** La música sale por el altavoz del móvil. */
    @Volatile var speaker = true
    private val canceller = EchoCanceller()
    // La música se saca de la cola 10 ms antes de que llegue por el micro, para poder restarla,
    // y la voz sale limpia 10 ms después: los dos bloques anteriores esperan aquí.
    private var music1 = FloatArray(0)
    private var music2 = FloatArray(0)
    private var mic1 = FloatArray(0)
    private val sync = MusicSync()
    private val measuring = AtomicBoolean(false)

    /** Lo último que ha captado el micro, solo tu voz y en mono: para el podcast y los audios del chat. */
    var micPcm = ByteArray(0)
        private set

    fun startDevice() = synchronized(lock) { 
        queue = StereoQueue().also { it.setDelay(delayMs) }
        leveler = VoiceLeveler(RATE, expand = true)
        bleed = Float.NaN
        canceller.reset()
        sync.reset()
    }
    fun stopDevice() = synchronized(lock) { queue = null }

    /** Cuánto se retrasa la música para que vaya con tu voz. */
    fun setDelay(ms: Int) = synchronized(lock) {
        delayMs = ms.coerceIn(20, 900)
        queue?.setDelay(delayMs)
        canceller.reset()
        sync.reset()
    }

    fun pushDevice(s: ShortArray, n: Int) = synchronized(lock) { queue?.push(s, n) ?: Unit }

    /** Cambia [buf] (16 bits, [channels] canales, [bytes] bytes) por la mezcla. */
    fun mix(buf: ByteBuffer, channels: Int, bytes: Int) {
        val b = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val frames = bytes / 2 / channels
        // En estéreo el móvil da dos micros separados: se usa el principal, como en mono. Uno
        // externo puede traer una persona en cada lado (dos petacas): se suman las dos.
        val both = externalMic && channels >= 2
        var mic = FloatArray(frames) {
            val at = it * channels * 2
            val v = b.getShort(at).toFloat()
            highPass.next(if (both) (v + b.getShort(at + 2)) / 2 else v)
        }
        micPcm = Pcm.toBytes(ShortArray(frames) { toShort(mic[it]) })

        var music = FloatArray(frames * 2)
        val sharing = synchronized(lock) {
            queue?.let { q ->
                q.pull(music)
                if (music1.size != music.size) { music1 = FloatArray(music.size); music2 = music1; mic1 = FloatArray(frames) }
                follow(mic, music1)
                if (speaker && frames == EchoCanceller.HOP) canceller.process(mic, music)
                else mic = mic1.also { mic1 = mic }
                val now = music
                music = music2.copyOf()
                music2 = music1
                music1 = now
                listen(mic, music)
                true
            } ?: false
        }
        if (sharing) micPcm = Pcm.toBytes(ShortArray(frames) { toShort(mic[it]) })
        val on = micOn
        val gain = if (!on) 0f else if (sharing) VOICE_OVER_MUSIC else 1f
        val gain0 = micGain
        micGain = gain
        val duck = if (on) MUSIC_UNDER_VOICE else 1f
        val duck0 = musicGain
        // La música sube y baja en medio segundo al encender y apagar el micro.
        musicGain = if (duck < duck0) maxOf(duck, duck0 - 0.01f) else minOf(duck, duck0 + 0.01f)
        if (sharing) leveler.process(mic)

        var peak = 0f
        for (i in 0 until frames) {
            val v = mic[i] * (gain0 + (gain - gain0) * (i + 1) / frames)
            val d = if (duck0 == musicGain) duck0 else duck0 + (musicGain - duck0) * (i + 1) / frames
            music[2 * i] = music[2 * i] * d + v
            music[2 * i + 1] = music[2 * i + 1] * d + v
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

    /** Cuánta música del altavoz se cuela en el micro: lo que no pase de ahí no es tu voz. */
    private fun listen(mic: FloatArray, music: FloatArray) {
        micPower += (power(mic) - micPower) * 0.2f
        musicPower += (power(music) - musicPower) * 0.2f
        if (musicPower < 1000f) { leveler.bleedDb = -200f; return }
        val ratio = 10 * log10(micPower / musicPower + 1e-9f)
        // Se queda con lo más bajo (cuando no cantas) y lo olvida despacio, por si cambia el volumen.
        bleed = if (bleed.isNaN()) ratio else if (ratio < bleed) bleed + (ratio - bleed) * 0.1f else bleed + 0.005f
        leveler.bleedDb = 10 * log10(musicPower / 32768f / 32768f + 1e-12f) + bleed + 8
    }

    private fun power(x: FloatArray): Float { var s = 0f; for (v in x) s += v * v; return s / x.size }

    /** Compara el micro y la música, y corrige el retraso cuando dos medidas coinciden. */
    private fun follow(mic: FloatArray, music: FloatArray) {
        if (!sync.add(mic, music) || !measuring.compareAndSet(false, true)) return
        val (heard, sent) = sync.take()
        val q = queue
        // En un hilo aparte: tarda más de lo que el micro puede esperar.
        Thread({
            try {
                val lag = MusicSync.measure(heard, sent)
                synchronized(lock) {
                    val fix = sync.confirm(lag)
                    if (fix != null && queue === q && abs(fix) >= RATE * 3 / 1000) {
                        setDelay(delayMs + (fix * 1000f / RATE).roundToInt())
                        onSynced?.invoke(delayMs)
                    }
                }
            } finally { measuring.set(false) }
        }, "music-sync").apply { priority = Thread.MIN_PRIORITY; start() }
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
        private const val VOICE_OVER_MUSIC = 1.8f
        private const val MUSIC_UNDER_VOICE = 0.8f
    }
}

/**
 * Cola del sonido del móvil, en estéreo. Lo retrasa lo mismo que tarda en llegar por el micro
 * lo que cantas encima ([DELAY_MS] hasta que se mide, ver [MusicSync]). La página web ya cuenta
 * con ese retraso para cuadrar sonido e imagen (SCREEN_AUDIO_LAG_MS en watch.html), y así un
 * tirón del móvil no corta la música.
 *
 * El reloj de la copia y el del micro no van exactos: cuando la cola se aleja de su sitio se
 * salta o se repite UNA muestra, fundida a lo largo de 10 ms. No se oye.
 */
class StereoQueue {
    private val rate = SoundMixer.RATE
    private var target = rate * DELAY_MS / 1000
    private val slack = rate * 2 / 1000
    private val cap = rate * 3
    /** Salto pendiente (en muestras) para ir al retraso nuevo. */
    private var jump = 0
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
        if (size > target + rate / 3) { drop(size - target); level = target.toFloat(); rising = FADE; jump = 0 }
    }

    /** Cambia el retraso. Si ya suena, salta de una vez, fundiendo lo de antes con lo de después. */
    fun setDelay(ms: Int) {
        val t = rate * ms / 1000
        if (playing) jump += target - t
        target = t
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
            jump = 0
        }
        // La copia llega a golpes: se mira la media de los últimos segundos, no cada momento.
        level += (size - level) * 0.01f
        val k = minOf(frames, size)
        val ends = size < frames
        val shift = when {
            ends -> 0
            // Hacia atrás se repite lo que acaba de sonar, que sigue guardado en la cola.
            jump != 0 -> jump.coerceIn(size - cap + frames, size - frames).also { jump = 0 }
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
        const val DELAY_MS = 180
        private const val FADE = 240 // 5 ms
    }
}
