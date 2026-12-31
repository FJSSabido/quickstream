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

/**
 * El sonido de la llamada de un podcast. Por defecto LiveKit pone el móvil en modo llamada
 * de teléfono: el fabricante recorta y aplana la voz y, con auriculares Bluetooth, todo
 * suena a chapa. Para grabar se usa lo mismo que al emitir: el micro sin procesado del
 * fabricante, a 48 kHz, y el sonido de los demás como cualquier audio multimedia. El eco y
 * el ruido los quita WebRTC por software.
 */
object PodcastSound {
    /** [host]: quien graba. Sin volumen automático, para que suene igual que cuando graba solo. */
    fun roomOptions(host: Boolean) = RoomOptions(
        audioTrackCaptureDefaults = LocalAudioTrackOptions(autoGainControl = !host),
        audioTrackPublishDefaults = AudioTrackPublishDefaults(
            audioBitrate = AudioPresets.MUSIC_HIGH_QUALITY.maxBitrate,
            dtx = false, // sin cortar en los silencios: se oiría entrar y salir el fondo
        ),
    )

    /** [onMic] recibe tu voz ya sin el eco de los demás, tal como se la mandas a ellos. */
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

        // 10 ms en coma flotante, con los valores de 16 bits. Solo se copia: no se cambia nada.
        override fun processAudio(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
            val f = buffer.duplicate().order(ByteOrder.nativeOrder()).apply { rewind() }.asFloatBuffer()
            val n = minOf(numFrames, f.remaining())
            onMic(ShortArray(n) { f.get(it).toInt().coerceIn(-32768, 32767).toShort() }, n * 100)
        }
    }
}
