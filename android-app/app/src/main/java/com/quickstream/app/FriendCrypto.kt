package com.quickstream.app

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cifrado de extremo a extremo entre amigos. Cada móvil crea un par de claves (P-256) y la
 * privada no sale de él. Con la suya y la pública del otro, los dos calculan la misma clave
 * (ECDH + HKDF-SHA256), una para cada sentido, y cifran con AES-256-GCM.
 *
 * La pública llega a través del servidor, y cada móvil se queda con la primera que recibe de
 * cada amigo. Para comprobar que nadie la cambió por el camino está [safetyCode]. Como la
 * clave es siempre la misma, quien robara la de un móvil podría leer también lo anterior.
 */
object FriendCrypto {
    private const val NONCE = 12
    private const val TAG_BITS = 128
    private val random = SecureRandom()

    fun encode(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
    fun decode(s: String): ByteArray = Base64.getDecoder().decode(s)

    /** Un par nuevo: privada y pública. */
    fun newKeys(): Pair<String, String> {
        val g = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), random) }
        val p = g.generateKeyPair()
        return encode(p.private.encoded) to encode(p.public.encoded)
    }

    private fun publicKey(s: String) = (KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decode(s))) as ECPublicKey)
        .also { require(it.params.order.bitLength() == 256) }

    fun isValidPublic(s: String): Boolean = s.length < 200 && try { publicKey(s); true } catch (e: Exception) { false }

    /** La clave de lo que manda [from] a [to] (códigos de amigo). */
    fun sharedKey(myPrivate: String, theirPublic: String, from: String, to: String): ByteArray {
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(decode(myPrivate))))
            doPhase(publicKey(theirPublic), true)
            generateSecret()
        }
        // HKDF con sal de ceros y un solo bloque.
        val prk = hmac(ByteArray(32), secret)
        return hmac(prk, "quickstream-e2e-1|$from|$to".toByteArray() + 1)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    fun newFileKey() = ByteArray(32).also { random.nextBytes(it) }

    /** [context]: qué es (p. ej. «msg:» y su identificador). Abrirlo como otra cosa falla. */
    fun seal(key: ByteArray, context: String, data: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE).also { random.nextBytes(it) }
        return nonce + cipher(Cipher.ENCRYPT_MODE, key, nonce, context).doFinal(data)
    }

    /** Null si la clave no es esa o alguien lo ha tocado. */
    fun open(key: ByteArray, context: String, sealed: ByteArray): ByteArray? = try {
        cipher(Cipher.DECRYPT_MODE, key, sealed.copyOf(NONCE), context).doFinal(sealed, NONCE, sealed.size - NONCE)
    } catch (e: Exception) { null }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, context: String) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(context.toByteArray())
        }

    /** 30 cifras que salen iguales en los dos móviles si cada uno tiene la clave del otro. */
    fun safetyCode(a: String, b: String): String {
        val h = MessageDigest.getInstance("SHA-256").digest(listOf(a, b).sorted().joinToString("|").toByteArray())
        return (0 until 6).joinToString(" ") { i ->
            val n = (0 until 4).fold(0L) { acc, j -> (acc shl 8) or (h[i * 4 + j].toLong() and 0xFF) }
            "%05d".format(java.util.Locale.ROOT, n % 100000)
        }
    }
}
