package com.quickstream.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FriendCodeTest {
    private val alphabet = "abcdefghijkmnpqrstuvwxyz23456789"

    @Test fun idaYVuelta() {
        val r = java.util.Random(7)
        val ids = List(20000) { (1..12).map { alphabet[r.nextInt(32)] }.joinToString("") } + "aaaaaaaaaaaa" + "999999999999"
        for (id in ids) {
            assertEquals(id, FriendCode.parse(FriendCode.short(id)))
            assertEquals(id, FriendCode.parse(FriendCode.long(id)))
            assertEquals(id, FriendCode.parse(FriendCode.short(id).replace(" de ", " ").replace("·", "").uppercase()))
        }
    }

    @Test fun rechazaLoQueNoEs() {
        val ok = FriendCode.short("abcdefghijkm")
        for (bad in listOf("", "hola", "gato", "$ok gato", ok.substringBeforeLast(" "), ok.replaceFirst(Regex("\\d"), "11"))) {
            assertNull(bad, FriendCode.parse(bad))
        }
    }

    @Test fun laWebDiceLoMismo() {
        val html = File("../../server/public/amigo.html").readText()
        fun list(n: String) = Regex("const $n = '([^']*)'").find(html)!!.groupValues[1].split(" ")
        assertEquals(FriendCode.ANIMALS, list("ANIMALS"))
        assertEquals(FriendCode.MINERALS, list("MINERALS"))
        assertTrue(FriendCode.ANIMALS.toSet().size == FriendCode.ANIMALS.size)
        // Ejemplo calculado con el código de la web.
        assertEquals("Cadejo de cobalto 0 · Puma de berilo 8 · Hidra de cornalina 2 · Grifo", FriendCode.short("abcdefghijkm"))
    }
}
