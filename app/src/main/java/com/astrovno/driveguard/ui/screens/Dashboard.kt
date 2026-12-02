package com.astrovno.driveguard.ui.screens
import com.astrovno.driveguard.core.L10n

import android.location.Location
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import com.astrovno.driveguard.R
import com.astrovno.driveguard.domain.*
import com.astrovno.driveguard.ui.components.*
import com.astrovno.driveguard.ui.theme.*
import com.astrovno.driveguard.service.FloatingWindowIntent
import com.astrovno.driveguard.core.CameraAlertSound

private data class TruckSignState(val type: EventType, val value: Double?)

@Composable fun TripDashboardScreen(
    trip: TripDashboardUiState, settings: SettingsUiState, cameras: List<SpeedCameraUiModel>, restrictions: List<TruckRestrictionUiModel>,
    /** Total cameras in the database; [cameras] holds only the nearby ones. */
    cameraCount: Int? = null,
    onTrip: () -> Unit, onMap: () -> Unit, onSound: () -> Unit,
    onAddCamera: (Double, Double, CameraKind, Int?, Int?) -> Unit, onDeleteCamera: (Long) -> Unit,
    onConfirmCamera: (Long, Boolean) -> Unit, onGermanyMode: (Boolean) -> Unit,
    onTruckMode: (Boolean) -> Unit = {}, onLightTheme: (Boolean) -> Unit = {},
    overlayVisible: Boolean, onToggleOverlay: () -> Unit, onCameraApproach: (Boolean, Boolean) -> Unit,
    floatingAction: String?, onFloatingActionHandled: () -> Unit,
    onAddRestriction: (Double, Double, TruckRestrictionKind, Double) -> Unit, onDeleteRestriction: (Long) -> Unit,
    /** Colours of "straight ahead" cues, drawn by the app at the top screen edge ([TopEdgeGlow]). */
    onTopEdgeCues: (List<Color>) -> Unit = {},
    /** Distance (m) and posted limit of the camera shown on screen, for the floating window. */
    onCameraApproachDetails: (Float?, Int?, Int?) -> Unit = { _, _, _ -> },
    /** Connection lamp above the speedometer: lit while the DriveGuard server answers. */
    serverOnline: Boolean = false,
    /** Estimated road surface temperature for the bubble right of the speed; null hides it. */
    roadTemperature: com.astrovno.driveguard.data.RoadTemperature? = null,
    /** "Report a camera that does not exist" at (lat, lon); the callback receives the message to show. */
    onReportMissingCamera: (Double, Double, (String) -> Unit) -> Unit = { _, _, _ -> }
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val availableHeight = maxHeight
        val dashboardWidth = maxWidth
        val landscape = maxWidth > maxHeight * 1.2f
        val largeFont = LocalDensity.current.fontScale > 1.25f
        val compactLayout = availableHeight < 780.dp || largeFont
        val driving = trip.active
        val roadBackdropHeight = if(landscape) 150.dp else 200.dp
        val stripeProgressState = remember { mutableFloatStateOf(0f) }
        val sceneryActive = trip.active && (trip.demo || trip.quality.status == GpsStatus.AVAILABLE && !trip.quality.stale)
        var addCameraDialog by remember { mutableStateOf(false) }
        // GPS position frozen when "Add camera" is pressed: the camera is saved exactly there,
        // not where the car is when the dialog is confirmed.
        var cameraAddFix by remember { mutableStateOf<Fix?>(null) }
        var cameraListDialog by remember { mutableStateOf(false) }
        var cameraMessage by remember { mutableStateOf<String?>(null) }
        var truckAddChoiceDialog by remember { mutableStateOf(false) }
        var restrictionChoiceDialog by remember { mutableStateOf(false) }
        var restrictionDialog by remember { mutableStateOf<TruckRestrictionKind?>(null) }
        var restrictionListDialog by remember { mutableStateOf(false) }
        var otherCountryConfirm by remember { mutableStateOf(false) }
        var cameraCenter by remember { mutableStateOf<Offset?>(null) }
        LaunchedEffect(sceneryActive, settings.road, trip.demo) {
            if (!sceneryActive || !settings.road && !trip.demo) cameraCenter = null
        }
        var lastMovingBearing by remember { mutableFloatStateOf(Float.NaN) }
        LaunchedEffect(trip.startedAt) { lastMovingBearing = Float.NaN }
        LaunchedEffect(trip.location) {
            val fix = trip.location ?: return@LaunchedEffect
            val speedMps = trip.speedMps ?: fix.speedMps ?: 0f
            if (fix.bearing?.isFinite() == true && speedMps >= 1.5f) lastMovingBearing = fix.bearing
        }
        val cameraHeading = trip.location?.bearing?.takeIf { it.isFinite() }
            ?: lastMovingBearing.takeIf { it.isFinite() }
        val approach = remember(trip.location, cameras, cameraHeading, trip.active, trip.demo, trip.distanceMeters, trip.quality, settings.germanyMode, settings.events, settings.road) {
            if (trip.demo) {
                val remaining = 1000f - (trip.distanceMeters % 1150.0).toFloat()
                if (remaining in 0f..1000f) CameraApproachVisual(
                    SpeedCameraUiModel(TEST_CAMERA_ID, 0.0, 0.0, CameraKind.FIXED, null, 0L, null, 100), remaining
                ) else null
            } else if (!settings.road || !trip.active || settings.germanyMode || !settings.events || trip.quality.status != GpsStatus.AVAILABLE || trip.quality.stale || cameraHeading == null) null
            else nearestApproachingCamera(trip.location, cameras, cameraHeading)
        }
        val context = LocalContext.current
        // Decode the road-scene bitmaps in the background before the scenery is first shown.
        LaunchedEffect(Unit) { SceneryImages.preload(context.applicationContext) }
        LaunchedEffect(trip.demo, approach?.camera?.id, settings.sound) {
            if (trip.demo && approach != null && settings.sound) CameraAlertSound.play(context)
        }
        val cameraWithin100Meters = approach?.distanceMeters?.let { it > 20f && it <= 100f } == true
        LaunchedEffect(trip.demo, approach?.camera?.id, cameraWithin100Meters, settings.sound) {
            if (trip.demo && cameraWithin100Meters && settings.sound) CameraAlertSound.playAt100Meters(context)
        }
        val cameraWithin20Meters = approach?.distanceMeters?.let { it <= 20f } == true
        LaunchedEffect(trip.demo, approach?.camera?.id, cameraWithin20Meters, settings.sound) {
            if (trip.demo && cameraWithin20Meters && settings.sound) CameraAlertSound.playAtFlash(context)
        }
        val cameraInfoDistanceMeters = if (!trip.active) null else approach?.distanceMeters ?: trip.nearbyEvents
            .firstOrNull { it.type == EventType.CAMERA && AlertPolicy.allowed(it, settings) }
            ?.meters?.toFloat()
        val truckRestrictionEvent = trip.nearbyEvents.asSequence()
            .filter { it.type == EventType.BRIDGE_HEIGHT || it.type == EventType.WEIGHT_LIMIT }
            .filter { AlertPolicy.allowed(it, settings) && (it.meters ?: Double.MAX_VALUE) <= 60.0 }
            .minByOrNull { it.meters ?: Double.MAX_VALUE }
        val truckRestrictionSign = truckRestrictionEvent?.let { TruckSignState(it.type, it.restrictionValue) }
        val cameraFacesViewer = approach?.camera?.directionDegrees?.let { direction ->
            cameraHeading?.let { angularDifference(direction.toFloat(), it) <= 90f } ?: true
        } ?: true
        LaunchedEffect(approach?.camera?.id, cameraFacesViewer) { onCameraApproach(approach != null, cameraFacesViewer) }
        // Distance (in the same 50 m steps as shown) and limit for the floating window.
        val approachStep = approach?.distanceMeters?.let { kotlin.math.round(it / 50f) * 50f }
        val approachLimit = approach?.camera?.speedLimitKmh
        // Truck profile: a camera's separate truck limit is shown as an extra sign left of the car limit.
        val approachTruckLimit = approach?.camera?.truckSpeedLimitKmh?.takeIf { settings.truck }
        LaunchedEffect(approachStep, approachLimit, approachTruckLimit) { onCameraApproachDetails(approach?.distanceMeters, approachLimit, approachTruckLimit) }
        DisposableEffect(Unit) { onDispose { onCameraApproach(false, true); onCameraApproachDetails(null, null, null) } }
        val topModeControls: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.DirectionsCar, null, Modifier.size(20.dp), tint = if (!settings.truck) DG.Accent else DG.Secondary)
                        Switch(checked = settings.truck, onCheckedChange = onTruckMode,
                            modifier = Modifier.semantics { contentDescription = L10n.text(if (settings.truck) "Грузовой автомобиль" else "Легковой автомобиль") })
                        Icon(Icons.Outlined.LocalShipping, null, Modifier.size(20.dp), tint = if (settings.truck) DG.Accent else DG.Secondary)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (settings.germanyMode) GermanyFlag(Modifier.padding(end = 8.dp))
                        else Icon(Icons.Outlined.Public, L10n.text("Режим другой страны"), Modifier.padding(end = 8.dp).size(26.dp), tint = DG.Accent)
                        Switch(
                            checked = settings.germanyMode,
                            onCheckedChange = { enabled -> if (enabled) onGermanyMode(true) else otherCountryConfirm = true },
                            modifier = Modifier.semantics { contentDescription = L10n.text(if (settings.germanyMode) "Режим Германии включён" else "Режим другой страны включён") }
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.DarkMode, null, Modifier.size(20.dp), tint = if (!settings.lightTheme) DG.Accent else DG.Secondary)
                        Switch(checked = settings.lightTheme, onCheckedChange = onLightTheme,
                            modifier = Modifier.semantics { contentDescription = L10n.text(if (settings.lightTheme) "Светлая тема" else "Тёмная тема") })
                        Icon(Icons.Outlined.LightMode, null, Modifier.size(20.dp), tint = if (settings.lightTheme) DG.Accent else DG.Secondary)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.PictureInPictureAlt, L10n.text("Плавающее окно"), Modifier.padding(end = 8.dp).size(24.dp), tint = DG.Accent)
                        Switch(
                            checked = overlayVisible,
                            onCheckedChange = { onToggleOverlay() },
                            modifier = Modifier.semantics { contentDescription = L10n.text(if (overlayVisible) "Выключить плавающее окно" else "Включить плавающее окно") }
                        )
                    }
                }
            }
        }
        val speed: @Composable (Modifier) -> Unit = { modifier ->
            BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
                val speedScale = if (compactLayout) (maxHeight.value / 275f).coerceIn(.55f, 1f) else 1f
                if(sceneryActive && (settings.road || trip.demo)) RoadBackdrop(
                    modifier = (if (landscape) Modifier.fillMaxWidth() else Modifier.requiredWidth(dashboardWidth)).height(roadBackdropHeight).align(Alignment.BottomCenter),
                    moving = driving && (trip.speedMps ?: 0f) * 3.6f > 2f,
                    speedKmh = (trip.speedMps ?: 0f) * 3.6f,
                    reduceMotion = settings.reduceMotion && !trip.demo,
                    cameraId = approach?.camera?.id,
                    cameraDistanceMeters = approach?.distanceMeters,
                    cameraFacesViewer = cameraFacesViewer,
                    stripeProgressState = stripeProgressState,
                    onCameraCenter = { cameraCenter = it }
                )
                // In portrait the camera window sits above the speedometer, between the mode
                // switches (drawn at the screen level below); landscape keeps it in the speed area.
                if (landscape) cameraInfoDistanceMeters?.let { distance ->
                    CameraApproachBadge(distance, settings.unit, cameraFacesViewer, Modifier.align(Alignment.TopStart).padding(top = 2.dp), compact = true)
                }
                Column(
                    modifier = if (driving) Modifier.align(Alignment.TopCenter).padding(top = if(compactLayout) (32f * speedScale).dp else 54.dp) else Modifier,
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(if (driving) 5.dp else 12.dp)
                ) {
                    ServerLamp(serverOnline)
                    Box(Modifier.fillMaxWidth()) {
                        // While the bubble is shown, equal space is kept on both sides so the speed stays
                        // centred and three-digit speeds never run under the bubble.
                        val bubbleSpace = if (roadTemperature != null) RoadTemperatureBubbleWidth + 4.dp else 0.dp
                        SpeedDisplay(trip.speedMps, settings.unit, Modifier.fillMaxWidth().padding(horizontal = bubbleSpace), danger = settings.speedThresholdKmh > 0 && (trip.speedMps ?: 0f) * 3.6f > settings.speedThresholdKmh, driving = driving, maxFontSp = if(compactLayout) 88f * speedScale / LocalDensity.current.fontScale else null, digitScale = 1.12f)
                        roadTemperature?.let {
                            RoadTemperatureBubble(it, fahrenheit = settings.unit == SpeedUnit.MPH, modifier = Modifier.align(Alignment.CenterEnd))
                        }
                    }
                    val shownLimit = approach?.camera?.speedLimitKmh ?: trip.limitKmh
                    val signSize = if(compactLayout) (72f * speedScale).dp else if(driving) 104.dp else 78.dp
                    SpeedAndTruckSigns(
                        limitKmh = shownLimit,
                        truckLimitKmh = approachTruckLimit,
                        restriction = truckRestrictionSign,
                        unit = settings.unit,
                        size = signSize,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
        fun requestCameraAdd() {
            val fix = trip.location
            when {
                fix == null || trip.quality.status != GpsStatus.AVAILABLE || trip.quality.stale -> cameraMessage = L10n.text("Ожидается точное GPS-положение. Камеру можно добавить, когда GPS подключится.")
                trip.speedMps == null -> cameraMessage = L10n.text("Подождите точного GPS-измерения скорости и добавляйте камеру только после полной остановки.")
                trip.speedMps * 3.6f > 3f && settings.germanyMode -> cameraMessage = L10n.text("Остановитесь в безопасном месте, чтобы добавить камеру в режиме Германии.")
                !TrackingRules.reliable(fix, android.os.SystemClock.elapsedRealtimeNanos()) -> cameraMessage = L10n.text("GPS-положение устарело или недостаточно точно.")
                else -> { cameraAddFix = fix; addCameraDialog = true }
            }
        }
        fun requestRestrictionAdd(kind: TruckRestrictionKind) {
            truckAddChoiceDialog = false
            restrictionChoiceDialog = false
            if (restrictionGpsReady(trip)) restrictionDialog = kind
            else cameraMessage = L10n.text("Нужен точный GPS-сигнал. Остановитесь в безопасном месте и дождитесь свежего GPS-положения.")
        }
        LaunchedEffect(floatingAction, settings.initialized) {
            val action = floatingAction ?: return@LaunchedEffect
            if (!settings.initialized) return@LaunchedEffect
            when (action) {
                FloatingWindowIntent.ADD_CAMERA -> { cameraAddFix = trip.location?.takeIf { trip.quality.status == GpsStatus.AVAILABLE && !trip.quality.stale && TrackingRules.reliable(it, android.os.SystemClock.elapsedRealtimeNanos()) }; addCameraDialog = true }
                FloatingWindowIntent.ADD_RESTRICTION -> if (settings.truck) restrictionChoiceDialog = true else cameraMessage = L10n.text("Добавление ограничения доступно в профиле грузового автомобиля.")
            }
            onFloatingActionHandled()
        }
        val controls: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (compactLayout) 6.dp else if(driving) 14.dp else 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Button(
                    onClick = { if (settings.truck) truckAddChoiceDialog = true else requestCameraAdd() },
                    modifier = Modifier.fillMaxWidth().height(if(compactLayout) 60.dp else 72.dp),
                    shape = MaterialTheme.shapes.large,
                    colors = ButtonDefaults.buttonColors(containerColor = DG.Danger, contentColor = Color.White)
                ) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Icon(if (settings.truck) Icons.Outlined.Add else Icons.Filled.PhotoCamera, null, Modifier.align(Alignment.CenterStart).size(30.dp))
                        Text(L10n.text(if(settings.truck) "Добавить" else "ДОБАВИТЬ КАМЕРУ"), style = MaterialTheme.typography.titleLarge, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, maxLines = 1)
                    }
                }
                OutlinedButton(onClick = {
                    if (trip.active && (trip.speedMps == null || trip.quality.stale || settings.germanyMode && trip.speedMps * 3.6f > 3f)) {
                        cameraMessage = L10n.text("Остановитесь в безопасном месте, чтобы просматривать и подтверждать базу камер.")
                    } else cameraListDialog = true
                }, modifier = Modifier.fillMaxWidth().heightIn(min = if(compactLayout) 48.dp else if(driving) 64.dp else 48.dp)) {
                    Icon(Icons.Outlined.Storage, null, Modifier.size(if(driving) 30.dp else 24.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(L10n.text("База камер · {0}", cameraCount ?: cameras.size), fontSize = if(driving) 19.sp else MaterialTheme.typography.labelLarge.fontSize)
                }
                trip.event?.takeIf {
                    AlertPolicy.allowed(it, settings) &&
                        it.type != EventType.CAMERA &&
                        it.type != EventType.BRIDGE_HEIGHT &&
                        it.type != EventType.WEIGHT_LIMIT
                }?.let { RoadEventCard(it) }
                if(!trip.active) Text(L10n.text("Готовы к поездке"), style = MaterialTheme.typography.titleMedium, color = DG.Secondary)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    CircularActionButton(Icons.Outlined.Map, L10n.text("Открыть карту"), onMap, size = if(compactLayout) 60.dp else if(driving) 72.dp else 56.dp, iconSize = if(compactLayout) 28.dp else if(driving) 34.dp else 26.dp)
                    TripControlButton(trip.active, onTrip, size = if(compactLayout) 80.dp else if(driving) 96.dp else 80.dp)
                    CircularActionButton(if(settings.sound) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff, if(settings.sound) L10n.text("Выключить звук") else L10n.text("Включить звук"), onSound, size = if(compactLayout) 60.dp else if(driving) 72.dp else 56.dp, iconSize = if(compactLayout) 28.dp else if(driving) 34.dp else 26.dp)
                }
                TripSummaryBar(trip)
            }
        }
        if(landscape) Row(Modifier.fillMaxSize().padding(20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            val speedModifier = Modifier.weight(1f)
            val controlsModifier = Modifier.weight(1f)
            Column(speedModifier, horizontalAlignment = Alignment.CenterHorizontally) { topModeControls(); speed(Modifier.fillMaxWidth().weight(1f)) }
            Column(controlsModifier) { controls() }
        } else Column(Modifier.fillMaxSize().padding(horizontal = 20.dp).padding(bottom = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if(trip.demo) Text(L10n.text("ДЕМОРЕЖИМ · не дорожные данные"), color = DG.Accent, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = if(compactLayout) 2.dp else 8.dp))
            topModeControls()
            speed(Modifier.fillMaxWidth().weight(1f))
            if (sceneryActive && (settings.road || trip.demo)) RoadStripeExit({ stripeProgressState.floatValue }, roadBackdropHeight, Modifier.fillMaxWidth().height(if(compactLayout) 12.dp else 16.dp))
            else Spacer(Modifier.height(if(compactLayout) 8.dp else if(driving) 12.dp else 20.dp))
            controls()
        }
        if (!landscape) AnimatedVisibility(
            visible = cameraInfoDistanceMeters != null,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(300)),
            modifier = Modifier.align(Alignment.TopCenter)
                .padding(top = if (trip.demo) (if (compactLayout) 22.dp else 34.dp) else 4.dp)
        ) {
            // Keep the last distance while fading out instead of collapsing to nothing.
            var lastDistance by remember { mutableFloatStateOf(0f) }
            cameraInfoDistanceMeters?.let { lastDistance = it }
            CameraApproachBadge(lastDistance, settings.unit, cameraFacesViewer, compact = compactLayout)
        }
        if (trip.active) CameraApproachOverlay(
            moving = trip.active && (trip.speedMps ?: 0f) * 3.6f > 2f,
            camera = approach?.camera,
            distanceMeters = approach?.distanceMeters,
            cameraCenter = cameraCenter.takeIf { settings.road || trip.demo }
        )
        if (trip.active) FeatheredDirectionArrows(
            fix = trip.location,
            heading = cameraHeading,
            camera = approach?.camera,
            truckRestriction = truckRestrictionEvent.takeIf { settings.road && !trip.demo },
            // The demo camera has no real position; it is always straight ahead.
            demoCameraAhead = trip.demo && approach != null,
            enabled = trip.demo || settings.events && trip.quality.status == GpsStatus.AVAILABLE && !trip.quality.stale,
            onTopCues = onTopEdgeCues
        )
        if (addCameraDialog) {
            val frozenHeading = cameraAddFix?.bearing?.takeIf { it.isFinite() }
            CameraAddDialog(
                currentBearing = frozenHeading,
                unit = settings.unit,
                onDismiss = { addCameraDialog = false; cameraAddFix = null },
                onReportMissing = {
                    val fix = cameraAddFix ?: trip.location
                    if (fix == null || trip.quality.status != GpsStatus.AVAILABLE || trip.quality.stale || !TrackingRules.reliable(fix, android.os.SystemClock.elapsedRealtimeNanos()))
                        cameraMessage = L10n.text("Ожидается точное GPS-положение. Сообщить о камере можно, когда GPS подключится.")
                    else { addCameraDialog = false; cameraAddFix = null; onReportMissingCamera(fix.latitude, fix.longitude) { cameraMessage = it } }
                },
                onSave = { type, direction, speedLimit ->
                    // The position frozen when the button was pressed; checked for freshness at that moment.
                    val frozen = cameraAddFix
                    val fix = frozen ?: trip.location
                    when {
                        fix == null || frozen == null && (trip.quality.status != GpsStatus.AVAILABLE || trip.quality.stale || !TrackingRules.reliable(fix, android.os.SystemClock.elapsedRealtimeNanos())) -> cameraMessage = L10n.text("Ожидается точное GPS-положение. Камеру можно сохранить, когда GPS подключится.")
                        trip.speedMps == null -> cameraMessage = L10n.text("Подождите точного GPS-измерения скорости и добавляйте камеру только после полной остановки.")
                        trip.speedMps * 3.6f > 3f && settings.germanyMode -> cameraMessage = L10n.text("Остановитесь в безопасном месте, чтобы добавить камеру в режиме Германии.")
                        else -> { onAddCamera(fix.latitude, fix.longitude, type, cameraDirectionDegrees(direction, fix.bearing?.takeIf { it.isFinite() }), speedLimit); addCameraDialog = false; cameraAddFix = null }
                    }
                }
            )
        }
        if (truckAddChoiceDialog) TruckAddChoiceDialog(
            restrictionCount = restrictions.size,
            onCamera = { truckAddChoiceDialog = false; requestCameraAdd() },
            onHeight = { requestRestrictionAdd(TruckRestrictionKind.BRIDGE_HEIGHT) },
            onWeight = { requestRestrictionAdd(TruckRestrictionKind.WEIGHT_LIMIT) },
            onManage = { truckAddChoiceDialog = false; restrictionListDialog = true },
            onDismiss = { truckAddChoiceDialog = false }
        )
        if (restrictionChoiceDialog) TruckRestrictionChoiceDialog(
            onHeight = { restrictionChoiceDialog = false; restrictionDialog = TruckRestrictionKind.BRIDGE_HEIGHT },
            onWeight = { restrictionChoiceDialog = false; restrictionDialog = TruckRestrictionKind.WEIGHT_LIMIT },
            onDismiss = { restrictionChoiceDialog = false }
        )
        if (cameraListDialog) CameraListDialog(cameras, cameraCount ?: cameras.size, onDeleteCamera, onConfirmCamera, { cameraListDialog = false })
        restrictionDialog?.let { kind ->
            TruckRestrictionAddDialog(kind, onDismiss = { restrictionDialog = null }, onSave = { value ->
                val fix = trip.location
                if (fix == null || !restrictionGpsReady(trip)) cameraMessage = L10n.text("Нужен точный GPS-сигнал. Остановитесь в безопасном месте и дождитесь свежего GPS-положения.")
                else { onAddRestriction(fix.latitude, fix.longitude, kind, value); restrictionDialog = null }
            })
        }
        if (restrictionListDialog) TruckRestrictionListDialog(restrictions, onDeleteRestriction) { restrictionListDialog = false }
        trip.cameraPromptId?.let { cameraId ->
            cameras.firstOrNull { it.id == cameraId && it.type == CameraKind.FIXED && it.underReview }?.let { camera ->
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text(L10n.text("Камера на проверке"), fontSize = 24.sp) },
                    text = { Text(L10n.text("{0} · направление: {1}. Эта камера ещё установлена? Ответ увидят другие водители: после пяти «есть» камера закрепится, после трёх «нет» исчезнет.", cameraDistance(trip, camera), directionLabel(camera.directionDegrees)), fontSize = 18.sp) },
                    confirmButton = { TextButton(onClick = { onConfirmCamera(camera.id, true) }, modifier = Modifier.heightIn(min = 60.dp)) { Text(L10n.text("Есть"), fontSize = 18.sp) } },
                    dismissButton = { TextButton(onClick = { onConfirmCamera(camera.id, false) }, modifier = Modifier.heightIn(min = 60.dp)) { Text(L10n.text("Камеры нет"), color = DG.Danger, fontSize = 18.sp) } }
                )
            }
            cameras.firstOrNull { it.id == cameraId && it.type == CameraKind.MOBILE }?.let { camera ->
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text(L10n.text("Мобильная камера рядом"), fontSize = 24.sp) },
                    text = { Text(L10n.text("{0} · направление: {1}. Камера сейчас на месте? Если да, запись останется ещё на 6 часов; если нет — будет удалена.", cameraDistance(trip, camera), directionLabel(camera.directionDegrees)), fontSize = 18.sp) },
                    confirmButton = { TextButton(onClick = { onConfirmCamera(camera.id, true) }, modifier = Modifier.heightIn(min = 60.dp)) { Text(L10n.text("Есть сейчас"), fontSize = 18.sp) } },
                    dismissButton = { TextButton(onClick = { onConfirmCamera(camera.id, false) }, modifier = Modifier.heightIn(min = 60.dp)) { Text(L10n.text("Нет · удалить"), color = DG.Danger, fontSize = 18.sp) } }
                )
            }
        }
        cameraMessage?.let { message -> AlertDialog(
            onDismissRequest = { cameraMessage = null }, title = { Text(L10n.text("Добавление точки")) },
            text = { Text(message) }, confirmButton = { TextButton(onClick = { cameraMessage = null }) { Text(L10n.text("Понятно")) } }
        ) }
        if (otherCountryConfirm) AlertDialog(
            onDismissRequest = { otherCountryConfirm = false },
            title = { Text(L10n.text("Включить функции камер?")) },
            text = { Text(L10n.text("Это отключит режим Германии и включит добавление и предупреждения о камерах. Приложение не проверяет ваше местоположение или местные законы. В Германии водителю запрещено использовать такие предупреждения (§23 Abs.1c StVO). Включайте только там, где они разрешены.")) },
            confirmButton = { TextButton(onClick = { onGermanyMode(false); otherCountryConfirm = false }) { Text(L10n.text("Я нахожусь в другой стране")) } },
            dismissButton = { TextButton(onClick = { otherCountryConfirm = false }) { Text(L10n.text("Отмена")) } }
        )
    }
}

