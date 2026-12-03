package com.rubidiumclient.ui.theme

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.rubidiumclient.R

// ── JetBrains Mono ─────────────────────────────────────────────────────────
// Static weights extracted from JetBrains_Mono.zip into res/font (the variable
// font is not used, so no experimental font-variation API is needed and every
// API level from minSdk 26 up renders it the same way).
// The font is licensed under the SIL Open Font License 1.1 — the licence text
// ships with the app in assets/fonts/JetBrainsMono-OFL.txt.
val JetBrainsMono = FontFamily(
    Font(R.font.jetbrains_mono_regular,   FontWeight.Normal),
    Font(R.font.jetbrains_mono_medium,    FontWeight.Medium),
    Font(R.font.jetbrains_mono_semibold,  FontWeight.SemiBold),
    Font(R.font.jetbrains_mono_bold,      FontWeight.Bold),
    Font(R.font.jetbrains_mono_extrabold, FontWeight.ExtraBold)
)

// ── Pastel yellow palette (light) ──────────────────────────────────────────
// Values only — every val name is unchanged, so all call sites in
// DashboardActivity and OverlayService keep working untouched.
//
// Semantic contract (unchanged from the previous themes):
//   Background / Surface        = large fills
//   OnBackground / OnSurface    = text drawn on top of those fills
//   Outline*                    = hairlines and borders
//
// Because the fills are light now, every "text on a fill" colour is dark, and
// the accent family is split by role:
//   RubidiumAccent       = yellow fill (buttons, active tracks, selected chips)
//   RubidiumAccentLight  = accent-coloured TEXT/ICON on a light fill (a dark
//                          goldenrod — a light yellow would be unreadable)
//   RubidiumAccentDark   = soft yellow fill for selected rows / header glow
val RubidiumBackground     = Color(0xFFFFFBEB) // cream
val RubidiumSurface        = Color(0xFFFFF3C4) // pastel yellow card
val RubidiumSurfaceVar     = Color(0xFFFFE9A3) // selected / hover fill
val RubidiumSurfaceRaised  = Color(0xFFFFDF85) // raised fill

val RubidiumAccent         = Color(0xFFF7D154) // warm pastel yellow fill
val RubidiumAccentLight    = Color(0xFF8A6A00) // dark goldenrod — accent text/icons
val RubidiumAccentDark     = Color(0xFFFFE08A) // soft yellow — selected row fill

val RubidiumOnBackground   = Color(0xFF3D3415) // primary text
val RubidiumOnSurface      = Color(0xFF5A4D22) // secondary text
val RubidiumOnSurfaceDim   = Color(0xFF7A6A36) // labels / hints

val RubidiumOutline        = Color(0xFFE2CC7E) // hairline
val RubidiumOutlineStrong  = Color(0xFFC8AC4E) // card / field border

val RubidiumError          = Color(0xFFB83A3A) // red, readable on cream
val RubidiumSuccess        = Color(0xFF2F7D32) // green, readable on cream
val RubidiumWarning        = Color(0xFF9A5B00) // amber, readable on cream

val RubidiumConnectIdle    = Color(0xFFE9D9A0) // idle Connect button fill

// Alt gezinme çubuğu için açık ten rengi
val RubidiumSkinTone       = Color(0xFFFFF1D6)

// Aktif/açık modül kartları için pastel sarı tonlar
val RubidiumModuleActive       = Color(0xFFFFE27A) // enabled card fill
val RubidiumModuleActiveBorder = Color(0xFFD9B53C) // enabled card border
val RubidiumModuleExpanded     = Color(0xFFFFF0B0) // expanded card fill
val RubidiumModuleActiveText   = Color(0xFF3D3415) // text on an enabled card

val RubidiumPurple      = RubidiumAccent
val RubidiumPurpleLight = RubidiumAccentLight
val RubidiumPurpleDark  = RubidiumAccentDark

private val Scheme = lightColorScheme(
    primary            = RubidiumAccent,
    // The primary fill is a light yellow, so text on it must be dark.
    onPrimary          = RubidiumOnBackground,
    primaryContainer   = RubidiumAccentDark,
    onPrimaryContainer = RubidiumOnBackground,
    secondary          = RubidiumAccentLight,
    onSecondary        = RubidiumBackground,
    background         = RubidiumBackground,
    onBackground       = RubidiumOnBackground,
    surface            = RubidiumSurface,
    onSurface          = RubidiumOnSurface,
    surfaceVariant     = RubidiumSurfaceVar,
    onSurfaceVariant   = RubidiumOnSurfaceDim,
    outline            = RubidiumOutline,
    outlineVariant     = RubidiumOutline,
    error              = RubidiumError,
    onError            = RubidiumBackground
)

private fun TextStyle.jetBrains() = copy(fontFamily = JetBrainsMono)

/**
 * Material 3 type scale with JetBrains Mono applied to every style, so
 * Material components (buttons, text fields, dialogs, …) render in the font
 * without each call site having to ask for it.
 */
private val AppTypography: Typography = Typography().let { t ->
    Typography(
        displayLarge   = t.displayLarge.jetBrains(),
        displayMedium  = t.displayMedium.jetBrains(),
        displaySmall   = t.displaySmall.jetBrains(),
        headlineLarge  = t.headlineLarge.jetBrains(),
        headlineMedium = t.headlineMedium.jetBrains(),
        headlineSmall  = t.headlineSmall.jetBrains(),
        titleLarge     = t.titleLarge.jetBrains(),
        titleMedium    = t.titleMedium.jetBrains(),
        titleSmall     = t.titleSmall.jetBrains(),
        bodyLarge      = t.bodyLarge.jetBrains(),
        bodyMedium     = t.bodyMedium.jetBrains(),
        bodySmall      = t.bodySmall.jetBrains(),
        labelLarge     = t.labelLarge.jetBrains(),
        labelMedium    = t.labelMedium.jetBrains(),
        labelSmall     = t.labelSmall.jetBrains()
    )
}

@Composable
fun RubidiumClientTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, typography = AppTypography) {
        // Covers plain Text(...) calls too: they read LocalTextStyle, which is
        // only guaranteed to carry the font family if it is provided here.
        CompositionLocalProvider(LocalTextStyle provides AppTypography.bodyLarge) {
            content()
        }
    }
}
