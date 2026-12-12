package com.couscouscorp.livechat.overlay

import android.graphics.Color
import android.graphics.Typeface

/** Couleurs et mesures de l'overlay, reprises au plus près de OverlayWindow.xaml / OverlayTheme.swift. */
object OverlayTheme {
    val green = Color.rgb(0, 255, 70)                 // #00FF46 anneau / barre
    val frameBg = Color.rgb(0x10, 0x11, 0x14)         // #101114
    val pillBg = Color.argb((0.90 * 255).toInt(), 0x10, 0x11, 0x14)
    val pillBorder = Color.argb((0.20 * 255).toInt(), 0, 255, 70)
    val avatarBg = Color.rgb(0x1B, 0x1E, 0x24)        // #1B1E24
    val canvasBg = Color.rgb(0x08, 0x09, 0x0C)        // fond (aperçu)

    // Dégradé du panneau audio (#2B2F7A → #16181F → #0F3A22)
    val audioTop = Color.rgb(0x2B, 0x2F, 0x7A)
    val audioMid = Color.rgb(0x16, 0x18, 0x1F)
    val audioBottom = Color.rgb(0x0F, 0x3A, 0x22)

    const val greenRingWidthDp = 3f

    /** Police « meme » : Impact si présente sur l'appareil, sinon une grasse condensée de repli. */
    val captionTypeface: Typeface by lazy {
        runCatching { Typeface.create("sans-serif-condensed", Typeface.BOLD) }.getOrDefault(Typeface.DEFAULT_BOLD)
    }
    val senderTypeface: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
}