private data class CameraApproachVisual(val camera: SpeedCameraUiModel, val distanceMeters: Float)

@Composable private fun SpeedAndTruckSigns(
    limitKmh: Int?,
    /** Separate truck limit of the camera ahead; slides in to the left of the car limit. */
    truckLimitKmh: Int?,
    restriction: TruckSignState?,
    unit: SpeedUnit,
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier
) {
    Box(modifier.height(size), contentAlignment = Alignment.Center) {
        SpeedLimitSign(limitKmh, size = size, unit = unit)
        // Keep the last value while sliding out instead of collapsing to an empty sign.
        var lastTruckLimit by remember { mutableStateOf(truckLimitKmh) }
        truckLimitKmh?.let { lastTruckLimit = it }
        AnimatedVisibility(
            visible = truckLimitKmh != null,
            enter = slideInHorizontally(initialOffsetX = { -it }) + fadeIn(tween(360)),
            exit = slideOutHorizontally(targetOffsetX = { -it }) + fadeOut(tween(240)),
            modifier = Modifier.align(Alignment.Center).offset(x = -size * .92f)
        ) {
            TruckSpeedLimitCard(lastTruckLimit, size = size, unit = unit)
        }
        AnimatedVisibility(
            visible = restriction != null,
            enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(tween(360)),
            exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut(tween(240)),
            modifier = Modifier.align(Alignment.Center).offset(x = size * .92f)
        ) {
            restriction?.let { TruckRestrictionSign(it.type, it.value, size = size) }
        }
    }
}

