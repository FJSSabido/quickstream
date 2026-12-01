package com.quickstream.app

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

private const val TAG = "RtmpPublisher"

/**
 * Cliente RTMP mínimo para PUBLICAR (emitir) en YouTube, Twitch o cualquier
 * servidor RTMP/RTMPS. Hace solo lo que hace falta para emitir, igual que OBS:
 * saludo inicial, connect → releaseStream/FCPublish → createStream → publish, y
 * después manda el vídeo (H.264) y el audio (AAC) ya comprimidos, en etiquetas FLV.
 *
 * Todo lo que es red va en un hilo propio: quien llama a [sendVideo]/[sendAudio]
 * solo deja el paquete en una cola y vuelve al instante. Si la red no da abasto
 * y la cola crece, se tira vídeo hasta el siguiente fotograma clave (el audio se
 * conserva siempre): la imagen da un salto, pero el directo no se queda atrás.
 */
class RtmpPublisher(
    private val urls: List<String>,
    private val streamKey: String,
    private val listener: Listener
) {
    interface Listener {
        fun onConnecting()
        /** El servidor ha aceptado la emisión: a partir de aquí ya se ve en la plataforma. */
        fun onPublishing()
        /** Se ha cortado o no se ha podido conectar. [authProblem] = la clave no vale. */
        fun onFailed(message: String, authProblem: Boolean)
    }

    /** Lo necesario para empezar a mandar: cabeceras de los códecs y metadatos. */
    data class StreamInfo(
        val width: Int,
        val height: Int,
        val fps: Int,
        val videoBitrate: Int,
        val audioBitrate: Int,
        val audioSampleRate: Int,
        val avcConfig: ByteArray,   // AVCDecoderConfigurationRecord
        val aacConfig: ByteArray    // AudioSpecificConfig
    )

    private class Packet(
        val type: Int,
        val timestamp: Int,
        val payload: ByteArray,
        val keyFrame: Boolean,
        val config: Boolean = false,
        val queuedAt: Long = System.nanoTime()
    )

    private val queue = LinkedBlockingDeque<Packet>()
    @Volatile private var running = false
    @Volatile private var publishing = false
    @Volatile private var streamInfo: StreamInfo? = null
    private var thread: Thread? = null
    private var socket: Socket? = null
    private var out: OutputStream? = null

    // Tras un atasco (o al empezar) no se manda vídeo hasta un fotograma clave: un
    // fotograma "diferencia" sin su clave delante solo se vería como basura.
    @Volatile private var waitingKeyFrame = true

    // Datos del protocolo
    private var outChunkSize = 128
    private var inChunkSize = 128
    private var streamId = 0
    private var transactionId = 0
    private var bytesRead = 0L
    private var lastAck = 0L
    private var windowAckSize = 2_500_000L

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runLoop() }, "RtmpPublisher").apply { start() }
    }

    fun stop() {
        running = false
        publishing = false
        try { socket?.close() } catch (e: Exception) { /* ignorar */ }
        thread?.interrupt()
        thread = null
        queue.clear()
    }

    val isPublishing: Boolean get() = publishing

    /** Se llama cada vez que el codificador tiene la cabecera de los códecs (al arrancar). */
    fun setStreamInfo(info: StreamInfo) {
        streamInfo = info
    }

    /**
     * El codificador se ha reiniciado: su vídeo solo se entiende con la cabecera
     * nueva, así que se manda antes del siguiente fotograma clave.
     */
    fun updateVideoConfig(avc: ByteArray, timestampMs: Int) {
        streamInfo = streamInfo?.copy(avcConfig = avc)
        if (!publishing) return
        queue.removeIf { it.type == MSG_VIDEO && !it.config }
        waitingKeyFrame = true
        queue.offer(Packet(MSG_VIDEO, timestampMs, byteArrayOf(0x17, 0x00, 0, 0, 0) + avc, true, config = true))
    }

    /** Cuánto lleva esperando en la cola lo más antiguo, en ms (0 = la red va al día). */
    fun backlogMs(): Long {
        val head = queue.peekFirst() ?: return 0
        return (System.nanoTime() - head.queuedAt) / 1_000_000L
    }

    fun sendVideo(timestampMs: Int, data: ByteArray, keyFrame: Boolean) {
        if (!publishing) return
        // Más de 1,5 s de retraso acumulado: se tira el vídeo pendiente y se espera a
        // la siguiente clave. La imagen da un salto, pero el directo vuelve a ir al día
        // en vez de arrastrar el retraso para siempre.
        if (backlogMs() > 1500) {
            queue.removeIf { it.type == MSG_VIDEO && !it.config }
            waitingKeyFrame = true
            Log.w(TAG, "La red no da abasto: se descarta vídeo atrasado")
        }
        if (waitingKeyFrame) {
            if (!keyFrame) return
            waitingKeyFrame = false
        }
        queue.offer(Packet(MSG_VIDEO, timestampMs, flvVideoFrame(data, keyFrame), keyFrame))
    }

    fun sendAudio(timestampMs: Int, data: ByteArray) {
        if (!publishing) return
        if (backlogMs() > 4000) return
        queue.offer(Packet(MSG_AUDIO, timestampMs, byteArrayOf(0xAF.toByte(), 0x01) + data, false))
    }

    /** true mientras no haya mandado aún un fotograma clave (para pedirle uno al codificador). */
    val needsKeyFrame: Boolean get() = publishing && waitingKeyFrame

    // ---------------------------------------------------------------------------

    private fun runLoop() {
        listener.onConnecting()
        var lastError = "No se pudo conectar"
        var auth = false
        var connected = false
        for (url in urls) {
            if (!running) return
            try {
                connectAndPublish(url)
                connected = true
                break
            } catch (e: RtmpAuthException) {
                lastError = e.message ?: "Clave no válida"
                auth = true
                break
            } catch (e: Exception) {
                Log.w(TAG, "Fallo conectando a $url", e)
                lastError = e.message ?: e.javaClass.simpleName
                closeSocket()
                // Si el servidor ya respondió como RTMP, probar otra dirección no
                // arregla nada (el problema no es la red).
                if (reachedServer) break
            }
        }
        if (!connected) {
            closeSocket()
            if (running) listener.onFailed(friendlyError(lastError), auth)
            running = false
            return
        }

        publishing = true
        waitingKeyFrame = true
        listener.onPublishing()

        // Hilo lector: responde a los "ping" del servidor y detecta si cierra.
        val reader = Thread({
            try {
                while (running) readMessage()
            } catch (e: Exception) {
                if (running) {
                    Log.w(TAG, "Conexión cerrada por el servidor", e)
                    closeSocket()
                }
            }
        }, "RtmpReader").apply { isDaemon = true; start() }

        try {
            while (running) {
                val p = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                writeMessage(if (p.type == MSG_VIDEO) CSID_VIDEO else CSID_AUDIO, p.type, p.timestamp, streamId, p.payload)
            }
        } catch (e: Exception) {
            if (running) {
                Log.w(TAG, "Error enviando", e)
                publishing = false
                running = false
                closeSocket()
                listener.onFailed(friendlyError(e.message ?: "Conexión perdida"), false)
            }
        } finally {
            reader.interrupt()
            publishing = false
            closeSocket()
        }
    }

    private fun friendlyError(raw: String): String = when {
        raw.contains("UnknownHost", true) || raw.contains("resolve", true) -> "Sin conexión a internet"
        raw.contains("timed out", true) || raw.contains("timeout", true) -> "El servidor no responde"
        raw.contains("EOF", true) || raw.contains("reset", true) || raw.contains("closed", true) ->
            "El servidor cortó la conexión (revisa la clave)"
        else -> raw
    }

    private fun closeSocket() {
        try { socket?.close() } catch (e: Exception) { /* ignorar */ }
        socket = null
        out = null
    }

    private lateinit var input: DataInputStream
    private var reachedServer = false

    private fun connectAndPublish(url: String) {
        val uri = URI(url)
        val secure = uri.scheme.equals("rtmps", true)
        val host = uri.host ?: throw IOException("URL no válida: $url")
        val port = if (uri.port > 0) uri.port else if (secure) 443 else 1935
        val app = uri.path.trim('/').ifEmpty { throw IOException("URL sin aplicación: $url") }
        val tcUrl = "${uri.scheme}://$host${if (uri.port > 0) ":$port" else ""}/$app"

        val raw = Socket()
        raw.tcpNoDelay = true
        // Búfer de envío pequeño: uno grande esconde segundos de retraso en el
        // sistema, donde ya no se pueden descartar si la red va justa.
        raw.sendBufferSize = 64 * 1024
        raw.connect(InetSocketAddress(host, port), 8000)
        val sock: Socket = if (secure) {
            (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, host, port, true).also { (it as SSLSocket).startHandshake() }
        } else raw
        sock.soTimeout = 10000
        socket = sock
        input = DataInputStream(BufferedInputStream(CountingInputStream(sock.getInputStream())))
        val o = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
        out = o

        outChunkSize = 128; inChunkSize = 128; bytesRead = 0; lastAck = 0
        inHeaders.clear()

        handshake(o)
        reachedServer = true

        // Trozos grandes = menos cabeceras por fotograma.
        writeMessage(CSID_CONTROL, MSG_SET_CHUNK_SIZE, 0, 0, int32(4096))
        outChunkSize = 4096

        val connectTx = ++transactionId
        writeMessage(CSID_COMMAND, MSG_AMF0_COMMAND, 0, 0, Amf0.encode(
            "connect", connectTx.toDouble(),
            linkedMapOf<String, Any?>(
                "app" to app,
                "type" to "nonprivate",
                "flashVer" to "FMLE/3.0 (compatible; FMSc/1.0)",
                "tcUrl" to tcUrl
            )
        ))
        awaitResult(connectTx)

        writeMessage(CSID_COMMAND, MSG_AMF0_COMMAND, 0, 0, Amf0.encode("releaseStream", (++transactionId).toDouble(), null, streamKey))
        writeMessage(CSID_COMMAND, MSG_AMF0_COMMAND, 0, 0, Amf0.encode("FCPublish", (++transactionId).toDouble(), null, streamKey))
        val createTx = ++transactionId
        writeMessage(CSID_COMMAND, MSG_AMF0_COMMAND, 0, 0, Amf0.encode("createStream", createTx.toDouble(), null))
        val created = awaitResult(createTx)
        streamId = (created.getOrNull(3) as? Double)?.toInt() ?: 1

        writeMessage(CSID_STREAM, MSG_AMF0_COMMAND, 0, streamId, Amf0.encode("publish", 0.0, null, streamKey, "live"))
        try {
            awaitPublishStart()
        } catch (e: RtmpAuthException) {
            throw e
        } catch (e: IOException) {
            // YouTube y Twitch no explican nada: si la clave no vale (o el canal no
            // tiene los directos activados), simplemente cuelgan al pedir "publish".
            throw RtmpAuthException("La plataforma rechazó la clave (revísala y comprueba que tu canal puede emitir en directo)")
        }
        sock.soTimeout = 0

        val info = streamInfo ?: throw IOException("Faltan los datos del códec")
        sendHeaders(info)
    }

    private fun sendHeaders(info: StreamInfo) {
        val meta = linkedMapOf<String, Any?>(
            "duration" to 0.0,
            "width" to info.width.toDouble(),
            "height" to info.height.toDouble(),
            "videodatarate" to info.videoBitrate / 1000.0,
            "framerate" to info.fps.toDouble(),
            "videocodecid" to 7.0,
            "audiodatarate" to info.audioBitrate / 1000.0,
            "audiosamplerate" to info.audioSampleRate.toDouble(),
            "audiosamplesize" to 16.0,
            "stereo" to true,
            "audiocodecid" to 10.0,
            "encoder" to "QuickStream"
        )
        writeMessage(CSID_STREAM, MSG_AMF0_DATA, 0, streamId, Amf0.encode("@setDataFrame", "onMetaData", Amf0.EcmaArray(meta)))
        writeMessage(CSID_VIDEO, MSG_VIDEO, 0, streamId, byteArrayOf(0x17, 0x00, 0, 0, 0) + info.avcConfig)
        writeMessage(CSID_AUDIO, MSG_AUDIO, 0, streamId, byteArrayOf(0xAF.toByte(), 0x00) + info.aacConfig)
    }

    private fun handshake(o: OutputStream) {
        val c1 = ByteArray(1536)
        Random.nextBytes(c1)
        for (i in 0 until 8) c1[i] = 0
        o.write(0x03)
        o.write(c1)
        o.flush()
        val s0 = input.readUnsignedByte()
        if (s0 != 0x03) throw IOException("Respuesta RTMP inesperada ($s0)")
        val s1 = ByteArray(1536)
        input.readFully(s1)
        o.write(s1) // C2 = eco de S1
        o.flush()
        val s2 = ByteArray(1536)
        input.readFully(s2)
    }

    // --- Lectura de mensajes del servidor ------------------------------------------

    private class InHeader(var timestamp: Int = 0, var length: Int = 0, var type: Int = 0, var streamId: Int = 0) {
        var buffer: ByteArrayOutputStream? = null
    }

    private val inHeaders = HashMap<Int, InHeader>()

    private class Message(val type: Int, val payload: ByteArray)

    private fun readMessage(): Message {
        while (true) {
            val b0 = input.readUnsignedByte()
            val fmt = b0 shr 6
            var csid = b0 and 0x3F
            if (csid == 0) csid = 64 + input.readUnsignedByte()
            else if (csid == 1) csid = 64 + input.readUnsignedByte() + input.readUnsignedByte() * 256
            val h = inHeaders.getOrPut(csid) { InHeader() }
            var ts = 0
            if (fmt <= 2) ts = readUInt24()
            if (fmt <= 1) {
                h.length = readUInt24()
                h.type = input.readUnsignedByte()
            }
            if (fmt == 0) {
                // El id de flujo va en little-endian.
                val a = input.readUnsignedByte(); val b = input.readUnsignedByte()
                val c = input.readUnsignedByte(); val d = input.readUnsignedByte()
                h.streamId = a or (b shl 8) or (c shl 16) or (d shl 24)
            }
            if (fmt <= 2 && ts == 0xFFFFFF) ts = input.readInt()
            if (fmt == 0) h.timestamp = ts else if (fmt <= 2) h.timestamp += ts

            val buf = h.buffer ?: ByteArrayOutputStream(h.length).also { h.buffer = it }
            val toRead = minOf(inChunkSize, h.length - buf.size())
            val chunk = ByteArray(toRead)
            input.readFully(chunk)
            buf.write(chunk)
            maybeAck()
            if (buf.size() >= h.length) {
                h.buffer = null
                val msg = Message(h.type, buf.toByteArray())
                handleControl(msg)
                return msg
            }
        }
    }

    private fun handleControl(msg: Message) {
        val p = msg.payload
        when (msg.type) {
            MSG_SET_CHUNK_SIZE -> if (p.size >= 4) inChunkSize = readInt32(p, 0) and 0x7FFFFFFF
            MSG_WINDOW_ACK_SIZE -> if (p.size >= 4) windowAckSize = readInt32(p, 0).toLong() and 0xFFFFFFFFL
            MSG_USER_CONTROL -> if (p.size >= 6 && ((p[0].toInt() and 0xFF) shl 8 or (p[1].toInt() and 0xFF)) == 6) {
                // Ping del servidor: hay que contestar o acaba cortando.
                val resp = byteArrayOf(0, 7, p[2], p[3], p[4], p[5])
                synchronized(this) { writeMessage(CSID_CONTROL, MSG_USER_CONTROL, 0, 0, resp) }
            }
        }
    }

    private fun maybeAck() {
        if (bytesRead - lastAck >= windowAckSize / 2) {
            lastAck = bytesRead
            writeMessage(CSID_CONTROL, MSG_ACK, 0, 0, int32(bytesRead.toInt()))
        }
    }

    private fun awaitResult(tx: Int): List<Any?> {
        while (true) {
            val m = readMessage()
            if (m.type != MSG_AMF0_COMMAND) continue
            val values = Amf0.decodeAll(m.payload)
            val name = values.getOrNull(0) as? String ?: continue
            val id = (values.getOrNull(1) as? Double)?.toInt()
            if (name == "_result" && id == tx) return values
            if (name == "_error" && id == tx) {
                val desc = (values.getOrNull(3) as? Map<*, *>)?.get("description") as? String
                throw IOException(desc ?: "El servidor rechazó la conexión")
            }
        }
    }

    private fun awaitPublishStart() {
        while (true) {
            val m = readMessage()
            if (m.type != MSG_AMF0_COMMAND) continue
            val values = Amf0.decodeAll(m.payload)
            val name = values.getOrNull(0) as? String ?: continue
            if (name == "onStatus" || name == "_error") {
                val info = values.getOrNull(3) as? Map<*, *>
                val code = info?.get("code") as? String ?: ""
                val desc = info?.get("description") as? String
                if (code == "NetStream.Publish.Start") return
                if (code.contains("BadName", true) || code.contains("Rejected", true) ||
                    code.contains("Failed", true) || name == "_error") {
                    throw RtmpAuthException(desc ?: "La clave de retransmisión no es válida")
                }
            }
        }
    }

    // --- Escritura ----------------------------------------------------------------

    @Synchronized
    private fun writeMessage(csid: Int, type: Int, timestamp: Int, msgStreamId: Int, payload: ByteArray) {
        val o = out ?: throw IOException("Sin conexión")
        val extended = timestamp >= 0xFFFFFF
        val ts = if (extended) 0xFFFFFF else timestamp
        // Cabecera completa (tipo 0) en cada mensaje: algo más de bytes, pero sin
        // estado compartido entre audio y vídeo que se pueda desincronizar.
        o.write(csid and 0x3F)
        writeUInt24(o, ts)
        writeUInt24(o, payload.size)
        o.write(type)
        o.write(msgStreamId and 0xFF); o.write((msgStreamId shr 8) and 0xFF)
        o.write((msgStreamId shr 16) and 0xFF); o.write((msgStreamId shr 24) and 0xFF)
        if (extended) o.write(int32(timestamp))
        var offset = 0
        while (offset < payload.size) {
            if (offset > 0) {
                o.write(0xC0 or (csid and 0x3F))
                if (extended) o.write(int32(timestamp))
            }
            val len = minOf(outChunkSize, payload.size - offset)
            o.write(payload, offset, len)
            offset += len
        }
        o.flush()
    }

    private fun readUInt24(): Int =
        (input.readUnsignedByte() shl 16) or (input.readUnsignedByte() shl 8) or input.readUnsignedByte()

    private fun writeUInt24(o: OutputStream, v: Int) {
        o.write((v shr 16) and 0xFF); o.write((v shr 8) and 0xFF); o.write(v and 0xFF)
    }

    private inner class CountingInputStream(private val inner: InputStream) : InputStream() {
        override fun read(): Int = inner.read().also { if (it >= 0) bytesRead++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            inner.read(b, off, len).also { if (it > 0) bytesRead += it }
    }

    private class RtmpAuthException(message: String) : IOException(message)

    companion object {
        private const val CSID_CONTROL = 2
        private const val CSID_COMMAND = 3
        private const val CSID_STREAM = 4
        private const val CSID_AUDIO = 5
        private const val CSID_VIDEO = 6

        private const val MSG_SET_CHUNK_SIZE = 1
        private const val MSG_ACK = 3
        private const val MSG_USER_CONTROL = 4
        private const val MSG_WINDOW_ACK_SIZE = 5
        private const val MSG_AUDIO = 8
        private const val MSG_VIDEO = 9
        private const val MSG_AMF0_DATA = 18
        private const val MSG_AMF0_COMMAND = 20

        private fun int32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

        private fun readInt32(b: ByteArray, o: Int) =
            ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
                ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

        /**
         * Convierte un fotograma H.264 de MediaCodec (NALs separados por códigos de
         * inicio 00 00 01) al formato FLV: cada NAL precedido de su longitud.
         */
        fun flvVideoFrame(annexB: ByteArray, keyFrame: Boolean): ByteArray {
            val out = ByteArrayOutputStream(annexB.size + 32)
            out.write(if (keyFrame) 0x17 else 0x27)
            out.write(0x01)
            out.write(0); out.write(0); out.write(0) // sin fotogramas B: desfase 0
            for (nal in splitNals(annexB)) {
                val type = nal[0].toInt() and 0x1F
                if (type == 7 || type == 8 || type == 9) continue // SPS/PPS/AUD ya van aparte
                out.write(int32(nal.size))
                out.write(nal)
            }
            return out.toByteArray()
        }

        fun splitNals(data: ByteArray): List<ByteArray> {
            val starts = mutableListOf<Pair<Int, Int>>() // (inicio del código, inicio del NAL)
            var i = 0
            while (i + 2 < data.size) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                    if (data[i + 2].toInt() == 1) { starts.add(i to i + 3); i += 3; continue }
                    if (i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                        starts.add(i to i + 4); i += 4; continue
                    }
                }
                i++
            }
            if (starts.isEmpty()) return if (data.isNotEmpty()) listOf(data) else emptyList()
            return starts.mapIndexed { idx, (_, nalStart) ->
                val end = if (idx + 1 < starts.size) starts[idx + 1].first else data.size
                data.copyOfRange(nalStart, end)
            }.filter { it.isNotEmpty() }
        }

        /** Construye el AVCDecoderConfigurationRecord a partir del SPS y el PPS. */
        fun avcConfig(sps: ByteArray, pps: ByteArray): ByteArray {
            val o = ByteArrayOutputStream()
            o.write(1); o.write(sps[1].toInt()); o.write(sps[2].toInt()); o.write(sps[3].toInt())
            o.write(0xFF); o.write(0xE1)
            o.write(sps.size shr 8); o.write(sps.size and 0xFF); o.write(sps)
            o.write(1)
            o.write(pps.size shr 8); o.write(pps.size and 0xFF); o.write(pps)
            return o.toByteArray()
        }
    }
}

