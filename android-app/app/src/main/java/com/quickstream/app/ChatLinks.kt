package com.quickstream.app

/** Un enlace dentro de un mensaje: de [start] a [end] (sin incluir) y a dónde lleva. */
data class ChatLink(val start: Int, val end: Int, val url: String)

/**
 * Encuentra los enlaces de un mensaje de chat. Mismas reglas que watch.html: con
 * http(s)://, con www., o sin nada de eso si acaba en una terminación habitual.
 */
object ChatLinks {
    private val LINK = Regex(
        """(?:https?://|www\.)[^\s<>"]+|(?:[a-z0-9-]+\.)+(?:com|es|net|org|tv|io|gg|me|app|dev|live|info|eu|cat|gal|be|ly)(?![\w.@-]*[\w@])(?:[/?#][^\s<>"]*)?""",
        RegexOption.IGNORE_CASE
    )
    private const val TRAILING = ".,;:!?'*]}»”…"

    fun find(text: String): List<ChatLink> = LINK.findAll(text).mapNotNull { match ->
        val start = match.range.first
        // Parte de un correo o de otra palabra: no es un enlace.
        val before = text.getOrNull(start - 1)
        if (before != null && (before in 'a'..'z' || before in 'A'..'Z' || before in '0'..'9' || before in "_@.-/")) {
            return@mapNotNull null
        }
        // La puntuación del final es de la frase, no del enlace.
        var shown = match.value.trimEnd { it in TRAILING }
        while (shown.endsWith(')') && shown.count { it == ')' } > shown.count { it == '(' }) shown = shown.dropLast(1)
        val scheme = Regex("^https?://", RegexOption.IGNORE_CASE).find(shown)?.value
        if (shown.length <= (scheme?.length ?: 0)) return@mapNotNull null
        // El esquema en minúsculas: Android no reconoce "HTTPS://".
        val url = if (scheme == null) "https://$shown" else scheme.lowercase() + shown.substring(scheme.length)
        ChatLink(start, start + shown.length, url)
    }.toList()
}