private enum class EdgeArrowSide { UP, RIGHT, DOWN, LEFT }
private data class EdgeArrowCue(val side: EdgeArrowSide, val color: Color)

@Composable private fun FeatheredDirectionArrows(
    fix: Fix?,
    heading: Float?,
    camera: SpeedCameraUiModel?,
    truckRestriction: RoadEventUiModel?,
    demoCameraAhead: Boolean = false,
    enabled: Boolean,
    onTopCues: (List<Color>) -> Unit
) {
    val allCues = remember(fix, heading, camera?.id, truckRestriction?.id, enabled, demoCameraAhead) {
        if (!enabled) emptyList()
        else if (demoCameraAhead) listOf(EdgeArrowCue(EdgeArrowSide.UP, CAMERA_CUE_GREEN))
        else if (fix == null || heading?.isFinite() != true) emptyList()
        else buildList {
            camera?.let {
                directionCue(fix, heading, it.latitude, it.longitude, CAMERA_CUE_GREEN)?.let(::add)
            }
            truckRestriction?.let { event ->
                val latitude = event.latitude
                val longitude = event.longitude
                if (latitude != null && longitude != null) {
                    directionCue(fix, heading, latitude, longitude, DG.Danger)?.let(::add)
                }
            }
        }
    }
    // "Ahead" cues are drawn by the app at the very top of the screen, behind the header
    // (see TopEdgeGlow); only side/behind cues are drawn inside the dashboard.
    val topColors = remember(allCues) { allCues.filter { it.side == EdgeArrowSide.UP }.map { it.color } }
    val latestOnTopCues by rememberUpdatedState(onTopCues)
    LaunchedEffect(topColors) { latestOnTopCues(topColors) }
    DisposableEffect(Unit) { onDispose { latestOnTopCues(emptyList()) } }
    val cues = remember(allCues) { allCues.filter { it.side != EdgeArrowSide.UP } }
    AnimatedVisibility(
        visible = cues.isNotEmpty(),
        enter = fadeIn(tween(220)),
        exit = fadeOut(tween(220)),
        modifier = Modifier.fillMaxSize()
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val groups = cues.groupBy { it.side }
            groups.forEach { (side, sideCues) ->
                sideCues.forEachIndexed { index, cue ->
                    val spread = if (sideCues.size < 2) 0f else if (index == 0) -.24f else .24f
                    val crossOffset = when (side) {
                        EdgeArrowSide.UP, EdgeArrowSide.DOWN -> size.width * spread
                        EdgeArrowSide.LEFT, EdgeArrowSide.RIGHT -> size.height * spread
                    }
                    drawFeatheredEdgeArrow(side, cue.color, crossOffset)
                }
            }
        }
    }
}

