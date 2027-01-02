package com.quickstream.app

import android.content.Context

/** La dirección del servidor: la que se haya escrito en los ajustes o, si no, la oficial. */
object ServerUrl {
    const val DEFAULT = "https://quickstream.es"

    /** La oficial hasta la 1.62. Es el mismo servidor, y los móviles la tienen guardada. */
    const val OLD = "https://camstream-9ynp.onrender.com"

    fun of(ctx: Context): String = resolve(
        ctx.applicationContext.getSharedPreferences("quickstream_prefs", Context.MODE_PRIVATE).getString("serverUrl", null))

    /** [saved]: lo guardado en los ajustes. La dirección antigua pasa a ser la nueva. */
    fun resolve(saved: String?): String {
        val url = saved?.trim()?.trimEnd('/').orEmpty()
        return if (url.isEmpty() || url.equals(OLD, ignoreCase = true)) DEFAULT else url
    }

    /** Para Spreaker, que solo acepta volver a la dirección con la que se registró la app. */
    fun forSpreaker(ctx: Context): String = of(ctx).let { if (it == DEFAULT) OLD else it }
}
