package com.citius.telemetry

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontWeight
import com.citius.R

@Immutable
data class TelemetryColors(
    val faster: Color, val slower: Color, val personalBest: Color, val sessionBest: Color,
    val brake: Color, val reference: Color, val heatLow: Color, val heatMid: Color, val heatHigh: Color,
    val casing: Color,
)

private val DarkColors = TelemetryColors(
    Color(0xFF38BDF8), Color(0xFFFB923C), Color(0xFF2DD4BF), Color(0xFFFACC15),
    Color(0xFFFF7A00), Color(0xFF94A3B8), Color(0xFF1E3A8A), Color(0xFF06B6D4),
    Color(0xFFFACC15), Color(0xFF252E3A),
)
private val LightColors = TelemetryColors(
    Color(0xFF0284C7), Color(0xFFEA580C), Color(0xFF0D9488), Color(0xFFCA8A04),
    Color(0xFFEA580C), Color(0xFF64748B), Color(0xFF1E3A8A), Color(0xFF0891B2),
    Color(0xFFEAB308), Color(0xFF475569),
)
val LocalTelemetryColors = staticCompositionLocalOf { DarkColors }
val NumericStyle = TextStyle(fontFamily=FontFamily.Monospace, fontFeatureSettings="tnum")
internal val BrandFontFamily = FontFamily(Font(R.font.barlow_extra_bold, FontWeight.ExtraBold))

@Composable
fun CitiusTelemetryTheme(dark: Boolean, content: @Composable () -> Unit) {
    val colors = if (dark) darkColorScheme(
        primary=DarkColors.faster, onPrimary=Color(0xFF082F49),
        background=Color(0xFF0E1116), surface=Color(0xFF161B22),
        surfaceVariant=Color(0xFF1F2630), onBackground=Color(0xFFF1F5F9),
        onSurface=Color(0xFFF1F5F9), onSurfaceVariant=Color(0xFF94A3B8),
        outline=Color(0xFF2B3440), error=DarkColors.slower,
        secondary=DarkColors.personalBest, tertiary=DarkColors.sessionBest,
    ) else lightColorScheme(
        primary=LightColors.faster, onPrimary=Color.White,
        background=Color(0xFFF8FAFC), surface=Color.White,
        surfaceVariant=Color(0xFFF1F5F9), onBackground=Color(0xFF0F172A),
        onSurface=Color(0xFF0F172A), onSurfaceVariant=Color(0xFF475569),
        outline=Color(0xFFCBD5E1), error=LightColors.slower,
        secondary=LightColors.personalBest, tertiary=LightColors.sessionBest,
    )
    CompositionLocalProvider(LocalTelemetryColors provides if (dark) DarkColors else LightColors) {
        MaterialTheme(colorScheme=colors) {
            CompositionLocalProvider(LocalContentColor provides colors.onSurface,content=content)
        }
    }
}

fun speedColor(speed: Float, colors: TelemetryColors): Color {
    val t = ((speed-44f)/87f).coerceIn(0f,1f)
    return if (t < .5f) lerp(colors.heatLow,colors.heatMid,t*2)
    else lerp(colors.heatMid,colors.heatHigh,(t-.5f)*2)
}

/** Keep token colors for borders/traces; darken light-theme small text for contrast. */
@Composable
fun readableTelemetryInk(color: Color): Color {
    val scheme=MaterialTheme.colorScheme
    val backgrounds=listOf(scheme.surface,scheme.surfaceVariant,
        color.copy(alpha=.15f).compositeOver(scheme.surface))
    fun contrast(a:Color,b:Color):Float {
        val x=a.luminance();val y=b.luminance()
        return (maxOf(x,y)+.05f)/(minOf(x,y)+.05f)
    }
    for (step in 0..20) {
        val candidate=lerp(color,scheme.onSurface,step/20f)
        if(backgrounds.all { contrast(candidate,it)>=4.5f })return candidate
    }
    return scheme.onSurface
}