private fun directionCue(fix: Fix, heading: Float, latitude: Double, longitude: Double, color: Color): EdgeArrowCue? {
    val bearings = FloatArray(2)
    Location.distanceBetween(fix.latitude, fix.longitude, latitude, longitude, bearings)
    val relative = ((bearings[1] - heading + 540f) % 360f) - 180f
    val side = when {
        relative in -45f..45f -> EdgeArrowSide.UP
        relative in 45f..135f -> EdgeArrowSide.RIGHT
        relative >= 135f || relative <= -135f -> EdgeArrowSide.DOWN
        else -> EdgeArrowSide.LEFT
    }
    return EdgeArrowCue(side, color)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawFeatheredEdgeArrow(
    side: EdgeArrowSide,
    color: Color,
    crossOffset: Float
) {
    val width = size.width
    val height = size.height
    // A wide glowing triangle hugging the screen edge, its apex pointing towards the target.
    val path = android.graphics.Path()
    when (side) {
        EdgeArrowSide.UP, EdgeArrowSide.DOWN -> {
            val cx = width * .5f + crossOffset
            val edgeY = if (side == EdgeArrowSide.UP) height * .004f else height * .996f
            val depth = height * .085f
            val baseY = if (side == EdgeArrowSide.UP) edgeY + depth else edgeY - depth
            val half = width * .46f
            path.moveTo(cx, edgeY)
            path.lineTo(cx + half, baseY)
            path.lineTo(cx - half, baseY)
            path.close()
        }
        EdgeArrowSide.LEFT, EdgeArrowSide.RIGHT -> {
            val cy = height * .5f + crossOffset
            val edgeX = if (side == EdgeArrowSide.LEFT) width * .006f else width * .994f
            val depth = width * .14f
            val baseX = if (side == EdgeArrowSide.LEFT) edgeX + depth else edgeX - depth
            val half = height * .2f
            path.moveTo(edgeX, cy)
            path.lineTo(baseX, cy + half)
            path.lineTo(baseX, cy - half)
            path.close()
        }
    }
    drawGlowPath(path, color, size.minDimension * .05f)
}

/** Outer soft glow, then a brighter, slightly blurred core. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGlowPath(path: android.graphics.Path, color: Color, glow: Float) {
    val nativeCanvas = drawContext.canvas.nativeCanvas
    listOf(glow to .55f, glow * .3f to .5f).forEach { (blurRadius, alpha) ->
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color.copy(alpha = alpha).toArgb()
            style = android.graphics.Paint.Style.FILL
            maskFilter = android.graphics.BlurMaskFilter(blurRadius, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
        nativeCanvas.drawPath(path, paint)
    }
}

/**
 * "Camera ahead" cue: a glowing triangle across the header bar at the very top of the screen,
 * apex pointing up, so it does not cover the mode switches or the camera window.
 * Fills [modifier]'s bounds (the header area); the apex sits [top] below its upper edge
 * (i.e. just under the status bar) and the base on its bottom edge.
 */
@Composable fun TopEdgeGlow(colors: List<Color>, top: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier) {
    var lastColors by remember { mutableStateOf(colors) }
    if (colors.isNotEmpty()) lastColors = colors
    AnimatedVisibility(visible = colors.isNotEmpty(), enter = fadeIn(tween(220)), exit = fadeOut(tween(220)), modifier = modifier) {
        Canvas(Modifier.fillMaxSize()) {
            val apexY = top.toPx()
            val baseY = size.height
            lastColors.forEachIndexed { index, color ->
                val spread = if (lastColors.size < 2) 0f else if (index == 0) -.24f else .24f
                val cx = size.width * (.5f + spread)
                val half = size.width * .46f
                val path = android.graphics.Path().apply {
                    moveTo(cx, apexY)
                    lineTo(cx + half, baseY)
                    lineTo(cx - half, baseY)
                    close()
                }
                drawGlowPath(path, color, size.minDimension * .12f)
            }
        }
    }
}

private val CAMERA_CUE_GREEN = Color(0xFF2BD978)

private const val TEST_CAMERA_ID = Long.MIN_VALUE + 47L

private fun nearestApproachingCamera(fix: Fix?, cameras: List<SpeedCameraUiModel>, heading: Float): CameraApproachVisual? {
    if (fix == null || !heading.isFinite() || fix.accuracy > 50f) return null
    val here = Location("driveguard").apply { latitude = fix.latitude; longitude = fix.longitude }
    return cameras.mapNotNull { camera ->
        val target = Location("driveguard").apply { latitude = camera.latitude; longitude = camera.longitude }
        val distance = here.distanceTo(target)
        if (!distance.isFinite() || distance > 1000f) return@mapNotNull null
        if (camera.directionDegrees != null) {
            val difference = angularDifference(camera.directionDegrees.toFloat(), heading)
            val facesThisDirection = difference <= 65f
            val facesOppositeDirection = difference >= 115f
            if (!facesThisDirection && !facesOppositeDirection) return@mapNotNull null
        }
        val bearing = (here.bearingTo(target) + 360f) % 360f
        val relative = ((bearing - heading + 540f) % 360f) - 180f
        if (distance > 20f && kotlin.math.abs(relative) > 105f) return@mapNotNull null
        CameraApproachVisual(camera, distance)
    }.minByOrNull { it.distanceMeters }
}

/** Camera alert window: camera picture with the distance in large red digits. */
@Composable private fun CameraApproachBadge(
    distanceMeters: Float,
    unit: SpeedUnit,
    facesViewer: Boolean,
    modifier: Modifier = Modifier,
    compact: Boolean = false
) {
    val text = Format.cameraDistance(distanceMeters.toDouble(), unit)
    Surface(
        modifier = modifier
            .width(if (compact) 112.dp else 136.dp)
            .semantics { contentDescription = L10n.text("Камера через {0}", text) },
        color = DG.Surface.copy(alpha = .94f),
        contentColor = DG.Text,
        shape = RoundedCornerShape(18.dp),
        border = androidx.compose.foundation.BorderStroke(1.5.dp, DG.Danger.copy(alpha = .55f)),
        shadowElevation = 6.dp
    ) {
        Column(Modifier.padding(vertical = 6.dp, horizontal = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Image(
                painter = sceneryPainter(if (facesViewer) R.drawable.speed_camera_head_front_lidar_v1 else R.drawable.speed_camera_head_rear_lidar_v1),
                contentDescription = null,
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                modifier = Modifier.size(if (compact) 52.dp else 68.dp)
            )
            Text(
                text,
                color = DG.Danger,
                fontSize = if (compact) 26.sp else 34.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}

private fun angularDifference(first: Float, second: Float): Float {
    val difference = ((first - second + 540f) % 360f) - 180f
    return kotlin.math.abs(difference)
}

private fun restrictionGpsReady(trip: TripDashboardUiState): Boolean {
    val fix = trip.location ?: return false
    return trip.quality.status == GpsStatus.AVAILABLE && !trip.quality.stale &&
        trip.speedMps != null && trip.speedMps * 3.6f <= 3f &&
        TrackingRules.reliable(fix, android.os.SystemClock.elapsedRealtimeNanos())
}

@Composable private fun TruckRestrictionChoiceDialog(onHeight: () -> Unit, onWeight: () -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            Modifier.fillMaxWidth(.96f).fillMaxHeight(.72f),
            shape = MaterialTheme.shapes.extraLarge,
            color = DG.Background,
            tonalElevation = 8.dp
        ) {
            Column(Modifier.fillMaxSize().padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(L10n.text("Добавить ограничение"), Modifier.weight(1f), fontSize = 25.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                    IconButton(onClick = onDismiss, modifier = Modifier.size(56.dp)) {
                        Icon(Icons.Outlined.Close, L10n.text("Закрыть"), tint = DG.Text, modifier = Modifier.size(30.dp))
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    LargeAddTile(
                        title = L10n.text("Ограничение высоты"), description = L10n.text("Высота моста · метры"),
                        icon = { Icon(Icons.Outlined.Height, null, Modifier.size(48.dp)) },
                        onClick = onHeight, modifier = Modifier.weight(1f).aspectRatio(1f)
                    )
                    LargeAddTile(
                        title = L10n.text("Ограничение массы"), description = L10n.text("Допустимый вес · тонны"),
                        icon = { Icon(Icons.Outlined.Scale, null, Modifier.size(48.dp)) },
                        onClick = onWeight, modifier = Modifier.weight(1f).aspectRatio(1f)
                    )
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text(L10n.text("Отмена"), fontSize = 18.sp) }
            }
        }
    }
}

@Composable private fun TruckAddChoiceDialog(
    restrictionCount: Int, onCamera: () -> Unit, onHeight: () -> Unit, onWeight: () -> Unit,
    onManage: () -> Unit, onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            Modifier.fillMaxWidth(.96f).fillMaxHeight(.94f),
            shape = MaterialTheme.shapes.extraLarge,
            color = DG.Background,
            tonalElevation = 8.dp
        ) {
            Column(Modifier.fillMaxSize().padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(L10n.text("Что добавить?"), fontSize = 25.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                        Text(L10n.text("Выберите тип точки для грузового автомобиля"), color = DG.Secondary, fontSize = 15.sp)
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(56.dp)) {
                        Icon(Icons.Outlined.Close, L10n.text("Закрыть"), tint = DG.Text, modifier = Modifier.size(30.dp))
                    }
                }
                Spacer(Modifier.height(14.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        LargeAddTile(
                            title = L10n.text("Добавить камеру"), description = L10n.text("Тип и направление"),
                            icon = { Icon(Icons.Filled.PhotoCamera, null, Modifier.size(48.dp)) },
                            onClick = onCamera, modifier = Modifier.weight(1f).aspectRatio(1f)
                        )
                        LargeAddTile(
                            title = L10n.text("Ограничение высоты"), description = L10n.text("Высота моста · метры"),
                            icon = { Icon(Icons.Outlined.Height, null, Modifier.size(48.dp)) },
                            onClick = onHeight, modifier = Modifier.weight(1f).aspectRatio(1f)
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        LargeAddTile(
                            title = L10n.text("Ограничение массы"), description = L10n.text("Допустимый вес · тонны"),
                            icon = { Icon(Icons.Outlined.Scale, null, Modifier.size(48.dp)) },
                            onClick = onWeight, modifier = Modifier.weight(1f).aspectRatio(1f)
                        )
                        LargeAddTile(
                            title = L10n.text("База ограничений"), description = L10n.text("Сохранено: {0}", restrictionCount),
                            icon = { Icon(Icons.Outlined.Storage, null, Modifier.size(48.dp)) },
                            onClick = onManage, modifier = Modifier.weight(1f).aspectRatio(1f)
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text(L10n.text("Закрыть"), fontSize = 18.sp)
                }
            }
        }
    }
}

@Composable private fun LargeAddTile(
    title: String, description: String, icon: @Composable () -> Unit, onClick: () -> Unit, modifier: Modifier = Modifier,
    selected: Boolean = false
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        colors = ButtonDefaults.buttonColors(containerColor = if (selected) DG.Accent else DG.Surface, contentColor = if (selected) DG.Background else DG.Text),
        contentPadding = PaddingValues(12.dp)
    ) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            icon()
            Text(title, fontSize = 17.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Text(description, fontSize = 13.sp, color = DG.Secondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

@Composable private fun TruckRestrictionAddDialog(kind: TruckRestrictionKind, onDismiss: () -> Unit, onSave: (Double) -> Unit) {
    var value by remember(kind) { mutableStateOf("") }
    val parsed = value.trim().replace(',', '.').toDoubleOrNull()
    val maxValue = if (kind == TruckRestrictionKind.BRIDGE_HEIGHT) 10.0 else 100.0
    val unit = if (kind == TruckRestrictionKind.BRIDGE_HEIGHT) "м" else "т"
    val valid = parsed != null && parsed.isFinite() && parsed > 0.0 && parsed <= maxValue
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(L10n.text(if (kind == TruckRestrictionKind.BRIDGE_HEIGHT) "Высота моста" else "Ограничение массы"), fontSize = 23.sp) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(L10n.text("Значение в {0}. Точка будет сохранена по текущему GPS и предупреждения будут работать на грузовом профиле в радиусе 2 км.", unit))
            OutlinedTextField(value = value, onValueChange = { value = it.filter { ch -> ch.isDigit() || ch == ',' || ch == '.' } },
                modifier = Modifier.fillMaxWidth(), label = { Text(L10n.text(if (kind == TruckRestrictionKind.BRIDGE_HEIGHT) "Высота, м (до 10)" else "Масса, т (до 100)")) },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), trailingIcon = { Text(unit, modifier = Modifier.padding(end = 12.dp), color = DG.Secondary) })
            if (value.isNotBlank() && !valid) Text(L10n.text("Введите значение больше 0 и не более {0} {1}.", maxValue, unit), color = DG.Danger)
        } },
        confirmButton = { TextButton(enabled = valid, onClick = { parsed?.let(onSave) }, modifier = Modifier.heightIn(min = 56.dp)) { Text(L10n.text("Сохранить"), fontSize = 17.sp) } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 56.dp)) { Text(L10n.text("Отмена"), fontSize = 17.sp) } })
}

