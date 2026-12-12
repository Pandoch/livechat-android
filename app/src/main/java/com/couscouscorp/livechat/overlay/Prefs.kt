package com.couscouscorp.livechat.overlay

import android.content.Context

/** Préférences d'affichage de l'overlay. */
object Prefs {
    private const val FILE = "livechat.prefs"
    private const val KEY_ALIGN = "landscape_align"

    /** Position horizontale du média quand le téléphone est en paysage. */
    enum class Align { LEFT, CENTER, RIGHT }

    fun landscapeAlign(ctx: Context): Align {
        val v = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_ALIGN, "CENTER")
        return runCatching { Align.valueOf(v ?: "CENTER") }.getOrDefault(Align.CENTER)
    }

    fun setLandscapeAlign(ctx: Context, align: Align) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY_ALIGN, align.name).apply()
    }
}