/** Codificación AMF0 (el formato de los comandos RTMP), solo los tipos que se usan. */
object Amf0 {
    class EcmaArray(val map: Map<String, Any?>)

    fun encode(vararg values: Any?): ByteArray {
        val o = ByteArrayOutputStream()
        values.forEach { write(o, it) }
        return o.toByteArray()
    }

    private fun writeString(o: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        o.write(b.size shr 8); o.write(b.size and 0xFF); o.write(b)
    }

    private fun writeProps(o: ByteArrayOutputStream, map: Map<*, *>) {
        map.forEach { (k, v) -> writeString(o, k.toString()); write(o, v) }
        o.write(0); o.write(0); o.write(9)
    }

    private fun write(o: ByteArrayOutputStream, v: Any?) {
        when (v) {
            null -> o.write(5)
            is Number -> {
                o.write(0)
                val bits = java.lang.Double.doubleToLongBits(v.toDouble())
                for (i in 7 downTo 0) o.write(((bits shr (i * 8)) and 0xFF).toInt())
            }
            is Boolean -> { o.write(1); o.write(if (v) 1 else 0) }
            is String -> { o.write(2); writeString(o, v) }
            is EcmaArray -> {
                o.write(8)
                val n = v.map.size
                o.write(n shr 24); o.write(n shr 16); o.write(n shr 8); o.write(n)
                writeProps(o, v.map)
            }
            is Map<*, *> -> { o.write(3); writeProps(o, v) }
            else -> throw IllegalArgumentException("Tipo AMF0 no soportado: ${v.javaClass}")
        }
    }