@Composable private fun TruckRestrictionListDialog(items: List<TruckRestrictionUiModel>, delete: (Long) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(L10n.text("Ограничения грузовика · {0}", items.size)) },
        text = { if (items.isEmpty()) Text(L10n.text("Точек пока нет. Добавьте мост или ограничение массы со свежим GPS."))
            else Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items.forEach { item -> Panel(Modifier.fillMaxWidth()) { Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val isHeight = item.type == TruckRestrictionKind.BRIDGE_HEIGHT
                        Text(L10n.text(if (isHeight) "Высота моста · {0} м" else "Ограничение массы · {0} т", String.format(L10n.locale, "%.1f", item.value)), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                        Text(String.format(L10n.locale, "%.5f, %.5f", item.latitude, item.longitude), color = DG.Secondary, style = MaterialTheme.typography.bodySmall)
                    }
                    IconButton(onClick = { delete(item.id) }) { Icon(Icons.Outlined.DeleteOutline, L10n.text("Удалить"), tint = DG.Danger) }
                } } }
            } }, confirmButton = { TextButton(onClick = onDismiss) { Text(L10n.text("Закрыть")) } })
}

@Composable private fun GermanyFlag(modifier: Modifier = Modifier) {
    Column(modifier.size(width = 26.dp, height = 18.dp).clip(MaterialTheme.shapes.small)) {
        Box(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF111111)))
        Box(Modifier.weight(1f).fillMaxWidth().background(Color(0xFFDD0000)))
        Box(Modifier.weight(1f).fillMaxWidth().background(Color(0xFFFFCE00)))
    }
}

