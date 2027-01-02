package com.quickstream.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerUrlTest {
    @Test fun sinNadaGuardadoUsaLaOficial() {
        for (s in listOf(null, "", "  ")) assertEquals("https://quickstream.es", ServerUrl.resolve(s))
    }

    @Test fun laAntiguaPasaALaNueva() {
        for (s in listOf("https://camstream-9ynp.onrender.com", " https://camstream-9ynp.onrender.com/ ", "https://CamStream-9ynp.onrender.com"))
            assertEquals("https://quickstream.es", ServerUrl.resolve(s))
    }

    @Test fun unServidorPropioSeRespeta() {
        assertEquals("https://mio.example.com", ServerUrl.resolve("https://mio.example.com/"))
        assertEquals("https://otro.onrender.com", ServerUrl.resolve("https://otro.onrender.com"))
    }
}
