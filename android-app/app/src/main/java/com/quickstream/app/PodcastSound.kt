package com.quickstream.app

import android.media.MediaRecorder
import io.livekit.android.AudioOptions
import io.livekit.android.AudioType
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.AudioProcessorInterface
import io.livekit.android.audio.AudioProcessorOptions
import io.livekit.android.room.participant.AudioPresets
import io.livekit.android.room.participant.AudioTrackPublishDefaults
import io.livekit.android.room.track.LocalAudioTrackOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * El sonido de la llamada de un podcast. Por defecto LiveKit pone el móvil en modo llamada
 * de teléfono: el fabricante recorta y aplana la voz y, con auriculares Bluetooth, todo
 * suena a chapa. Para grabar se usa lo mismo que al emitir: el micro sin procesado del
 * fabricante, a 48 kHz, y el sonido de los demás como cualquier audio multimedia.
 *
 * WebRTC solo quita el eco. Su supresor de ruido aplana la voz y su volumen automático sube el
 * fondo en cada pausa: en su lugar, el volumen lo iguala [VoiceLeveler], y el fondo se
 * baja al mezclar, cuando cada uno calla (ver PodcastMixer).
 */
object PodcastSound {
    fun roomOptions() = RoomOptions(
        audioTrackCaptureDefaults = LocalAudioTrackOptions(
            noiseSuppression = false, typingNoiseDetection = false, autoGainControl = false,
        ),
        audioTrackPublishDefaults = AudioTrackPublishDefaults(
            audioBitrate = AudioPresets.MUSIC_HIGH_QUALITY.maxBitrate,
            dtx = false, // sin cortar en los silencios: se oiría entrar y salir el fondo
        ),
    )

    /** [onMic] recibe tu voz ya sin el eco de los demás y antes de igualar su volumen. */
    fun overrides(onMic: (ShortArray, Int) -> Unit) = LiveKitOverrides(
        audioOptions = AudioOptions(
            audioOutputType = AudioType.MediaAudioType(),
            disableCommunicationModeWorkaround = true,
            javaAudioDeviceModuleCustomizer = { b ->
                b.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setUseHardwareAcousticEchoCanceler(false)
                    .setUseHardwareNoiseSuppressor(false)
                    .setInputSampleRate(PodcastStore.SAMPLE_RATE)
            },
            audioProcessorOptions = AudioProcessorOptions(capturePostProcessor = MicTap(onMic)),
        )
    )

    private class MicTap(private val onMic: (ShortArray, Int) -> Unit) : AudioProcessorInterface {
        override fun isEnabled() = true
        override fun getName() = "podcast"
        override fun initializeAudioProcessing(sampleRateHz: Int, numChannels: Int) {}
        override fun resetAudioProcessing(newRate: Int) {}

        private val leveler = VoiceLeveler(PodcastStore.SAMPLE_RATE, expand = false)

        // 10 ms en coma flotante, con los valores de 16 bits. Se copia y después se iguala el
        // volumen de lo que se manda, para que los demás te oigan bien.
        override fun processAudio(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
            val f = buffer.duplicate().order(ByteOrder.nativeOrder()).apply { rewind() }.asFloatBuffer()
            val n = minOf(numFrames, f.remaining())
            val voice = FloatArray(n) { f.get(it) }
            onMic(ShortArray(n) { voice[it].roundToInt().coerceIn(-32768, 32767).toShort() }, n * 100)
            leveler.process(voice)
            f.rewind()
            f.put(voice)
        }
    }
}