private enum class CameraDirectionChoice { BOTH, SAME, OPPOSITE }

private fun cameraDirectionDegrees(choice: CameraDirectionChoice, bearing: Float?): Int? {
    if (choice == CameraDirectionChoice.BOTH) return null
    val heading = bearing?.takeIf { it.isFinite() }?.let { ((it % 360f) + 360f) % 360f } ?: return null
    val direction = if (choice == CameraDirectionChoice.OPPOSITE) heading + 180f else heading
    return (direction.toInt() % 360)
}

private fun cameraDirectionChoiceLabel(choice: CameraDirectionChoice) = L10n.text(when (choice) {
    CameraDirectionChoice.BOTH -> "В обе стороны"
    CameraDirectionChoice.SAME -> "Попутно"
    CameraDirectionChoice.OPPOSITE -> "Встречно"
})

@Composable private fun CameraAddDialog(currentBearing: Float?, unit: SpeedUnit, onDismiss: () -> Unit, onReportMissing: () -> Unit, onSave: (CameraKind, CameraDirectionChoice, Int?) -> Unit) {
    // Mobile is the default: most cameras drivers mark on the road are temporary.
    var type by remember { mutableStateOf(CameraKind.MOBILE) }
    val directions = CameraDirectionChoice.entries
    var selectedDirection by remember { mutableStateOf(CameraDirectionChoice.BOTH) }
    var selectedSpeedLimit by remember { mutableStateOf<Int?>(null) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            Modifier.fillMaxWidth(.96f).fillMaxHeight(.94f),
            shape = MaterialTheme.shapes.extraLarge,
            color = DG.Background,
            tonalElevation = 8.dp
        ) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(L10n.text("Добавить камеру"), fontSize = 26.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                        Text(L10n.text("Выберите тип и направление контроля"), color = DG.Secondary, fontSize = 15.sp)
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(56.dp)) {
                        Icon(Icons.Outlined.Close, L10n.text("Закрыть"), tint = DG.Text, modifier = Modifier.size(30.dp))
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(L10n.text("ТИП КАМЕРЫ"), Modifier.fillMaxWidth(), color = DG.Accent, fontSize = 14.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    LargeCameraKindOption(
                        title = L10n.text("Стационарная"), description = L10n.text("Остаётся в базе"), selected = type == CameraKind.FIXED,
                        onClick = { type = CameraKind.FIXED }, modifier = Modifier.weight(1f).aspectRatio(1f)
                    )
                    LargeCameraKindOption(
                        title = L10n.text("Мобильная"), description = L10n.text("Хранится 6 часов"), selected = type == CameraKind.MOBILE,
                        onClick = { type = CameraKind.MOBILE }, modifier = Modifier.weight(1f).aspectRatio(1f)
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text(L10n.text("НАПРАВЛЕНИЕ КАМЕРЫ"), Modifier.fillMaxWidth(), color = DG.Accent, fontSize = 14.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    directions.forEach { direction ->
                        LargeDirectionOption(
                            direction = direction,
                            selected = selectedDirection == direction,
                            enabled = direction == CameraDirectionChoice.BOTH || currentBearing?.isFinite() == true,
                            onClick = { selectedDirection = direction },
                            modifier = Modifier.weight(1f).aspectRatio(1f)
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    L10n.text(if (currentBearing?.isFinite() == true) "Попутно и встречно определяются по GPS-курсу. Точка сохранится в текущем месте." else "GPS-курс пока неизвестен: доступен выбор обоих направлений."),
                    Modifier.fillMaxWidth(), color = DG.Secondary, fontSize = 14.sp
                )
                Spacer(Modifier.height(14.dp))
                Text(L10n.text("ОГРАНИЧЕНИЕ НА КАМЕРЕ"), Modifier.fillMaxWidth(), color = DG.Accent, fontSize = 14.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                Text(L10n.text("Выберите знак скорости или оставьте пустым, если значение неизвестно."), Modifier.fillMaxWidth(), color = DG.Secondary, fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf(30, 40, 50, 60, 70, 80, 90, 100, 110, 120, 130).forEach { limit ->
                        CameraSpeedLimitOption(limit, unit, selectedSpeedLimit == limit) { selectedSpeedLimit = limit }
                    }
                }
                TextButton(onClick = { selectedSpeedLimit = null }, modifier = Modifier.align(Alignment.Start).heightIn(min = 44.dp)) {
                    Text(L10n.text(if (selectedSpeedLimit == null) "✓ Значение не указано" else "Не знаю ограничение"), color = if (selectedSpeedLimit == null) DG.Accent else DG.Secondary)
                }
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f).heightIn(min = 58.dp)) { Text(L10n.text("Отмена"), fontSize = 18.sp) }
                    Button(onClick = { onSave(type, selectedDirection, selectedSpeedLimit) }, modifier = Modifier.weight(1f).heightIn(min = 58.dp)) { Text(L10n.text("Сохранить"), fontSize = 18.sp) }
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = onReportMissing, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Icon(Icons.Outlined.Close, null, tint = DG.Danger, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(L10n.text("Сообщить о несуществующей камере"), fontSize = 17.sp, color = DG.Danger)
                }
                Text(L10n.text("Ближайшая камера в радиусе 100 м от вас будет скрыта и отправлена на проверку другим водителям."), Modifier.fillMaxWidth().padding(top = 6.dp), color = DG.Secondary, fontSize = 14.sp)
            }
        }
    }
}

@Composable internal fun CameraSpeedLimitOption(limitKmh: Int, unit: SpeedUnit, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(64.dp).clip(androidx.compose.foundation.shape.CircleShape)
            .border(if (selected) 3.dp else 1.dp, if (selected) DG.Accent else DG.Outline, androidx.compose.foundation.shape.CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        SpeedLimitSign(limitKmh, size = 52.dp, unit = unit)
    }
}

@Composable private fun LargeCameraKindOption(
    title: String, description: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier
) {
    LargeAddTile(
        title = title,
        description = description,
        icon = {
            Icon(Icons.Filled.PhotoCamera, null, Modifier.size(42.dp))
            Icon(if (selected) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null, Modifier.size(26.dp), tint = if (selected) DG.Background else DG.Secondary)
        },
        onClick = onClick,
        modifier = modifier,
        selected = selected,
    )
}

@Composable private fun LargeDirectionOption(
    direction: CameraDirectionChoice, selected: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier
) {
    val icon = when (direction) {
        CameraDirectionChoice.BOTH -> Icons.Outlined.SwapHoriz
        CameraDirectionChoice.SAME -> Icons.Outlined.East
        CameraDirectionChoice.OPPOSITE -> Icons.Outlined.West
    }
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) DG.Accent else DG.Surface,
            contentColor = if (selected) DG.Background else DG.Text,
            disabledContainerColor = DG.Surface.copy(alpha = .45f),
            disabledContentColor = DG.Secondary.copy(alpha = .55f)
        ),
        contentPadding = PaddingValues(8.dp)
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(36.dp))
            Text(cameraDirectionChoiceLabel(direction), fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, textAlign = androidx.compose.ui.text.style.TextAlign.Center, lineHeight = 18.sp)
        }
    }
}

