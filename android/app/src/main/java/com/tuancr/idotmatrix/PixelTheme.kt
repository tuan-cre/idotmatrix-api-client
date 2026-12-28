package com.tuancr.idotmatrix

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface

/**
 * Light blue/white glass theme by default, with a dark purple glass variant.
 * Palette entries are vars so toggling the theme in Settings updates every
 * drawable and text view on the next rebuild without recreating the Activity.
 */
object PixelTheme {

    var isDark: Boolean = false
        private set

    // --- palette (light; overwritten by setDark(true)) ---
    var BG = Color.rgb(207, 228, 251)
    var PANEL = Color.argb(200, 255, 255, 255)
    var PANEL_DARK = Color.argb(175, 226, 238, 253)
    var SLOT = Color.argb(235, 238, 245, 255)
    var EDGE_HI = Color.argb(235, 255, 255, 255)
    var EDGE_MID = Color.argb(55, 100, 135, 190)
    var EDGE_LO = Color.argb(35, 100, 135, 190)
    var OUTLINE = Color.argb(48, 90, 125, 180)
    var SNOW = Color.WHITE
    var ICE = Color.rgb(201, 222, 247)
    var TEXT = Color.rgb(28, 42, 68)
    var TEXT_MUTED = Color.rgb(82, 101, 130)
    var TEXT_DIM = Color.rgb(130, 148, 174)
    var SHADOW = Color.rgb(30, 50, 80)
    var ACCENT = Color.rgb(45, 109, 211)
    var ACCENT_SOFT = Color.argb(190, 208, 227, 255)
    var SUCCESS = Color.rgb(36, 140, 116)
    var GREEN = ACCENT
    var GREEN_XP = Color.rgb(60, 128, 232)
    var GREEN_DARK = Color.rgb(43, 103, 204)
    var AQUA = Color.rgb(39, 125, 199)
    var AQUA_DARK = Color.rgb(35, 92, 175)
    var GOLD = ACCENT
    var AMBER = Color.rgb(190, 132, 48)
    var RED = Color.rgb(207, 68, 68)
    var RED_DARK_FILL = Color.rgb(207, 68, 68)
    var STONE_BTN = Color.argb(190, 255, 255, 255)
    /** Secondary/neutral actions — a soft light-blue fill, a step darker than
     *  the glass cards, paired with the blue hairline every button draws, so
     *  buttons read as buttons without turning the UI into color slop. */
    var BTN_SECONDARY = Color.argb(242, 199, 220, 248)
    var TOOLTIP_FILL = Color.argb(248, 255, 255, 255)
    var TOOLTIP_BORDER = Color.argb(60, 80, 120, 180)
    /** Empty part of sliders, switches and progress bars. */
    var TRACK = Color.rgb(203, 217, 236)

