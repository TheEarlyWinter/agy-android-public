package com.example.agyandroid.compose.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.example.agyandroid.compose.data.AppPrefs

// The four built-in palettes: minimal light, minimal dark, cream day, cream night,
// with the follow-the-system minimal pair as the default. A mode change takes
// effect the same frame — palettes are plain values, no transition.
@Immutable
data class Palette(
    val dark: Boolean = false,
    val canvas: Color,
    val surface: Color,
    val elevated: Color,
    val subtle: Color,
    val hairline: Color,
    val borderFloat: Color,
    val code: Color,
    val codeBlock: Color,
    val userBubble: Color,
    val text: Color,
    val secondary: Color,
    val muted: Color,
    val accent: Color,
    val accentFG: Color,
    val accentSoft: Color,
    val btnDisabled: Color,
    val btnDisabledFG: Color,
    val success: Color,
    val danger: Color,
    val warning: Color,
    val barPrimary: Color,
    val barSecondary: Color,
    val barTrack: Color,
    val shadowSoft: Color
)

fun paletteFor(mode: String, systemDark: Boolean): Palette = when (mode) {
    AppPrefs.MODE_MINIMAL_LIGHT -> minimalLight()
    AppPrefs.MODE_MINIMAL_DARK -> minimalDark()
    AppPrefs.MODE_CREAM_DAY -> creamDay()
    AppPrefs.MODE_CREAM_NIGHT -> creamNight()
    else -> if (systemDark) minimalDark() else minimalLight()
}

fun isDarkMode(mode: String, systemDark: Boolean): Boolean = when (mode) {
    AppPrefs.MODE_MINIMAL_LIGHT, AppPrefs.MODE_CREAM_DAY -> false
    AppPrefs.MODE_MINIMAL_DARK, AppPrefs.MODE_CREAM_NIGHT -> true
    else -> systemDark
}

private fun hex(value: Long): Color = Color(value)

private fun minimalLight(): Palette = Palette(
    canvas = hex(0xFFF4F4F6), surface = hex(0xFFFFFFFF), elevated = hex(0xFFFFFFFF),
    subtle = hex(0xFFF1F1F4), hairline = hex(0xFFE8E8E8),
    borderFloat = hex(0x0F111114),
    code = hex(0xFFEEEEEE), codeBlock = hex(0xFFF6F6F8), userBubble = hex(0xFFF1F1F4),
    text = hex(0xFF111114), secondary = hex(0xFF52525B), muted = hex(0xFF8E8E93),
    accent = hex(0xFF45474E), accentFG = hex(0xFFFFFFFF), accentSoft = hex(0x1745474E),
    btnDisabled = hex(0xFFE3E3E8), btnDisabledFG = hex(0xFFFFFFFF),
    success = hex(0xFF34C759), danger = hex(0xFFFF3B30), warning = hex(0xFFFF9500),
    barPrimary = hex(0xFF45474E), barSecondary = hex(0xFFB8B9C2), barTrack = hex(0xFFECECEF),
    shadowSoft = hex(0x0F000000)
)

private fun minimalDark(): Palette = Palette(
    dark = true,
    canvas = hex(0xFF0F0F12), surface = hex(0xFF141418), elevated = hex(0xFF1C1C22),
    subtle = hex(0xFF24242B), hairline = hex(0xFF27272F),
    borderFloat = hex(0x14FFFFFF),
    code = hex(0xFF27272F), codeBlock = hex(0xFF1C1C22), userBubble = hex(0xFF26262E),
    text = hex(0xFFF5F5F7), secondary = hex(0xFFB4B4BE), muted = hex(0xFF7C7C86),
    accent = hex(0xFFE5E5EA), accentFG = hex(0xFF111114), accentSoft = hex(0x1FE5E5EA),
    btnDisabled = hex(0xFF2C2C34), btnDisabledFG = hex(0xFF63636D),
    success = hex(0xFF30D158), danger = hex(0xFFFF453A), warning = hex(0xFFFF9F0A),
    barPrimary = hex(0xFFD4D4DC), barSecondary = hex(0xFF686875), barTrack = hex(0xFF26262E),
    shadowSoft = hex(0x5C000000)
)

private fun creamDay(): Palette = Palette(
    canvas = hex(0xFFFAF7F2), surface = hex(0xFFFFFFFF), elevated = hex(0xFFFFFFFF),
    subtle = hex(0xFFF1ECE4), hairline = hex(0xFFEBE5DC),
    borderFloat = hex(0x0F262133),
    code = hex(0xFFF2EDE6), codeBlock = hex(0xFFFAF7F2), userBubble = hex(0xFFEFEAFA),
    text = hex(0xFF262133), secondary = hex(0xFF5B536E), muted = hex(0xFF8A8296),
    accent = hex(0xFF7C69C4), accentFG = hex(0xFFFFFFFF), accentSoft = hex(0x1C7C69C4),
    btnDisabled = hex(0xFFE8E2D9), btnDisabledFG = hex(0xFFFFFFFF),
    success = hex(0xFF34C759), danger = hex(0xFFE5484D), warning = hex(0xFFE59500),
    barPrimary = hex(0xFF7C69C4), barSecondary = hex(0xFFC8BDEE), barTrack = hex(0xFFEFEAE2),
    shadowSoft = hex(0x0F302148)
)

private fun creamNight(): Palette = Palette(
    dark = true,
    canvas = hex(0xFF1C1829), surface = hex(0xFF1F1B2E), elevated = hex(0xFF28223A),
    subtle = hex(0xFF312B47), hairline = hex(0xFF352F4B),
    borderFloat = hex(0x14F4F0FA),
    code = hex(0xFF322C4A), codeBlock = hex(0xFF252036), userBubble = hex(0xFF362E52),
    text = hex(0xFFF4F0FA), secondary = hex(0xFFBEB5D4), muted = hex(0xFF938AA8),
    accent = hex(0xFFA795E8), accentFG = hex(0xFF1C1829), accentSoft = hex(0x29A795E8),
    btnDisabled = hex(0xFF383150), btnDisabledFG = hex(0xFF7D7496),
    success = hex(0xFF30D158), danger = hex(0xFFFF5C60), warning = hex(0xFFFFB340),
    barPrimary = hex(0xFFA795E8), barSecondary = hex(0xFF685A99), barTrack = hex(0xFF312B47),
    shadowSoft = hex(0x6B080610)
)

val LocalPalette = staticCompositionLocalOf<Palette> {
    minimalLight()
}