@Composable private fun CameraListDialog(cameras: List<SpeedCameraUiModel>, total: Int, delete: (Long) -> Unit, confirm: (Long, Boolean) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(L10n.text("База камер · {0}", total)) },
        text = {
            if (cameras.isEmpty()) Text(L10n.text(if (total > 0) "Рядом с вами камер нет. Все камеры базы видны на карте." else "Камер пока нет. Добавьте запись с текущего GPS-положения."))
            else Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(L10n.text("Рядом с вами (до 5 км): {0}", cameras.size), color = DG.Secondary)
                cameras.forEach { camera ->
                    Panel(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(L10n.text(if (camera.type == CameraKind.FIXED) "Стационарная" else "Мобильная"), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                                Text(L10n.text("Направление: {0}", directionLabel(camera.directionDegrees)), color = DG.Secondary)
                                camera.speedLimitKmh?.let { Text(L10n.text("Ограничение: {0} км/ч", it), color = DG.Accent) }
                                Text(String.format(L10n.locale, "%.5f, %.5f", camera.latitude, camera.longitude), color = DG.Secondary, style = MaterialTheme.typography.bodySmall)
                                camera.expiresAt?.let { Text(L10n.text("До: {0}", java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT, L10n.locale).format(java.util.Date(it))), color = DG.Secondary, style = MaterialTheme.typography.bodySmall) }
                                if (camera.type == CameraKind.MOBILE) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = { confirm(camera.id, true) }) { Text(L10n.text("Есть сейчас")) }
                                    TextButton(onClick = { confirm(camera.id, false) }) { Text(L10n.text("Нет · удалить"), color = DG.Danger) }
                                }
                            }
                            IconButton(onClick = { delete(camera.id) }) { Icon(Icons.Outlined.DeleteOutline, L10n.text("Удалить"), tint = DG.Danger) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(L10n.text("Закрыть")) } }
    )
}