    fun setDark(enabled: Boolean) {
        isDark = enabled
        if (!enabled) {
            BG = Color.rgb(207, 228, 251)
            PANEL = Color.argb(200, 255, 255, 255)
            PANEL_DARK = Color.argb(175, 226, 238, 253)
            SLOT = Color.argb(235, 238, 245, 255)
            EDGE_HI = Color.argb(235, 255, 255, 255)
            EDGE_MID = Color.argb(55, 100, 135, 190)
            EDGE_LO = Color.argb(35, 100, 135, 190)
            OUTLINE = Color.argb(48, 90, 125, 180)
            SNOW = Color.WHITE
            ICE = Color.rgb(201, 222, 247)
            TEXT = Color.rgb(28, 42, 68)
            TEXT_MUTED = Color.rgb(82, 101, 130)
            TEXT_DIM = Color.rgb(130, 148, 174)
            SHADOW = Color.rgb(30, 50, 80)
            ACCENT = Color.rgb(45, 109, 211)
            ACCENT_SOFT = Color.argb(190, 208, 227, 255)
            SUCCESS = Color.rgb(36, 140, 116)
            GREEN = ACCENT
            GREEN_XP = Color.rgb(60, 128, 232)
            GREEN_DARK = Color.rgb(43, 103, 204)
            AQUA = Color.rgb(39, 125, 199)
            AQUA_DARK = Color.rgb(35, 92, 175)
            GOLD = ACCENT
            AMBER = Color.rgb(190, 132, 48)
            RED = Color.rgb(207, 68, 68)
            RED_DARK_FILL = Color.rgb(207, 68, 68)
            STONE_BTN = Color.argb(190, 255, 255, 255)
            BTN_SECONDARY = Color.argb(242, 199, 220, 248)
            TOOLTIP_FILL = Color.argb(248, 255, 255, 255)
            TOOLTIP_BORDER = Color.argb(60, 80, 120, 180)
            TRACK = Color.rgb(203, 217, 236)
        } else {
            // Neutral charcoal dark (no purple tint), same blue accent family.
            BG = Color.rgb(16, 17, 19)
            PANEL = Color.argb(230, 32, 33, 36)
            PANEL_DARK = Color.argb(225, 25, 26, 29)
            SLOT = Color.argb(235, 23, 24, 27)
            EDGE_HI = Color.argb(130, 210, 215, 225)
            EDGE_MID = Color.argb(50, 150, 165, 195)
            EDGE_LO = Color.argb(35, 140, 155, 185)
            OUTLINE = Color.argb(60, 155, 170, 200)
            SNOW = Color.rgb(215, 218, 224)
            ICE = Color.rgb(40, 42, 46)
            TEXT = Color.rgb(238, 240, 243)
            TEXT_MUTED = Color.rgb(158, 164, 174)
            TEXT_DIM = Color.rgb(112, 118, 128)
            SHADOW = Color.rgb(4, 5, 7)
            ACCENT = Color.rgb(96, 162, 248)
            ACCENT_SOFT = Color.argb(190, 42, 64, 102)
            SUCCESS = Color.rgb(72, 200, 152)
            GREEN = ACCENT
            GREEN_XP = Color.rgb(76, 140, 232)
            GREEN_DARK = Color.rgb(54, 112, 208)
            AQUA = Color.rgb(112, 182, 246)
            AQUA_DARK = Color.rgb(74, 132, 218)
            GOLD = ACCENT
            AMBER = Color.rgb(232, 174, 84)
            RED = Color.rgb(232, 88, 92)
            RED_DARK_FILL = Color.rgb(184, 60, 66)
            STONE_BTN = Color.argb(225, 46, 48, 52)
            BTN_SECONDARY = Color.argb(235, 52, 54, 58)
            TOOLTIP_FILL = Color.argb(250, 30, 31, 35)
            TOOLTIP_BORDER = Color.argb(80, 150, 160, 180)
            TRACK = Color.rgb(66, 69, 76)
        }
    }

    private var fontRegular: Typeface? = null
    private var fontBold: Typeface? = null
    private var fontBody: Typeface? = null

    fun font(ctx: Context, bold: Boolean = false): Typeface {
        val cached = if (bold) fontBold else fontRegular
        if (cached != null) return cached
        val created = try {
            Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        } catch (_: Exception) {
            if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        if (bold) fontBold = created else fontRegular = created
        return created
    }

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

    /** Clean modern UI: no drop shadow on text. */
    fun hardShadow(view: android.widget.TextView) {
        view.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
    }

    /** Sizes are authored directly in sp for the sans-serif theme. */
    fun scaledSp(sizeSp: Float): Float =
        (kotlin.math.round(sizeSp * 2f) / 2f).coerceAtLeast(10f)

    /** True for light glass/white fills (ignores alpha). */
    fun isLightFill(color: Int): Boolean {
        val lum = (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)) / 255f
        return lum > 0.62f
    }

    /** Text colour that contrasts with a button/panel fill (blue on light glass, white on accent). */
    fun textOnFill(fill: Int): Int = if (isLightFill(fill)) ACCENT else Color.WHITE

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
