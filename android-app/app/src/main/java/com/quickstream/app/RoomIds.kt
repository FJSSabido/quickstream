package com.quickstream.app

import android.content.SharedPreferences
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Nombres de sala con dueño.
 *
 * Cada enlace nace de un secreto aleatorio de 32 bytes que solo guarda este
 * móvil: el nombre de la sala son 12 caracteres sacados del SHA-256 de ese
 * secreto. Para emitir, la app manda el secreto al servidor (cabecera
 * X-QuickStream-Owner) y el servidor comprueba que encaja con el nombre. Así
 * nadie más puede emitir con tu enlace aunque lo tenga, y 12 caracteres (60
 * bits) no se pueden adivinar probando al azar.
 *
 * La cuenta tiene que ser la misma que roomFromOwnerSecret en server.js.
 */
object RoomIds {
    private const val ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789"
    private const val KEY_SECRET = "ownerSecret"
    private const val KEY_ROOM = "room"

    fun roomFromSecret(secret: String): String {
        val h = MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8))
        return (0 until 12).map { ALPHABET[h[it].toInt() and 31] }.joinToString("")
    }

    /** Secreto de dueño de [room], o null si esta sala no es de este móvil. */
    fun secretFor(prefs: SharedPreferences, room: String): String? =
        prefs.getString(KEY_SECRET, null)?.takeIf { roomFromSecret(it) == room }

    /** Crea un enlace nuevo (secreto + sala) y lo guarda. */
    fun newRoom(prefs: SharedPreferences): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val secret = bytes.joinToString("") { "%02x".format(it) }
        val room = roomFromSecret(secret)
        prefs.edit().putString(KEY_SECRET, secret).putString(KEY_ROOM, room).apply()
        return room
    }

    /**
     * Sala guardada si es de este móvil; si no (por ejemplo, una sala de 6
     * letras de una versión anterior), crea una nueva.
     */
    fun currentRoom(prefs: SharedPreferences): String {
        val saved = prefs.getString(KEY_ROOM, null)
        return if (saved != null && secretFor(prefs, saved) != null) saved else newRoom(prefs)
    }
}
