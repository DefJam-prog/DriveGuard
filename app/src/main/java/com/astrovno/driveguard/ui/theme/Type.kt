package com.astrovno.driveguard.ui.theme
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
private fun type(size: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
    fontFamily = FontFamily.SansSerif, fontWeight = weight, fontSize = size.sp,
    fontFeatureSettings = "tnum", letterSpacing = 0.sp
)
val Typography = Typography(
    displayLarge = type(128, FontWeight.Bold), displayMedium = type(72, FontWeight.Bold),
    displaySmall = type(44, FontWeight.Bold), titleLarge = type(22, FontWeight.SemiBold),
    titleMedium = type(18, FontWeight.SemiBold), headlineSmall = type(26, FontWeight.SemiBold),
    bodyLarge = type(16), bodyMedium = type(14), bodySmall = type(12)
)
object Spacing {
    val Screen = 20.dp; val Small = 8.dp; val Normal = 12.dp; val Section = 20.dp
    val Card = 16.dp; val Radius = 20.dp; val Touch = 48.dp
}
