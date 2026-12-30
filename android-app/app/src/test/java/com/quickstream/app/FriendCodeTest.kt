package com.quickstream.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FriendCodeTest {
    @Test fun todosVanYVuelven() {
        for (a in FriendCode.ANIMALS.indices) for (m in 1..FriendCode.MINERALS.size) {
            val c = FriendCode(a, m, (a + m) % 10, "José Luis")
            assertEquals(c, FriendCode.parse(c.toString()))
            assertEquals(c, FriendCode.parse("${c.number} / José Luis"))
        }
        for (f in 0..9) assertEquals(f, FriendCode.parse(FriendCode(1, 1, f, "Ana").toString())!!.digit)
    }

    @Test fun formatoYNumeros() {
        assertEquals("Perro de oro dobledualizado / Ana", FriendCode(1, 1, 4, "Ana").toString())
        assertEquals(FriendCode(1, 1, 4, "ana"), FriendCode.parse("PERRO ORO 4/ana"))
        assertEquals("Gato de plata casidiezado / Ana", FriendCode(2, 2, 9, "Ana").toString())
        assertEquals(FriendCode(2, 2, 8, "Ana"), FriendCode.parse("gato de plata diez menos linea / Ana"))
        assertEquals(FriendCode(2, 2, 0, "Ana"), FriendCode.parse("gato plata cero / Ana"))
        assertEquals(FriendCode(0, 1, 0, "Fran"), FriendCode.parse("Huevo de oro original / Fran"))
        assertEquals(FriendCode(0, 1, 4, "Fran"), FriendCode.parse("Original de oro, cuadrado / Fran")) // de la 1.43
        assertEquals(FriendCode(2, 2, 2, "Ana"), FriendCode.parse("gato de plata, dual / Ana"))
        assertEquals(FriendCode(2, 2, 4, "Ana"), FriendCode.parse("Gato de plata, cuadrado / Ana")) // de la 1.43
        assertEquals("Huevo Misterioso de oro dobledualizado / Fran", FriendCode(0, 1, 4, "Fran").toString())
    }

    @Test fun rechazaLoQueNoEs() {
        for (bad in listOf("", "hola", "perro", "perro de oro, cuadrado", "perro de oro / Ana",
            "perro de oro 4 /  ", "perro de queso 4 / Ana", "1-0-4 / Ana", "9999-1-4 / Ana", "1-1-10 / Ana")) {
            assertNull(bad, FriendCode.parse(bad))
        }
    }

    @Test fun sinRepetidos() {
        assertEquals(FriendCode.ANIMALS.size, FriendCode.ANIMALS.map { FriendCode.plain(it) }.toSet().size)
        assertEquals(FriendCode.MINERALS.size, FriendCode.MINERALS.map { FriendCode.plain(it) }.toSet().size)
    }
}
