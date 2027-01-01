package com.quickstream.app

import org.junit.Assert.*
import org.junit.Test

class FriendCryptoTest {
    private val ana = FriendCrypto.newKeys()
    private val pepa = FriendCrypto.newKeys()
    private val toPepa = FriendCrypto.sharedKey(ana.first, pepa.second, "ana", "pepa")
    private val data = "¡Hola! 👋".toByteArray()

    @Test fun `los dos calculan la misma clave, distinta en cada sentido`() {
        assertArrayEquals(toPepa, FriendCrypto.sharedKey(pepa.first, ana.second, "ana", "pepa"))
        assertFalse(toPepa.contentEquals(FriendCrypto.sharedKey(pepa.first, ana.second, "pepa", "ana")))
    }

    @Test fun `se abre lo cifrado y nunca sale igual dos veces`() {
        val a = FriendCrypto.seal(toPepa, "msg:1", data)
        assertArrayEquals(data, FriendCrypto.open(toPepa, "msg:1", a))
        assertFalse(a.contentEquals(FriendCrypto.seal(toPepa, "msg:1", data)))
    }

    @Test fun `no se abre con otra clave, como otro mensaje, tocado o cortado`() {
        val a = FriendCrypto.seal(toPepa, "msg:1", data)
        val otra = FriendCrypto.sharedKey(FriendCrypto.newKeys().first, pepa.second, "ana", "pepa")
        assertNull(FriendCrypto.open(otra, "msg:1", a))
        assertNull(FriendCrypto.open(toPepa, "msg:2", a))
        for (i in a.indices) assertNull(FriendCrypto.open(toPepa, "msg:1", a.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }))
        for (n in 0 until a.size) assertNull(FriendCrypto.open(toPepa, "msg:1", a.copyOf(n)))
    }

    @Test fun `el codigo de seguridad coincide y cambia con la clave`() {
        val c = FriendCrypto.safetyCode(ana.second, pepa.second)
        assertTrue(Regex("(\\d{5} ){5}\\d{5}").matches(c))
        assertEquals(c, FriendCrypto.safetyCode(pepa.second, ana.second))
        assertNotEquals(c, FriendCrypto.safetyCode(ana.second, FriendCrypto.newKeys().second))
    }

    @Test fun `rechaza claves que no valen`() {
        assertTrue(FriendCrypto.isValidPublic(ana.second))
        for (s in listOf("", "hola", ana.first, ana.second.dropLast(8))) assertFalse(FriendCrypto.isValidPublic(s))
    }
}
