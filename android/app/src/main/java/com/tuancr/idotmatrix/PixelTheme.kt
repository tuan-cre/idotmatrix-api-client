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

    // --- palette (soft slate, muted accents; low-glare for long sessions) ---
    val BG = Color.rgb(24, 29, 38)
    val PANEL = Color.rgb(43, 49, 60)
    val PANEL_DARK = Color.rgb(35, 41, 51)
    val SLOT = Color.rgb(20, 24, 32)
    val EDGE_HI = Color.rgb(76, 86, 102)
    val EDGE_MID = Color.rgb(58, 66, 80)
    val EDGE_LO = Color.rgb(27, 32, 41)
    val OUTLINE = Color.rgb(19, 23, 31)
    val SNOW = Color.rgb(224, 237, 246)
    val ICE = Color.rgb(158, 185, 204)
    val TEXT = Color.rgb(230, 235, 241)
    val TEXT_MUTED = Color.rgb(154, 164, 180)
    val TEXT_DIM = Color.rgb(116, 126, 143)
    val SHADOW = Color.rgb(12, 15, 21)
    val GREEN = Color.rgb(97, 145, 79)
    val GREEN_XP = Color.rgb(124, 200, 104)
    val GREEN_DARK = Color.rgb(57, 88, 47)
    val AQUA = Color.rgb(118, 199, 203)
    val AQUA_DARK = Color.rgb(42, 92, 98)
    val GOLD = Color.rgb(216, 188, 114)
    val AMBER = Color.rgb(206, 166, 96)
    val RED = Color.rgb(201, 107, 107)
    val RED_DARK_FILL = Color.rgb(110, 59, 56)
    val STONE_BTN = Color.rgb(74, 82, 98)
    val TOOLTIP_FILL = Color.rgb(28, 30, 42)
    val TOOLTIP_BORDER = Color.rgb(72, 78, 120)

    private var fontRegular: Typeface? = null
    private var fontBold: Typeface? = null
    private var fontBody: Typeface? = null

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

    /**
     * Readable proportional face for longer descriptions and logs. The pixel
     * Silkscreen face has no lowercase and is wide, so paragraphs use the
     * system sans-serif while headings, buttons and values stay pixelated.
     */
    fun bodyFont(ctx: Context): Typeface {
        fontBody?.let { return it }
        val created = try {
            Typeface.create("sans-serif", Typeface.NORMAL)
        } catch (_: Exception) {
            Typeface.DEFAULT
        }
        fontBody = created
        return created
    }

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    /** Subtle 1px offset shadow for the pixel face (kept soft so small text stays clean). */
    fun hardShadow(view: android.widget.TextView) {
        val d = view.resources.displayMetrics.density
        view.setShadowLayer(0f, 1f * d, 1f * d, Color.argb(135, 12, 15, 21))
    }

    /** Shrinks every pixel-font size slightly so dense screens stay readable, not shouty. */
    fun scaledSp(sizeSp: Float): Float =
        (kotlin.math.round(sizeSp * 0.88f * 2f) / 2f).coerceAtLeast(8f)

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
