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
        assertTrue(s.onlyProxy)
        s = s.sorry()
        repeat(3) { assertTrue(s.apologised); s = s.joined() }
        assertFalse(s.apologised)
    }

    @Test fun directaYPorProximidad() {
        assertTrue(ProfileStats().expelled(e("a", false)).onlyProxy)
        assertFalse(ProfileStats().expelled(e("a", false)).expelled(e("b", true)).onlyProxy)
        // LiveKit avisa antes que el servidor: los detalles completan la misma, no suman otra.
        val s = ProfileStats().expelled(e("a", false, "")).expelled(e("a", false)).expelled(e("a", false, ""))
        assertEquals(1, s.expulsions.size)
        assertTrue(s.onlyProxy)
    }
}