private fun directionLabel(degrees: Int?): String = L10n.text(when (degrees) {
    null -> "В оба направления"
    0 -> "Север"
    45 -> "Северо-восток"
    90 -> "Восток"
    135 -> "Юго-восток"
    180 -> "Юг"
    225 -> "Юго-запад"
    270 -> "Запад"
    else -> "Северо-запад"
})

private fun cameraDistance(trip: TripDashboardUiState, camera: SpeedCameraUiModel): String {
    val current = trip.location ?: return L10n.text("Расстояние неизвестно")
    val meters = FloatArray(1)
    android.location.Location.distanceBetween(current.latitude, current.longitude, camera.latitude, camera.longitude, meters)
    return Format.distance(meters[0].toDouble())
}
@Preview(widthDp = 393, heightDp = 800, showBackground = true)
@Composable fun DashboardPreview() { DriveGuardTheme { TripDashboardScreen(
    trip = FakeRepository.trip, settings = SettingsUiState(), cameras = emptyList(), restrictions = emptyList(),
    onTrip = {}, onMap = {}, onSound = {}, onAddCamera = { _, _, _, _, _ -> }, onDeleteCamera = {},
    onConfirmCamera = { _, _ -> }, onGermanyMode = {}, overlayVisible = false, onToggleOverlay = {},
    onCameraApproach = { _, _ -> }, floatingAction = null, onFloatingActionHandled = {},
    onAddRestriction = { _, _, _, _ -> }, onDeleteRestriction = {}
) } }



/** Small lamp above the speedometer: green while the DriveGuard server is reachable, dim when offline. */
@Composable private fun ServerLamp(online: Boolean) {
    Box(
        Modifier.size(10.dp).clip(androidx.compose.foundation.shape.CircleShape)
            .background(if (online) Color(0xFF34C759) else DG.Outline.copy(alpha = .5f))
            .semantics { contentDescription = L10n.text(if (online) "Сервер на связи" else "Офлайн-режим") }
    )
}
private val RoadTemperatureBubbleWidth = 58.dp

/**
 * Small bubble right of the speed: estimated road surface temperature (Open-Meteo model value for
 * the ~10 km area, not a road sensor). Blue with a snowflake when ice is possible. Tap for details
 * and the data source.
 */
@Composable private fun RoadTemperatureBubble(value: com.astrovno.driveguard.data.RoadTemperature, fahrenheit: Boolean, modifier: Modifier = Modifier) {
    val protocol = com.astrovno.driveguard.data.RoadTemperatureProtocol
    val ice = value.surfaceC <= protocol.ICE_RISK_C
    val iceColor = Color(0xFF4FC3F7)
    val label = protocol.label(value.surfaceC, fahrenheit)
    var details by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier.width(RoadTemperatureBubbleWidth).clip(shape)
            .background(if (ice) iceColor.copy(alpha = .16f) else DG.Surface.copy(alpha = .92f))
            .border(1.5.dp, if (ice) iceColor else DG.Outline, shape)
            .clickable { details = true }
            .padding(vertical = 6.dp)
            .semantics { contentDescription = L10n.text("Температура дороги, оценка: {0}", label) },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (ice) Icon(Icons.Outlined.AcUnit, null, tint = iceColor, modifier = Modifier.size(11.dp).padding(end = 1.dp))
            Text(L10n.text("дорога"), color = DG.Secondary, fontSize = 10.sp, maxLines = 1)
        }
        Text(label, color = if (ice) iceColor else DG.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
    }
    if (details) AlertDialog(
        onDismissRequest = { details = false },
        confirmButton = { TextButton(onClick = { details = false }) { Text(L10n.text("Понятно")) } },
        title = { Text(L10n.text("Температура дороги ≈ {0}", label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                value.airC?.let { Text(L10n.text("Воздух: {0}", protocol.label(it, fahrenheit))) }
                Text(L10n.text("Это оценка погодной модели для района около 10 км (температура поверхности земли), а не датчик в асфальте. Мосты и тень бывают холоднее, асфальт на солнце — теплее."))
                if (ice) Text(L10n.text("Возможен гололёд."), color = iceColor, fontWeight = FontWeight.Bold)
                Text(L10n.text("Данные: Open-Meteo.com (CC BY 4.0)"), color = DG.Secondary, fontSize = 12.sp)
            }
        }
    )
}
/** Speed limit for trucks: the usual round sign with a small truck badge above it. */
@Composable private fun TruckSpeedLimitCard(limitKmh: Int?, size: androidx.compose.ui.unit.Dp, unit: SpeedUnit) {
    Box(Modifier.size(size).semantics { contentDescription = L10n.text("Ограничение для грузовиков: {0}", limitKmh ?: "—") }, contentAlignment = Alignment.Center) {
        SpeedLimitSign(limitKmh, size = size * .86f, unit = unit, modifier = Modifier.align(Alignment.BottomCenter))
        Box(
            Modifier.align(Alignment.TopCenter).size(size * .34f).clip(androidx.compose.foundation.shape.CircleShape)
                .background(Color.White).border(2.dp, Color.Black, androidx.compose.foundation.shape.CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Outlined.LocalShipping, null, tint = Color.Black, modifier = Modifier.size(size * .22f))
        }
    }
}