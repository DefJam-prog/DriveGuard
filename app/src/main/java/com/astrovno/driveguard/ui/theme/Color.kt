package com.astrovno.driveguard.ui.theme
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
object DG {
    var lightTheme by mutableStateOf(false)
    val Background get() = if (lightTheme) Color(0xFFF1F6F8) else Color(0xFF080F16)
    val Surface get() = if (lightTheme) Color(0xFFFFFFFF) else Color(0xFF152632)
    val Elevated get() = if (lightTheme) Color(0xFFE6F0F3) else Color(0xFF1B303C)
    val Accent get() = if (lightTheme) Color(0xFF007F8C) else Color(0xFF00DCE8)
    val Text get() = if (lightTheme) Color(0xFF102C37) else Color(0xFFF7FAFC)
    val Secondary get() = if (lightTheme) Color(0xFF526D79) else Color(0xFF94A6B5)
    val Outline get() = if (lightTheme) Color(0xFFC1D3DB) else Color(0xFF29404B)
    val Danger = Color(0xFFFF4242)
    val Success get() = if (lightTheme) Color(0xFF008C4D) else Color(0xFF28D978)
    val Disabled get() = if (lightTheme) Color(0xFF8FA6B1) else Color(0xFF607580)
}
