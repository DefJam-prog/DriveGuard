package com.astrovno.driveguard.ui.components
import com.astrovno.driveguard.core.L10n

import androidx.compose.foundation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.tooling.preview.Preview
import com.astrovno.driveguard.domain.*
import com.astrovno.driveguard.ui.theme.*
import com.astrovno.driveguard.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.clip(RoundedCornerShape(20.dp)).background(DG.Surface).border(1.dp, DG.Outline, RoundedCornerShape(20.dp)).padding(16.dp), content = content)
}
@Composable fun DriveGuardScaffold(top: @Composable () -> Unit, bottom: @Composable () -> Unit = {}, content: @Composable (PaddingValues) -> Unit) {
    Scaffold(containerColor = DG.Background, topBar = top, bottomBar = bottom, contentWindowInsets = WindowInsets.safeDrawing, content = content)
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun DriveGuardTopBar(title: String = "DriveGuard", back: Boolean = false, onMenu: () -> Unit, onSettings: (() -> Unit)? = null, containerColor: Color = DG.Background) {
    CenterAlignedTopAppBar(title = { Row(verticalAlignment = Alignment.CenterVertically) {
        if(title == "DriveGuard") { Icon(androidx.compose.ui.res.painterResource(com.astrovno.driveguard.R.drawable.ic_notification), null, tint = DG.Accent, modifier = Modifier.size(28.dp)); Spacer(Modifier.width(8.dp)) }
        Text(title, style = MaterialTheme.typography.titleLarge)
    } }, navigationIcon = { IconButton(onClick = onMenu) { Icon(if(back) Icons.AutoMirrored.Outlined.ArrowBack else Icons.Outlined.Menu, if(back) L10n.text("Назад") else L10n.text("Меню")) } },
        actions = { if(onSettings != null) IconButton(onClick = onSettings) { Icon(Icons.Outlined.Settings, L10n.text("Настройки")) } },
        colors = TopAppBarDefaults.centerAlignedTopAppBarColors(containerColor = containerColor))
}
@Composable fun DriveGuardBottomNavigation(current: String, onNavigate: (String) -> Unit) {
    NavigationBar(containerColor = DG.Background, tonalElevation = 0.dp) {
        listOf(Triple("trip", L10n.text("Поездка"), Icons.Outlined.Speed), Triple("map", L10n.text("Карта"), Icons.Outlined.Map), Triple("history", L10n.text("История"), Icons.Outlined.BarChart)).forEach { (route, title, icon) ->
            NavigationBarItem(selected = current == route, onClick = { onNavigate(route) }, icon = { Icon(icon, null) }, label = { Text(title) },
                colors = NavigationBarItemDefaults.colors(selectedIconColor = DG.Accent, selectedTextColor = DG.Accent, indicatorColor = DG.Surface))
        }
    }
}
@Composable fun SpeedDisplay(speed: Float?, unit: SpeedUnit, modifier: Modifier = Modifier, compact: Boolean = false, danger: Boolean = false, driving: Boolean = false, maxFontSp: Float? = null, digitScale: Float = 1f) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val digits = Format.speed(speed, unit).length.coerceAtLeast(2)
        val maxFont = maxWidth.value / (digits * .67f * LocalDensity.current.fontScale)
        val targetFont = when {
            compact -> 44f
            driving -> 156f / LocalDensity.current.fontScale.coerceAtLeast(1f)
            else -> (maxWidth.value * .42f).coerceIn(64f, 128f)
        }
        val font = minOf(targetFont, maxFont, maxFontSp ?: Float.MAX_VALUE).sp
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(Format.speed(speed, unit), fontSize = font, fontWeight = FontWeight.Bold, color = if(danger) DG.Danger else DG.Text,
                modifier = Modifier.graphicsLayer { scaleX = digitScale; scaleY = digitScale },
                style = MaterialTheme.typography.displayLarge, maxLines = 1, softWrap = false)
            Text(unit.label.uppercase(), color = DG.Secondary, fontSize = when { compact -> 12.sp; driving -> 24.sp; else -> 20.sp }, fontWeight = FontWeight.Medium)
        }
    }
}
@Composable fun SpeedLimitSign(limit: Int?, modifier: Modifier = Modifier, size: Dp = 78.dp, unit: SpeedUnit = SpeedUnit.KMH) {
    val label = limit?.let { if(unit == SpeedUnit.KMH) it.toString() else Format.speed(it / 3.6f, unit) } ?: "—"
    Box(modifier.size(size).clip(CircleShape).background(if(limit == null) DG.Surface else Color.White)
        .border(if(limit == null) 2.dp else 7.dp, if(limit == null) DG.Outline else DG.Danger, CircleShape)
        .semantics { contentDescription = if(limit == null) L10n.text("Ограничение неизвестно") else L10n.text("Ограничение {0} {1}", label, unit.label) }, contentAlignment = Alignment.Center) {
        Text(label, color = if(limit == null) DG.Secondary else Color.Black, fontSize = (size.value * .37f / LocalDensity.current.fontScale.coerceAtLeast(1f)).sp, fontWeight = FontWeight.Bold, modifier = Modifier.clearAndSetSemantics {})
    }
}
@Composable fun TruckRestrictionSign(type: EventType, value: Double?, modifier: Modifier = Modifier, size: Dp = 78.dp) {
    val isHeight = type == EventType.BRIDGE_HEIGHT
    val label = value?.let {
        if (!isHeight && kotlin.math.abs(it - it.toInt()) < .001) it.toInt().toString()
        else String.format(L10n.locale, "%.1f", it)
    } ?: "—"
    Box(
        modifier.size(size).clip(CircleShape).background(Color.White)
            .border(6.dp, DG.Danger, CircleShape)
            .semantics {
                contentDescription = L10n.text(
                    if (isHeight) "Ограничение высоты {0} м" else "Ограничение массы {0} т",
                    label
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(
                label, color = Color.Black, fontWeight = FontWeight.Black,
                fontSize = (size.value * .35f / LocalDensity.current.fontScale.coerceAtLeast(1f)).sp,
                maxLines = 1, softWrap = false, modifier = Modifier.clearAndSetSemantics {}
            )
            Text(if (isHeight) "м" else "т", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 11.sp)
        }
    }
}
@Composable fun RoadEventCard(event: RoadEventUiModel, onClick: (() -> Unit)? = null) {
    Panel(Modifier.fillMaxWidth().then(if(onClick != null) Modifier.clickable(onClick = onClick) else Modifier)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(when(event.type) { EventType.CAMERA -> Icons.Outlined.PhotoCamera; EventType.ROADWORK -> Icons.Outlined.Construction; EventType.TRAFFIC_JAM -> Icons.Outlined.Traffic; else -> Icons.Outlined.WarningAmber }, null, Modifier.size(32.dp), tint = DG.Accent)
            Box(Modifier.width(3.dp).height(40.dp).background(DG.Accent, RoundedCornerShape(2.dp)))
            Column(Modifier.weight(1f)) {
                Text(if(event.demo) L10n.text("Дорожные работы") else event.title, style = MaterialTheme.typography.titleMedium)
                Text(event.meters?.let { L10n.text("через {0}", Format.distance(it)) } ?: L10n.text("Расстояние неизвестно"), color = DG.Accent, style = MaterialTheme.typography.headlineSmall)
                if (event.type == EventType.BRIDGE_HEIGHT || event.type == EventType.WEIGHT_LIMIT) {
                    Text(event.details, color = DG.Text, style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
}
@Composable fun CircularActionButton(icon: ImageVector, label: String, onClick: () -> Unit, accent: Boolean = false, size: Dp = 56.dp, iconSize: Dp = 26.dp) {
    OutlinedIconButton(onClick, Modifier.size(size), shape = CircleShape,
        border = BorderStroke(if(accent) 3.dp else 1.dp, if(accent) DG.Accent else DG.Outline),
        colors = IconButtonDefaults.outlinedIconButtonColors(containerColor = DG.Surface)) { Icon(icon, label, Modifier.size(iconSize), tint = if(accent) DG.Accent else DG.Text) }
}
@Composable fun TripControlButton(active: Boolean, onClick: () -> Unit, size: Dp = 80.dp) = CircularActionButton(if(active) Icons.Filled.Stop else Icons.Filled.PlayArrow, if(active) L10n.text("Завершить поездку") else L10n.text("Начать поездку"), onClick, true, size, size * .42f)
@Composable fun GPSStatusIndicator(quality: LocationQualityUiModel) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Outlined.SatelliteAlt, null, Modifier.size(24.dp), tint = DG.Secondary)
        Column {
            Text(when(quality.status) { GpsStatus.AVAILABLE -> L10n.text("GPS · {0} м", quality.accuracy?.toInt() ?: "—"); GpsStatus.SEARCHING -> L10n.text("Поиск GPS"); GpsStatus.DENIED -> L10n.text("Нет разрешения"); GpsStatus.DISABLED -> L10n.text("GPS выключен"); GpsStatus.UNAVAILABLE -> L10n.text("GPS недоступен"); else -> L10n.text("GPS ожидает") }, style = MaterialTheme.typography.bodySmall, color = if(quality.status == GpsStatus.AVAILABLE) DG.Success else DG.Secondary)
            if(quality.stale) Text(L10n.text("Данные устарели"), style = MaterialTheme.typography.bodySmall)
        }
    }
}
@Composable fun TripSummaryBar(trip: TripDashboardUiState) {
    Panel(Modifier.fillMaxWidth()) { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        GPSStatusIndicator(trip.quality)
        Column(horizontalAlignment = Alignment.End) {
            Text(if(trip.active) L10n.text("Поездка") else L10n.text("Поездка не начата"), style = MaterialTheme.typography.bodySmall, color = DG.Secondary)
            Text(Format.duration(trip.elapsedSeconds), style = MaterialTheme.typography.bodyMedium)
        }
    } }
}
@Composable fun MapSpeedPanel(trip: TripDashboardUiState, unit: SpeedUnit) {
    Panel(Modifier.fillMaxWidth()) { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        SpeedDisplay(trip.speedMps, unit, Modifier.width(84.dp), compact = true)
        SpeedLimitSign(trip.limitKmh, size = 52.dp, unit = unit)
        Column(horizontalAlignment = Alignment.End) { Text(Format.duration(trip.elapsedSeconds)); Text(Format.distance(trip.distanceMeters, unit), color = DG.Secondary) }
    } }
}
@Composable fun EmptyStateView(title: String, message: String, icon: ImageVector = Icons.Outlined.Route) {
    Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, Modifier.size(48.dp), tint = DG.Accent)
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text(message, color = DG.Secondary, textAlign = TextAlign.Center)
    }
}
@Composable fun LoadingStateView() { Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
@Composable fun ErrorStateView(message: String, retry: () -> Unit) { Panel { Text(message, color = DG.Danger); TextButton(onClick = retry) { Text(L10n.text("Повторить")) } } }
/**
 * Road-scene bitmaps decoded once off the main thread. painterResource() decodes synchronously
 * during composition, which caused a hitch right when the scenery appeared at trip start.
 */
object SceneryImages {
    private val cache = java.util.concurrent.ConcurrentHashMap<Int, ImageBitmap>()
    private val ids = intArrayOf(R.drawable.roadside_tree_v1, R.drawable.speed_camera_head_front_lidar_v1, R.drawable.speed_camera_head_rear_lidar_v1)
    suspend fun preload(context: android.content.Context) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        for (id in ids) if (!cache.containsKey(id)) {
            runCatching { ImageBitmap.imageResource(context.resources, id).also { it.prepareToDraw() } }
                .onSuccess { cache[id] = it }
        }
    }
    fun get(id: Int): ImageBitmap? = cache[id]
}
/** Uses the preloaded bitmap when ready, otherwise falls back to the regular resource painter. */
@Composable fun sceneryPainter(id: Int): androidx.compose.ui.graphics.painter.Painter {
    val cached = SceneryImages.get(id)
    return if (cached != null) remember(cached) { androidx.compose.ui.graphics.painter.BitmapPainter(cached) } else painterResource(id)
}
private data class PassingTree(
    val id: Int,
    val side: Int,
    val startedAtSeconds: Float,
    val durationSeconds: Float
)

