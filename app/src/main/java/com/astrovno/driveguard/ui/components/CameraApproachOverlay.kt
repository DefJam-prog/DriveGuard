package com.astrovno.driveguard.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.zIndex
import com.astrovno.driveguard.domain.SpeedCameraUiModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max

/** Presentation-only roadside animation. Camera data is selected and legally gated by the caller. */
@Composable
fun CameraApproachOverlay(
    moving: Boolean,
    camera: SpeedCameraUiModel?,
    distanceMeters: Float?,
    cameraCenter: Offset?,
    modifier: Modifier = Modifier
) {
    val flash = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    var flashedCameraId by remember { mutableStateOf<Long?>(null) }
    var lastCameraCenter by remember { mutableStateOf<Offset?>(null) }
    SideEffect { if (cameraCenter != null) lastCameraCenter = cameraCenter }
    val closeEnough = distanceMeters != null && distanceMeters <= 20f
    val clearAgain = distanceMeters == null || distanceMeters >= 60f
    LaunchedEffect(camera?.id, closeEnough, clearAgain, moving) {
        if (clearAgain) flashedCameraId = null
        if (moving && closeEnough && camera != null && flashedCameraId != camera.id) {
            flashedCameraId = camera.id
            scope.launch {
                repeat(2) { pulseIndex ->
                    flash.snapTo(0.96f)
                    delay(90)
                    flash.animateTo(0f, tween(durationMillis = 300, easing = LinearEasing))
                    if (pulseIndex == 0) delay(110)
                }
            }
        }
    }

    val pulse = flash.value
    Canvas(modifier.fillMaxSize().zIndex(5f)) {
        if (pulse > 0f) {
            val radius = max(size.width, size.height) * 1.05f
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFFFF3038).copy(alpha = pulse * .88f), Color(0xFFFF3038).copy(alpha = pulse * .32f), Color.Transparent),
                    center = cameraCenter ?: lastCameraCenter ?: Offset(size.width / 2f, size.height / 2f),
                    radius = radius
                )
            )
        }
    }
}
