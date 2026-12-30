package com.quickstream.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileStatsTest {
    private fun e(id: String, direct: Boolean, who: String = "Ana") = Expulsion(id, 1L, direct, who, false)
    private fun ProfileStats.sorry() = copy(expulsions = expulsions.map { it.copy(sorry = true) })

    @Test fun elIconoDuraTresLlamadas() {
        var s = ProfileStats().expelled(e("a", direct = true))
        assertTrue(s.needsApology)
        s = s.sorry()
        repeat(3) { assertTrue(s.apologised); s = s.joined() }
        assertFalse(s.apologised)
        assertEquals(1, s.expulsions.size) // el perfil la sigue recordando
    }

    @Test fun otraExpulsionVuelveAEmpezar() {
        var s = ProfileStats().expelled(e("a", true)).sorry().joined().joined().joined().expelled(e("b", false))
        assertTrue(s.needsApology)
        assertEquals("🔗", s.icon)
        s = s.sorry()
        repeat(3) { assertTrue(s.apologised); s = s.joined() }
        assertFalse(s.apologised)
    }

    @Test fun directaYPorProximidad() {
        assertEquals("🔗", ProfileStats().expelled(e("a", false)).icon)
        assertEquals("🙏", ProfileStats().expelled(e("a", true)).expelled(e("b", true)).icon)
        val both = ProfileStats().expelled(e("a", true)).expelled(e("b", true)).sorry().joined().expelled(e("c", false))
        assertEquals("🙏2 🔗1", both.icon)
        assertEquals(2 to 0, both.marks(sorry = true))
        assertEquals(0 to 1, both.marks(sorry = false))
        // LiveKit avisa antes que el servidor: los detalles completan la misma, no suman otra.
        val s = ProfileStats().expelled(e("a", false, "")).expelled(e("a", false)).expelled(e("a", false, ""))
        assertEquals(1, s.expulsions.size)
        assertEquals("🔗", s.icon)
    }
}
