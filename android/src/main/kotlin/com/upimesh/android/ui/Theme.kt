package com.upimesh.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// Same palette as the web demo, so the phone and the website feel like one product.
val Brand = Color(0xFF5546E8)
val Brand2 = Color(0xFF7C3AED)
val BrandSoft = Color(0xFFEEF0FF)
val Bg = Color(0xFFF4F6FB)
val Ink = Color(0xFF0F172A)
val Ink2 = Color(0xFF334155)
val Muted = Color(0xFF64748B)
val Line = Color(0xFFE8EBF3)
val Good = Color(0xFF15803D)
val GoodBg = Color(0xFFDCFCE7)
val Warn = Color(0xFFB45309)
val WarnBg = Color(0xFFFEF3C7)
val Bad = Color(0xFFB91C1C)
val BadBg = Color(0xFFFEE2E2)

val BrandGradient = Brush.linearGradient(listOf(Brand, Brand2))

private val colors = lightColorScheme(
    primary = Brand,
    onPrimary = Color.White,
    primaryContainer = BrandSoft,
    onPrimaryContainer = Brand,
    secondary = Good,
    background = Bg,
    onBackground = Ink,
    surface = Color.White,
    onSurface = Ink,
    surfaceVariant = Color(0xFFF1F5F9),
    onSurfaceVariant = Muted,
    outline = Line,
    outlineVariant = Line,
    error = Bad,
)

private val type = Typography(
    headlineMedium = TextStyle(fontWeight = FontWeight.Bold, fontSize = 26.sp, letterSpacing = (-0.4).sp),
    headlineSmall = TextStyle(fontWeight = FontWeight.Bold, fontSize = 22.sp, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontWeight = FontWeight.Bold, fontSize = 20.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 16.sp),
    bodyLarge = TextStyle(fontSize = 16.sp),
    bodyMedium = TextStyle(fontSize = 14.sp),
    bodySmall = TextStyle(fontSize = 12.5.sp, color = Muted),
    labelLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 12.sp, letterSpacing = 0.5.sp),
)

@Composable
fun UpiMeshTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, typography = type, content = content)
}

/** A stable colour per person, matching the web demo (alice is indigo, bob is sky blue…). */
fun colorFor(vpa: String): Color {
    val key = vpa.substringBefore('@')
    return when (key) {
        "alice" -> Color(0xFF6366F1)
        "bob" -> Color(0xFF0EA5E9)
        "carol" -> Color(0xFFEC4899)
        "dave" -> Color(0xFF10B981)
        "eve" -> Color(0xFFF59E0B)
        "frank" -> Color(0xFF8B5CF6)
        else -> Color.hsl(((key.hashCode() % 360) + 360f) % 360f, 0.62f, 0.52f)
    }
}