    fun decodeAll(data: ByteArray): List<Any?> {
        val r = Reader(data)
        val list = mutableListOf<Any?>()
        try {
            while (r.pos < data.size) list.add(r.value())
        } catch (e: Exception) { /* lo que quede sin entender se ignora */ }
        return list
    }

    private class Reader(val d: ByteArray) {
        var pos = 0
        fun u8() = d[pos++].toInt() and 0xFF
        fun u16() = (u8() shl 8) or u8()
        fun u32() = (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8()
        fun str(len: Int) = String(d, pos, len, Charsets.UTF_8).also { pos += len }

        fun props(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            while (true) {
                val k = str(u16())
                if (k.isEmpty() && d[pos].toInt() == 9) { pos++; return m }
                m[k] = value()
            }
        }

        fun value(): Any? = when (val t = u8()) {
            0 -> { var bits = 0L; repeat(8) { bits = (bits shl 8) or u8().toLong() }; java.lang.Double.longBitsToDouble(bits) }
            1 -> u8() != 0
            2 -> str(u16())
            3 -> props()
            5, 6 -> null
            8 -> { u32(); props() }
            10 -> { val n = u32(); List(n) { value() } }
            11 -> { pos += 10; null }
            12 -> str(u32())
            else -> throw IllegalStateException("AMF0 tipo $t")
        }
    }
}