@Composable fun RoadBackdrop(
    modifier: Modifier = Modifier,
    moving: Boolean = false,
    speedKmh: Float = 0f,
    reduceMotion: Boolean = false,
    cameraId: Long? = null,
    cameraDistanceMeters: Float? = null,
    cameraFacesViewer: Boolean = true,
    stripeProgressState: androidx.compose.runtime.MutableFloatState? = null,
    onCameraCenter: (Offset?) -> Unit = {}
) {
    val localStripeProgress = remember { mutableFloatStateOf(0f) }
    val progressState = stripeProgressState ?: localStripeProgress
    var stripeProgress by progressState
    var treeAnimationSeconds by remember { mutableFloatStateOf(0f) }
    val passingTrees = remember { mutableStateListOf<PassingTree>() }
    val currentSpeedKmh by rememberUpdatedState(speedKmh.coerceAtLeast(0f))
    val treesMoving by rememberUpdatedState(moving && !reduceMotion)
    LaunchedEffect(Unit) {
        var previousFrameNanos = 0L
        var nextTreeAtSeconds = 1.1f
        var nextTreeId = 0
        passingTrees.clear()
        for (side in listOf(-1, 1)) {
            val initialCount = kotlin.random.Random.nextInt(0, 4)
            repeat(initialCount) { index ->
                val progress = (index + 1f) / (initialCount + 1f)
                passingTrees += PassingTree(nextTreeId++, side, -progress * 8.8f, 8.8f)
            }
        }
        if (passingTrees.isEmpty()) passingTrees += PassingTree(nextTreeId++, 1, -4.4f, 8.8f)
        while (true) {
            withFrameNanos { frameNanos ->
                if (previousFrameNanos != 0L && treesMoving) {
                    val elapsedSeconds = (frameNanos - previousFrameNanos) / 1_000_000_000f
                    // One full stripe cycle takes 2.5 seconds at 40 km/h and
                    // 0.83 seconds at 120 km/h, so animation speed scales with GPS speed.
                    val cyclesPerSecond = currentSpeedKmh / 40f * 0.4f
                    stripeProgress = (stripeProgress + cyclesPerSecond * elapsedSeconds) % 1f
                    treeAnimationSeconds += elapsedSeconds * (currentSpeedKmh / 100f).coerceIn(0f, 1.5f)
                    // Only write the list when something expired, to avoid a recomposition per frame.
                    if (passingTrees.any { treeAnimationSeconds - it.startedAtSeconds >= it.durationSeconds }) {
                        passingTrees.removeAll { treeAnimationSeconds - it.startedAtSeconds >= it.durationSeconds }
                    }
                    if (treeAnimationSeconds >= nextTreeAtSeconds) {
                        for (side in listOf(-1, 1)) {
                            if (passingTrees.count { it.side == side } < 3 && kotlin.random.Random.nextFloat() < .7f) {
                                passingTrees += PassingTree(nextTreeId++, side, treeAnimationSeconds, 8.8f)
                            }
                        }
                        nextTreeAtSeconds = treeAnimationSeconds + 2.3f + kotlin.random.Random.nextFloat() * .7f
                    }
                }
                previousFrameNanos = frameNanos
            }
        }
    }
    val density = LocalDensity.current
    val exitProgress = remember { Animatable(0f) }
    val exitScope = rememberCoroutineScope()
    var exitVisible by remember { mutableStateOf(false) }
    var exitFacesViewer by remember { mutableStateOf(true) }
    var exitArmed by remember { mutableStateOf(true) }
    var lastCameraId by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(cameraId, cameraDistanceMeters, cameraFacesViewer, moving) {
        if (cameraId != null && cameraId != lastCameraId) {
            lastCameraId = cameraId
            exitArmed = true
        }
        if (cameraDistanceMeters != null && cameraDistanceMeters > 100f && !exitVisible) exitArmed = true
        if (moving && cameraDistanceMeters != null && cameraDistanceMeters <= 20f && exitArmed) {
            exitArmed = false
            exitFacesViewer = cameraFacesViewer
            exitProgress.snapTo(0f)
            exitVisible = true
            exitScope.launch {
                delay(900)
                exitProgress.animateTo(3f, tween(durationMillis = 1300, easing = LinearEasing))
                exitVisible = false
            }
        }
    }
    // Keep the camera on a straight track parallel to the matching road shoulder.
    val cameraProgress = if (exitVisible) 1f + exitProgress.value
        else cameraDistanceMeters?.let { ((1000f - it) / 980f).coerceIn(0f, 1f) } ?: 0f
    val displayedCameraFacesViewer = if (exitVisible) exitFacesViewer else cameraFacesViewer
    val cameraSide = if (displayedCameraFacesViewer) 1f else -1f
    val cameraXFraction = .5f + cameraSide * (.06f + (.48f * .38f / .72f) * cameraProgress)
    val cameraYFraction = .28f + .38f * cameraProgress
    var backdropCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    SideEffect {
        val coordinates = backdropCoordinates
        val distance = cameraDistanceMeters
        if (coordinates?.isAttached == true && ((distance != null && distance in 0f..1000f) || exitVisible)) {
            val fullSizePx = with(density) { 120.dp.toPx() }
                .coerceAtMost(coordinates.size.width * .34f)
                .coerceAtMost(coordinates.size.height * .68f)
            val iconSizePx = with(density) { 22.dp.toPx() } +
                (fullSizePx - with(density) { 22.dp.toPx() }) * cameraProgress.coerceAtMost(1f)
            val roadX = (coordinates.size.width * cameraXFraction).coerceIn(iconSizePx / 2f, coordinates.size.width - iconSizePx / 2f)
            val roadY = (coordinates.size.height * cameraYFraction).coerceIn(iconSizePx / 2f, coordinates.size.height - iconSizePx / 2f)
            onCameraCenter(coordinates.localToRoot(Offset(roadX, roadY)))
        } else onCameraCenter(null)
    }
    BoxWithConstraints(modifier.clipToBounds().onGloballyPositioned { backdropCoordinates = it }) {
        val fullCameraSize = minOf(120.dp, maxWidth * .34f, maxHeight * .68f)
        val cameraSize = 22.dp + (fullCameraSize - 22.dp) * cameraProgress
        Canvas(Modifier.fillMaxSize()) {
            val horizon = size.height * .28f; val center = size.width / 2
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, if (DG.lightTheme) Color(0xFFCAE6EA) else Color(0xFF073340), DG.Background)))
            val road = Path().apply { moveTo(center - 14, horizon); lineTo(center + 14, horizon); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
            drawPath(road, DG.Background)
            for(side in listOf(-1, 1)) drawLine(Color(0xFF245364), Offset(center + side * 14, horizon), Offset(center + side * size.width * .48f, size.height), 3f)
            val roadHeight = size.height - horizon
            for (index in -6..7) {
                    val depth = index / 6f + stripeProgress
                    if (depth < .08f || depth > 1.2f) continue
                    val perspective = depth * depth
                    val y = horizon + roadHeight * perspective
                    val dashLength = (4.dp.toPx() + 24.dp.toPx() * perspective).coerceAtLeast(4.dp.toPx())
                    val dashWidth = (1.5.dp.toPx() + 4.dp.toPx() * perspective).coerceAtLeast(1.5.dp.toPx())
                    drawRoundRect(
                        color = DG.Secondary.copy(alpha = .40f + .25f * perspective),
                        topLeft = Offset(center - dashWidth / 2f, y - dashLength / 2f),
                        size = androidx.compose.ui.geometry.Size(dashWidth, dashLength),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(dashWidth)
                    )
            }
        }
        // Trees are composed once per tree; their per-frame position and size are applied in the
        // layout (offset) and draw (graphicsLayer) phases, so the animation clock never triggers
        // recomposition.
        val fullTreeSize = 148.dp.coerceAtMost(maxHeight * .76f)
        val treePainter = sceneryPainter(R.drawable.roadside_tree_v1)
        val boxWidthPx = with(density) { maxWidth.toPx() }
        val boxHeightPx = with(density) { maxHeight.toPx() }
        val fullTreePx = with(density) { fullTreeSize.toPx() }
        val horizonOffsetPx = with(density) { 14.dp.toPx() }
        val exitMarginPx = with(density) { 12.dp.toPx() }
        val minTreePx = with(density) { 10.dp.toPx() }
        val growTreePx = with(density) { 138.dp.toPx() }
        passingTrees.forEach { tree ->
            key(tree.id) {
                fun depth(): Float {
                    val progress = ((treeAnimationSeconds - tree.startedAtSeconds) / tree.durationSeconds).coerceIn(0f, 1f)
                    return progress * progress
                }
                Image(
                    painter = treePainter,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.align(Alignment.TopStart).size(fullTreeSize)
                        .offset {
                            val depth = depth()
                            val horizonX = boxWidthPx / 2f + tree.side * horizonOffsetPx
                            val exitX = if (tree.side > 0) boxWidthPx + fullTreePx / 2f + exitMarginPx
                                else -fullTreePx / 2f - exitMarginPx
                            val centerX = horizonX + (exitX - horizonX) * depth
                            val footY = boxHeightPx * (.28f + .72f * depth)
                            // The layer scales around the bottom centre, so place the full-size box
                            // with its bottom centre on the tree's foot point.
                            IntOffset((centerX - fullTreePx / 2f).toInt(), (footY - fullTreePx).toInt())
                        }
                        .graphicsLayer {
                            val scale = ((minTreePx + growTreePx * depth()).coerceAtMost(fullTreePx)) / fullTreePx
                            transformOrigin = TransformOrigin(.5f, 1f)
                            scaleX = tree.side * scale
                            scaleY = scale
                        }
                )
            }
        }
        if (exitVisible || (cameraDistanceMeters != null && cameraDistanceMeters in 0f..1000f)) {
            val cameraCenterX = maxWidth * cameraXFraction
            val cameraCenterY = maxHeight * cameraYFraction
            Image(
                painter = sceneryPainter(if (displayedCameraFacesViewer) R.drawable.speed_camera_head_front_lidar_v1 else R.drawable.speed_camera_head_rear_lidar_v1),
                contentDescription = L10n.text(if (displayedCameraFacesViewer) "Камера скорости впереди, смотрит на вас, {0} м" else "Камера скорости впереди, вид сзади, {0} м", (cameraDistanceMeters ?: 0f).toInt()),
                contentScale = ContentScale.Fit,
                modifier = Modifier.align(Alignment.TopStart).offset(x = cameraCenterX - cameraSize / 2, y = cameraCenterY - cameraSize / 2).size(cameraSize)
            )
        }
    }
}

