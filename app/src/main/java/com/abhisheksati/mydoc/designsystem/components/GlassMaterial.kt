package com.abhisheksati.mydoc.designsystem.components

import androidx.compose.runtime.staticCompositionLocalOf

/** A small set of tuned materials; hardware and contrast policy still take precedence. */
enum class GlassAppearance { BALANCED, FROSTED, CLEAR }
enum class GlassMaterial { CHROME, MENU, PANEL }
val LocalGlassAppearance = staticCompositionLocalOf { GlassAppearance.BALANCED }

internal fun glassTintAlpha(dark: Boolean, appearance: GlassAppearance, material: GlassMaterial): Float {
    val chrome = when (appearance) {
        GlassAppearance.BALANCED -> if (dark) 0.50f else 0.46f
        GlassAppearance.FROSTED -> if (dark) 0.72f else 0.70f
        GlassAppearance.CLEAR -> if (dark) 0.34f else 0.30f
    }
    return when (material) {
        GlassMaterial.CHROME -> chrome
        GlassMaterial.MENU -> maxOf(chrome, 0.92f)
        GlassMaterial.PANEL -> maxOf(chrome, 0.96f)
    }
}
