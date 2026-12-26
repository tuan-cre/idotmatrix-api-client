package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface

/**
 * Winter-Minecraft visual theme (original procedural pixel art, inspired by the
 * look of minellion.io / Minecraft menus — no Mojang assets are used).
 *
 * One pixel grid unit drives everything: beveled stone panels, snow caps on
 * buttons, a hotbar bottom bar, tooltip dialogs and a hard text shadow.
 * Fonts are Silkscreen (OFL, bundled in assets/fonts with its license).
 */
object PixelTheme {

    // --- palette ---
    val BG = Color.rgb(20, 25, 34)            // snowy slate behind everything
    val PANEL = Color.rgb(43, 49, 59)         // raised stone panel
    val PANEL_DARK = Color.rgb(33, 38, 47)
    val SLOT = Color.rgb(13, 16, 22)          // recessed well / slot
    val EDGE_HI = Color.rgb(96, 104, 120)     // top/left bevel light
    val EDGE_MID = Color.rgb(70, 76, 90)
    val EDGE_LO = Color.rgb(24, 28, 36)       // bottom/right bevel shadow
    val OUTLINE = Color.rgb(5, 6, 9)
    val SNOW = Color.rgb(245, 251, 255)
    val ICE = Color.rgb(169, 207, 227)
    val TEXT = Color.rgb(242, 242, 242)
    val TEXT_MUTED = Color.rgb(166, 172, 184)
    val TEXT_DIM = Color.rgb(117, 124, 140)
    val SHADOW = Color.rgb(38, 38, 38)
    val GREEN = Color.rgb(106, 168, 63)       // primary / positive
    val GREEN_XP = Color.rgb(128, 255, 32)    // XP-bar fill
    val GREEN_DARK = Color.rgb(62, 102, 34)
    val AQUA = Color.rgb(85, 255, 255)
    val AQUA_DARK = Color.rgb(30, 96, 108)
    val GOLD = Color.rgb(255, 255, 85)
    val AMBER = Color.rgb(230, 184, 76)
    val RED = Color.rgb(224, 85, 85)
    val RED_DARK_FILL = Color.rgb(122, 47, 40)
    val STONE_BTN = Color.rgb(112, 112, 112)
    val TOOLTIP_FILL = Color.rgb(16, 0, 16)
    val TOOLTIP_BORDER = Color.rgb(42, 0, 168)

    private var fontRegular: Typeface? = null
    private var fontBold: Typeface? = null

    fun font(ctx: Context, bold: Boolean = false): Typeface {
        val cached = if (bold) fontBold else fontRegular
        if (cached != null) return cached
        val path = if (bold) "fonts/silkscreen_bold.ttf" else "fonts/silkscreen_regular.ttf"
        val created = try {
            Typeface.createFromAsset(ctx.assets, path)
        } catch (_: Exception) {
            Typeface.MONOSPACE
        }
        if (bold) fontBold = created else fontRegular = created
        return created
    }

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    /** Hard offset shadow like Minecraft text (no blur). */
    fun hardShadow(view: android.widget.TextView) {
        val d = view.resources.displayMetrics.density
        view.setShadowLayer(0f, 2f * d, 2f * d, SHADOW)
    }

    fun darken(color: Int, factor: Float = 0.72f): Int {
        return Color.rgb(
            (Color.red(color) * factor).toInt().coerceIn(0, 255),
            (Color.green(color) * factor).toInt().coerceIn(0, 255),
            (Color.blue(color) * factor).toInt().coerceIn(0, 255),
        )
    }

    fun lighten(color: Int, factor: Float = 1.28f): Int {
        return Color.rgb(
            (Color.red(color) * factor).toInt().coerceIn(0, 255),
            (Color.green(color) * factor).toInt().coerceIn(0, 255),
            (Color.blue(color) * factor).toInt().coerceIn(0, 255),
        )
    }
}