/**
 * [progress] is a lambda so the animated value is read only in the draw phase: reading it in
 * composition would recompose the whole dashboard on every animation frame.
 */
@Composable fun RoadStripeExit(progress: () -> Float, backdropHeight: Dp, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val progress = progress()
        val backdropPx = backdropHeight.toPx()
        val roadHeight = backdropPx * .72f
        val center = size.width / 2f
        for (index in -1..7) {
            val depth = index / 6f + progress
            if (depth < 1f) continue
            val perspective = depth * depth
            val y = roadHeight * (perspective - 1f)
            val dashLength = 4.dp.toPx() + 24.dp.toPx() * perspective
            if (y - dashLength / 2f > size.height || y + dashLength / 2f < 0f) continue
            val dashWidth = 1.5.dp.toPx() + 4.dp.toPx() * perspective
            drawRoundRect(
                color = DG.Secondary.copy(alpha = .40f + .25f * perspective.coerceAtMost(1f)),
                topLeft = Offset(center - dashWidth / 2f, y - dashLength / 2f),
                size = androidx.compose.ui.geometry.Size(dashWidth, dashLength),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(dashWidth)
            )
        }
    }
}
@Composable fun OverlayMini(trip: TripDashboardUiState, unit: SpeedUnit) { SpeedDisplay(trip.speedMps, unit, Modifier.widthIn(min = 72.dp), compact = true) }
@Composable fun OverlayStandard(trip: TripDashboardUiState, unit: SpeedUnit, limit: Boolean = true) { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) { OverlayMini(trip, unit); if(limit) SpeedLimitSign(trip.limitKmh, size = 48.dp, unit = unit) } }
@Composable fun OverlayExtended(trip: TripDashboardUiState, unit: SpeedUnit, limit: Boolean = true) { Column { OverlayStandard(trip, unit, limit); trip.event?.let { Text("${it.title} · ${it.meters?.let(Format::distance) ?: "—"}", color = DG.Accent) } } }
@Preview(showBackground = true, backgroundColor = 0xFF080F16, widthDp = 393)
@Composable fun ComponentPreview() { DriveGuardTheme { Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) { SpeedDisplay(FakeRepository.trip.speedMps, SpeedUnit.KMH, Modifier.fillMaxWidth()); SpeedLimitSign(100); RoadEventCard(FakeRepository.trip.event!!); TripSummaryBar(FakeRepository.trip) } } }

