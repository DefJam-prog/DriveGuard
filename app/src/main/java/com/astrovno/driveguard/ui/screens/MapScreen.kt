package com.astrovno.driveguard.ui.screens
import com.astrovno.driveguard.core.L10n

import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.astrovno.driveguard.domain.*
import com.astrovno.driveguard.ui.components.*
import com.astrovno.driveguard.ui.theme.*
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.*
import org.maplibre.android.camera.*
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.geojson.Point
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.PointF
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import kotlin.math.hypot

private enum class MapPointKind { CAMERA, HEIGHT, WEIGHT }
private data class MapPointRef(val kind: MapPointKind, val id: Long)

private fun mapStyle(nightMode: Boolean) = if (nightMode) """{
 "version":8,"name":"DriveGuard Night","sources":{"osm":{"type":"raster","tiles":["https://tile.openstreetmap.org/{z}/{x}/{y}.png"],"tileSize":256,"maxzoom":19,"attribution":"© OpenStreetMap contributors"}},
 "layers":[{"id":"background","type":"background","paint":{"background-color":"#080F16"}},{"id":"streets","type":"raster","source":"osm","paint":{"raster-saturation":-0.7,"raster-opacity":0.65,"raster-brightness-max":0.6}}]
}""" else """{
 "version":8,"name":"DriveGuard Day","sources":{"osm":{"type":"raster","tiles":["https://tile.openstreetmap.org/{z}/{x}/{y}.png"],"tileSize":256,"maxzoom":19,"attribution":"© OpenStreetMap contributors"}},
 "layers":[{"id":"background","type":"background","paint":{"background-color":"#F7FAFC"}},{"id":"streets","type":"raster","source":"osm","paint":{"raster-saturation":0,"raster-opacity":1,"raster-brightness-min":0,"raster-brightness-max":1}}]
}"""
@Composable fun MapScreen(
    trip: TripDashboardUiState, settings: SettingsUiState, cameras: List<SpeedCameraUiModel>, restrictions: List<TruckRestrictionUiModel>,
    consent: () -> Unit,
    addCamera: (Double, Double, CameraKind, Int?, Int?) -> Unit,
    addRestriction: (Double, Double, TruckRestrictionKind, Double) -> Unit,
    moveCamera: (Long, Double, Double) -> Unit,
    moveRestriction: (Long, Double, Double) -> Unit,
    editCamera: (Long, CameraKind, Int?, Int?) -> Unit,
    editRestriction: (Long, TruckRestrictionKind, Double) -> Unit,
    deleteCamera: (Long) -> Unit,
    deleteRestriction: (Long) -> Unit,
    /** Grid clusters shown instead of individual cameras when zoomed out. */
    cameraClusters: List<com.astrovno.driveguard.ui.CameraClusterUiModel> = emptyList(),
    /** Traffic heatmap cells (test mode); only ever non-empty on the master device. */
    trafficCells: List<TrafficCell> = emptyList(),
    /** Reports the visible area (south, west, north, east, zoom) whenever the map stops moving. */
    onViewportChanged: (Double, Double, Double, Double, Double) -> Unit = { _, _, _, _, _ -> }
) {
    if(!settings.mapConsent) {
        Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.Center) {
            EmptyStateView(L10n.text("Карта рядом с вами"), L10n.text("Для отображения карты приложение загружает тайлы OpenStreetMap. Сервер получает IP-адрес и область просматриваемой карты. GPS-трек не отправляется."), Icons.Outlined.Map)
            Button(onClick = consent, modifier = Modifier.fillMaxWidth()) { Text(L10n.text("Разрешить загрузку карты")) }
            Text(L10n.text("Спидометр работает без интернета. Офлайн-пакеты пока недоступны."), Modifier.padding(top = 12.dp), color = DG.Secondary)
        }; return
    }
    val context = LocalContext.current
    val online by produceState(initialValue = true, context) {
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        while(true) {
            value = connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            kotlinx.coroutines.delay(3000)
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = remember { MapLibre.getInstance(context); org.maplibre.android.module.http.HttpRequestUtil.setOkHttpClient(okhttp3.OkHttpClient.Builder().addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("User-Agent", "DriveGuard/1.0 (Android; com.astrovno.driveguard)").build()) }.build()); MapView(context).apply { onCreate(Bundle()) } }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var following by remember { mutableStateOf(settings.follow) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var eventDialog by remember { mutableStateOf(false) }
    var selectedPoint by remember { mutableStateOf<MapPointRef?>(null) }
    var pointMenu by remember { mutableStateOf(false) }
    var positionEditing by remember { mutableStateOf(false) }
    var draftPosition by remember { mutableStateOf<LatLng?>(null) }
    var createAt by remember { mutableStateOf<LatLng?>(null) }
    var createKind by remember { mutableStateOf<MapPointKind?>(null) }
    var formOpen by remember { mutableStateOf(false) }
    var deleteConfirm by remember { mutableStateOf(false) }
    var styleVersion by remember { mutableIntStateOf(0) }
    val latestTrip by rememberUpdatedState(trip)
    val latestSettings by rememberUpdatedState(settings)
    val latestCameras by rememberUpdatedState(cameras)
    val latestOnViewport by rememberUpdatedState(onViewportChanged)
    fun reportViewport(m: MapLibreMap) {
        val bounds = m.projection.visibleRegion.latLngBounds
        latestOnViewport(bounds.latitudeSouth, bounds.longitudeWest, bounds.latitudeNorth, bounds.longitudeEast, m.cameraPosition.zoom)
    }
    val displayRestrictions = remember(restrictions, settings) {
        if (settings.truck) restrictions.filter { it.blocks(settings) } else emptyList()
    }
    val latestRestrictions by rememberUpdatedState(displayRestrictions)
    LaunchedEffect(trip.active) {
        if (trip.active) {
            selectedPoint = null; pointMenu = false; positionEditing = false
            draftPosition = null; createAt = null; createKind = null; formOpen = false; deleteConfirm = false
        }
    }
    fun center() {
        trip.location?.let { f -> map?.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(LatLng(f.latitude, f.longitude)).zoom(settings.zoom.toDouble()).bearing(if(settings.northUp) 0.0 else (f.bearing ?: 0f).toDouble()).build())) }
        following = true
    }
    fun nudge(horizontal: Int, vertical: Int) {
        val current = draftPosition ?: return
        val m = map ?: return
        val pixel = m.projection.toScreenLocation(current)
        val step = 12f * context.resources.displayMetrics.density
        draftPosition = m.projection.fromScreenLocation(PointF(pixel.x + horizontal * step, pixel.y + vertical * step))
    }
    fun initializeStyle(style: Style, m: MapLibreMap) {
                style.addSource(GeoJsonSource("position"))
                style.addSource(GeoJsonSource("road-events"))
                style.addSource(GeoJsonSource("camera-clusters"))
                style.addSource(GeoJsonSource("traffic-heat"))
                // Below every marker: green (free) -> yellow -> red (jam); fainter when fading.
                style.addLayer(CircleLayer("traffic-heat-dots", "traffic-heat").withProperties(
                    circleRadius(org.maplibre.android.style.expressions.Expression.interpolate(org.maplibre.android.style.expressions.Expression.linear(), org.maplibre.android.style.expressions.Expression.zoom(),
                        org.maplibre.android.style.expressions.Expression.stop(8, 3f), org.maplibre.android.style.expressions.Expression.stop(13, 9f), org.maplibre.android.style.expressions.Expression.stop(17, 26f))),
                    circleColor(org.maplibre.android.style.expressions.Expression.interpolate(org.maplibre.android.style.expressions.Expression.linear(), org.maplibre.android.style.expressions.Expression.get("intensity"),
                        org.maplibre.android.style.expressions.Expression.stop(0.0, org.maplibre.android.style.expressions.Expression.color(android.graphics.Color.parseColor("#2ECC71"))),
                        org.maplibre.android.style.expressions.Expression.stop(0.4, org.maplibre.android.style.expressions.Expression.color(android.graphics.Color.parseColor("#F1C40F"))),
                        org.maplibre.android.style.expressions.Expression.stop(0.7, org.maplibre.android.style.expressions.Expression.color(android.graphics.Color.parseColor("#FF4242"))))),
                    circleOpacity(org.maplibre.android.style.expressions.Expression.get("opacity")),
                    circleBlur(.6f)))
                style.addLayer(CircleLayer("camera-cluster-dots", "camera-clusters").withProperties(
                    circleRadius(org.maplibre.android.style.expressions.Expression.interpolate(
                        org.maplibre.android.style.expressions.Expression.linear(),
                        org.maplibre.android.style.expressions.Expression.get("count"),
                        org.maplibre.android.style.expressions.Expression.stop(1, 5f),
                        org.maplibre.android.style.expressions.Expression.stop(10, 9f),
                        org.maplibre.android.style.expressions.Expression.stop(100, 14f),
                        org.maplibre.android.style.expressions.Expression.stop(1000, 21f),
                        org.maplibre.android.style.expressions.Expression.stop(10000, 28f))),
                    circleColor("#FF4242"), circleOpacity(.78f), circleStrokeColor("#F7FAFC"), circleStrokeWidth(1.5f)))
                style.addSource(GeoJsonSource("saved-cameras"))
                style.addSource(GeoJsonSource("saved-bridges"))
                style.addSource(GeoJsonSource("saved-weight-limits"))
                style.addLayer(CircleLayer("position-dot", "position").withProperties(circleRadius(9f), circleColor("#00DCE8"), circleStrokeColor("#F7FAFC"), circleStrokeWidth(3f)))
                style.addLayer(CircleLayer("road-event-points", "road-events").withProperties(circleRadius(8f), circleColor("#FF4242"), circleStrokeColor("#F7FAFC"), circleStrokeWidth(2.5f)))
                style.addImage("camera-marker", makeMapMarker("camera", android.graphics.Color.rgb(255,66,66)))
                style.addImage("bridge-marker", makeMapMarker("height", android.graphics.Color.rgb(0,190,210)))
                style.addImage("weight-marker", makeMapMarker("weight", android.graphics.Color.rgb(240,170,35)))
                style.addLayer(SymbolLayer("saved-camera-icons", "saved-cameras").withProperties(iconImage("camera-marker"), iconSize(.99f), iconAllowOverlap(true), iconIgnorePlacement(true)))
                style.addLayer(SymbolLayer("saved-bridge-icons", "saved-bridges").withProperties(iconImage("bridge-marker"), iconSize(.99f), iconAllowOverlap(true), iconIgnorePlacement(true)))
                style.addLayer(SymbolLayer("saved-weight-icons", "saved-weight-limits").withProperties(iconImage("weight-marker"), iconSize(.99f), iconAllowOverlap(true), iconIgnorePlacement(true)))
                val arrow = android.graphics.Bitmap.createBitmap(64,64,android.graphics.Bitmap.Config.ARGB_8888)
                val path = android.graphics.Path().apply { moveTo(32f,6f); lineTo(53f,55f); lineTo(32f,43f); lineTo(11f,55f); close() }
                android.graphics.Canvas(arrow).drawPath(path,android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE })
                style.addImage("heading-arrow",arrow)
                style.addLayer(SymbolLayer("heading", "position").withProperties(iconImage("heading-arrow"),iconSize(.6f),iconAllowOverlap(true),iconRotationAlignment("map"),iconOpacity(if(latestTrip.location?.bearing != null) 1f else 0f)))
                updateSavedPointSources(style, latestCameras, latestRestrictions)
                latestTrip.location?.let { f ->
                    style.getSourceAs<GeoJsonSource>("position")?.setGeoJson(Point.fromLngLat(f.longitude, f.latitude))
                    m.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(f.latitude, f.longitude), latestSettings.zoom.toDouble()))
                } ?: m.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(51.0, 10.0), 4.0))
                styleVersion++
                reportViewport(m)
    }
    DisposableEffect(view, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> when(event) {
            Lifecycle.Event.ON_START -> view.onStart(); Lifecycle.Event.ON_RESUME -> view.onResume()
            Lifecycle.Event.ON_PAUSE -> view.onPause(); Lifecycle.Event.ON_STOP -> view.onStop(); else -> {}
        } }
        lifecycle.addObserver(observer)
        if(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStart()
        if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onResume()
        view.addOnDidFailLoadingMapListener { error = L10n.text("Не удалось загрузить карту. Проверьте интернет."); loading = false }
        view.getMapAsync { m ->
            map = m
            m.uiSettings.isCompassEnabled = false
            m.uiSettings.isLogoEnabled = false
            m.uiSettings.isAttributionEnabled = true
            m.addOnCameraMoveStartedListener { reason -> if(reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) following = false }
            m.addOnCameraIdleListener { reportViewport(m) }
        }
        onDispose { lifecycle.removeObserver(observer); view.onPause(); view.onStop(); view.onDestroy(); map = null }
    }
    DisposableEffect(map, trip.active) {
        val m = map
        if (m == null || trip.active) onDispose { }
        else {
            val tapListener = MapLibreMap.OnMapClickListener { position ->
                val hit = nearestSavedPoint(m, position, latestCameras, latestRestrictions, context.resources.displayMetrics.density)
                if (hit == null) false else {
                    selectedPoint = hit
                    pointMenu = true
                    positionEditing = false
                    true
                }
            }
            val longTapListener = MapLibreMap.OnMapLongClickListener { position ->
                createAt = position
                createKind = null
                selectedPoint = null
                pointMenu = false
                true
            }
            m.addOnMapClickListener(tapListener)
            m.addOnMapLongClickListener(longTapListener)
            onDispose {
                m.removeOnMapClickListener(tapListener)
                m.removeOnMapLongClickListener(longTapListener)
            }
        }
    }
    LaunchedEffect(map, settings.mapNightMode) {
        val m = map ?: return@LaunchedEffect
        loading = true
        m.setStyle(Style.Builder().fromJson(mapStyle(settings.mapNightMode))) { style ->
            initializeStyle(style,m)
            loading = false
        }
    }
    LaunchedEffect(trip.location, settings.northUp, settings.follow, styleVersion) {
        val f = trip.location ?: return@LaunchedEffect
        map?.getStyle { style ->
            style.getSourceAs<GeoJsonSource>("position")?.setGeoJson(Point.fromLngLat(f.longitude, f.latitude))
            style.getLayerAs<SymbolLayer>("heading")?.setProperties(iconRotate(f.bearing ?: 0f),iconOpacity(if(f.bearing != null && !trip.quality.stale) 1f else 0f))
        }
        if(following && settings.follow && !trip.quality.stale) map?.easeCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder(map?.cameraPosition ?: CameraPosition.DEFAULT).target(LatLng(f.latitude, f.longitude)).bearing(if(settings.northUp) 0.0 else (f.bearing ?: 0f).toDouble()).zoom(map?.cameraPosition?.zoom?.coerceAtLeast(12.0) ?: settings.zoom.toDouble()).build()), if(settings.reduceMotion) 0 else 200)
    }
    LaunchedEffect(trip.nearbyEvents, settings, styleVersion) {
        val features = trip.nearbyEvents.filter { AlertPolicy.allowed(it, settings) }.mapNotNull { event ->
            val lat = event.latitude ?: return@mapNotNull null
            val lon = event.longitude ?: return@mapNotNull null
            org.maplibre.geojson.Feature.fromGeometry(Point.fromLngLat(lon, lat)).apply {
                addStringProperty("title", event.title)
                addStringProperty("type", event.type.name)
            }
        }
        map?.getStyle { style ->
            style.getSourceAs<GeoJsonSource>("road-events")?.setGeoJson(org.maplibre.geojson.FeatureCollection.fromFeatures(features))
        }
    }
    LaunchedEffect(trafficCells, map, styleVersion) {
        val features = trafficCells.map { cell ->
            org.maplibre.geojson.Feature.fromGeometry(Point.fromLngLat(cell.longitude, cell.latitude)).apply {
                addNumberProperty("intensity", cell.intensity)
                addNumberProperty("opacity", (0.35 + cell.intensity * 0.6).coerceIn(0.0, 0.95))
            }
        }
        map?.getStyle { style -> style.getSourceAs<GeoJsonSource>("traffic-heat")?.setGeoJson(org.maplibre.geojson.FeatureCollection.fromFeatures(features)) }
    }
    LaunchedEffect(cameraClusters, map, styleVersion) {
        val features = cameraClusters.map { cluster ->
            org.maplibre.geojson.Feature.fromGeometry(Point.fromLngLat(cluster.longitude, cluster.latitude)).apply { addNumberProperty("count", cluster.count) }
        }
        map?.getStyle { style -> style.getSourceAs<GeoJsonSource>("camera-clusters")?.setGeoJson(org.maplibre.geojson.FeatureCollection.fromFeatures(features)) }
    }
    LaunchedEffect(cameras, displayRestrictions, map, styleVersion, selectedPoint, positionEditing, draftPosition) {
        map?.getStyle { style -> updateSavedPointSources(style, cameras, displayRestrictions, selectedPoint.takeIf { positionEditing }, draftPosition) }
    }
    Box(Modifier.fillMaxSize()) {
        AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
        Column(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!trip.active) Surface(color = DG.Background.copy(alpha = .92f), shape = MaterialTheme.shapes.medium) {
                Text(L10n.text("Удерживайте карту, чтобы добавить точку. Нажмите значок для редактирования."), Modifier.padding(10.dp), color = DG.Secondary, style = MaterialTheme.typography.bodySmall)
            }
            trip.event?.takeIf { AlertPolicy.allowed(it, settings) }?.let { RoadEventCard(it) { eventDialog = true } }
            if(trip.location == null || trip.quality.stale || trip.demo) Surface(color = DG.Background.copy(alpha = .92f), shape = MaterialTheme.shapes.medium) {
                Text(when { trip.demo -> L10n.text("Деморежим · позиция не моделируется"); trip.quality.stale -> L10n.text("Последнее положение · GPS устарел"); else -> L10n.text("Нет текущей позиции · начните поездку") }, Modifier.padding(12.dp), color = DG.Secondary)
            }
            if(trip.active && !settings.roadDataConsent && !trip.demo) Surface(color = DG.Background.copy(alpha = .92f), shape = MaterialTheme.shapes.medium) {
                Text(L10n.text("Включите дорожные данные в настройках карты для лимитов скорости и событий на автобанах"), Modifier.padding(12.dp), color = DG.Secondary)
            }
            if(!online) Surface(color = DG.Background.copy(alpha = .92f), shape = MaterialTheme.shapes.medium) { Text(L10n.text("Нет интернета · показаны доступные данные карты"), Modifier.padding(12.dp), color = DG.Secondary) }
            if(loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { msg -> ErrorStateView(msg) { loading = true; error = null; map?.let { m -> m.setStyle(Style.Builder().fromJson(mapStyle(settings.mapNightMode))) { style -> initializeStyle(style,m); loading = false } } } }
        }
        Column(Modifier.align(Alignment.CenterEnd).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CircularActionButton(Icons.Outlined.Explore, L10n.text("Север сверху"), { map?.animateCamera(CameraUpdateFactory.bearingTo(0.0)); following = false })
            CircularActionButton(Icons.Outlined.Add, L10n.text("Увеличить масштаб"), { map?.animateCamera(CameraUpdateFactory.zoomIn()) })
            CircularActionButton(Icons.Outlined.Remove, L10n.text("Уменьшить масштаб"), { map?.animateCamera(CameraUpdateFactory.zoomOut()) })
            CircularActionButton(Icons.Outlined.MyLocation, L10n.text("Вернуться к позиции"), { center() }, accent = following)
        }
        if (positionEditing && selectedPoint != null && draftPosition != null && !trip.active) {
            Surface(Modifier.align(Alignment.BottomCenter).padding(bottom = 170.dp), color = DG.Surface,
                shape = MaterialTheme.shapes.large, shadowElevation = 8.dp) {
                Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(L10n.text("Изменить положение"), style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = { nudge(0, -1) }) { Icon(Icons.Outlined.KeyboardArrowUp, L10n.text("Вверх")) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { nudge(-1, 0) }) { Icon(Icons.Outlined.KeyboardArrowLeft, L10n.text("Влево")) }
                        Spacer(Modifier.width(32.dp))
                        IconButton(onClick = { nudge(1, 0) }) { Icon(Icons.Outlined.KeyboardArrowRight, L10n.text("Вправо")) }
                    }
                    IconButton(onClick = { nudge(0, 1) }) { Icon(Icons.Outlined.KeyboardArrowDown, L10n.text("Вниз")) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { positionEditing = false; draftPosition = null; selectedPoint = null }) { Text(L10n.text("Отмена")) }
                        Button(onClick = {
                            val target = selectedPoint
                            val position = draftPosition
                            if (target != null && position != null && !trip.active) {
                                if (target.kind == MapPointKind.CAMERA) moveCamera(target.id, position.latitude, position.longitude)
                                else moveRestriction(target.id, position.latitude, position.longitude)
                            }
                            positionEditing = false; draftPosition = null; selectedPoint = null
                        }) { Text(L10n.text("Сохранить")) }
                    }
                }
            }
        }
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                Modifier.fillMaxWidth(),
                color = DG.Background.copy(alpha = .96f),
                shape = MaterialTheme.shapes.medium
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MapPointLegend("${cameras.size + cameraClusters.sumOf { it.count }} ${L10n.text("камер")}", androidx.compose.ui.graphics.Color(0xFFFF4242))
                    MapPointLegend("${displayRestrictions.count { it.type == TruckRestrictionKind.BRIDGE_HEIGHT }} ${L10n.text("мостов")}", androidx.compose.ui.graphics.Color(0xFF00BED2))
                    MapPointLegend("${displayRestrictions.count { it.type == TruckRestrictionKind.WEIGHT_LIMIT }} ${L10n.text("ограничений массы")}", androidx.compose.ui.graphics.Color(0xFFF0AA23))
                }
            }
            MapSpeedPanel(trip, settings.unit)
        }
    }
    if (createAt != null && createKind == null && !trip.active) AlertDialog(
        onDismissRequest = { createAt = null },
        title = { Text(L10n.text("Добавить точку")) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { createKind = MapPointKind.CAMERA; formOpen = true }, Modifier.fillMaxWidth()) { Text(L10n.text("Камера")) }
            Button(onClick = { createKind = MapPointKind.HEIGHT; formOpen = true }, Modifier.fillMaxWidth()) { Text(L10n.text("Ограничение высоты")) }
            Button(onClick = { createKind = MapPointKind.WEIGHT; formOpen = true }, Modifier.fillMaxWidth()) { Text(L10n.text("Ограничение массы")) }
        } },
        confirmButton = { TextButton(onClick = { createAt = null }) { Text(L10n.text("Отмена")) } }
    )
    val currentSelection = selectedPoint
    val selectedCamera = currentSelection?.takeIf { it.kind == MapPointKind.CAMERA }?.let { ref -> cameras.firstOrNull { it.id == ref.id } }
    val selectedRestriction = currentSelection?.takeIf { it.kind != MapPointKind.CAMERA }?.let { ref -> restrictions.firstOrNull { it.id == ref.id } }
    if (pointMenu && currentSelection != null && !trip.active && selectedRestriction?.osmWayId != null) AlertDialog(
        onDismissRequest = { pointMenu = false; selectedPoint = null },
        title = { Text(L10n.text(if (selectedRestriction.type == TruckRestrictionKind.BRIDGE_HEIGHT) "Ограничение высоты" else "Ограничение массы")) },
        text = { Text(listOfNotNull(
            selectedRestriction.value?.let { if (selectedRestriction.type == TruckRestrictionKind.BRIDGE_HEIGHT) L10n.text("Ограничение: {0} м", String.format(L10n.locale, "%.1f", it)) else L10n.text("Ограничение: {0} т", String.format(L10n.locale, "%.1f", it)) },
            selectedRestriction.roadName,
            selectedRestriction.rawValue?.let { L10n.text("Значение OSM: {0}", it) },
            L10n.text("Источник: OpenStreetMap · way/{0}", selectedRestriction.osmWayId)
        ).joinToString("\n")) },
        confirmButton = { TextButton(onClick = { pointMenu = false; selectedPoint = null }) { Text(L10n.text("Закрыть")) } }
    )
    if (pointMenu && currentSelection != null && !trip.active && selectedRestriction?.osmWayId == null) AlertDialog(
        onDismissRequest = { pointMenu = false; selectedPoint = null },
        title = { Text(L10n.text(when (currentSelection.kind) { MapPointKind.CAMERA -> "Камера"; MapPointKind.HEIGHT -> "Ограничение высоты"; MapPointKind.WEIGHT -> "Ограничение массы" })) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val point = selectedCamera?.let { LatLng(it.latitude, it.longitude) }
                    ?: selectedRestriction?.let { LatLng(it.latitude, it.longitude) }
                if (point != null) { draftPosition = point; positionEditing = true }
                pointMenu = false
            }, Modifier.fillMaxWidth()) { Text(L10n.text("Изменить положение")) }
            OutlinedButton(onClick = { pointMenu = false; formOpen = true }, Modifier.fillMaxWidth()) { Text(L10n.text("Редактировать параметры")) }
            TextButton(onClick = { pointMenu = false; deleteConfirm = true }, Modifier.fillMaxWidth()) { Text(L10n.text("Удалить"), color = DG.Danger) }
        } },
        confirmButton = { TextButton(onClick = { pointMenu = false; selectedPoint = null }) { Text(L10n.text("Закрыть")) } }
    )
    if (deleteConfirm && currentSelection != null && !trip.active) AlertDialog(
        onDismissRequest = { deleteConfirm = false },
        title = { Text(L10n.text("Удалить точку?")) },
        text = { Text(L10n.text("Запись будет удалена из базы.")) },
        confirmButton = { TextButton(onClick = {
            if (currentSelection.kind == MapPointKind.CAMERA) deleteCamera(currentSelection.id)
            else deleteRestriction(currentSelection.id)
            deleteConfirm = false; selectedPoint = null
        }) { Text(L10n.text("Удалить"), color = DG.Danger) } },
        dismissButton = { TextButton(onClick = { deleteConfirm = false }) { Text(L10n.text("Отмена")) } }
    )
    if (formOpen && !trip.active) {
        val kind = createKind ?: currentSelection?.kind
        if (kind == MapPointKind.CAMERA) MapCameraForm(selectedCamera, settings.unit, onDismiss = {
            formOpen = false; createAt = null; createKind = null; selectedPoint = null
        }, onSave = { type, direction, speed ->
            val point = createAt
            if (point != null) addCamera(point.latitude, point.longitude, type, direction, speed)
            else if (selectedCamera != null) editCamera(selectedCamera.id, type, direction, speed)
            formOpen = false; createAt = null; createKind = null; selectedPoint = null
        })
        else if (kind == MapPointKind.HEIGHT || kind == MapPointKind.WEIGHT) {
            val restrictionKind = if (kind == MapPointKind.HEIGHT) TruckRestrictionKind.BRIDGE_HEIGHT else TruckRestrictionKind.WEIGHT_LIMIT
            MapRestrictionForm(restrictionKind, selectedRestriction, onDismiss = {
                formOpen = false; createAt = null; createKind = null; selectedPoint = null
            }, onSave = { value ->
                val point = createAt
                if (point != null) addRestriction(point.latitude, point.longitude, restrictionKind, value)
                else if (selectedRestriction != null) editRestriction(selectedRestriction.id, restrictionKind, value)
                formOpen = false; createAt = null; createKind = null; selectedPoint = null
            })
        }
    }
    if(eventDialog) trip.event?.let { e -> AlertDialog(onDismissRequest = { eventDialog = false }, title = { Text(e.title) }, text = { Text(listOfNotNull(e.details.takeIf(String::isNotBlank), L10n.text("Источник: {0}", e.source), L10n.text("Обновление: {0}", if(e.demo) L10n.text("демонстрация") else dateLabel(e.updatedAt)), L10n.text("Расстояние: {0}", e.meters?.let(Format::distance) ?: L10n.text("неизвестно"))).joinToString("\n\n")) }, confirmButton = { TextButton(onClick = { eventDialog = false }) { Text(L10n.text("Закрыть")) } }) }
}

@Composable private fun MapCameraForm(
    existing: SpeedCameraUiModel?, unit: SpeedUnit, onDismiss: () -> Unit,
    onSave: (CameraKind, Int?, Int?) -> Unit
) {
    var type by remember(existing?.id) { mutableStateOf(existing?.type ?: CameraKind.FIXED) }
    var speedText by remember(existing?.id) { mutableStateOf(existing?.speedLimitKmh?.toString() ?: "") }
    var directionText by remember(existing?.id) { mutableStateOf(existing?.directionDegrees?.toString() ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(L10n.text(if (existing == null) "Добавить камеру" else "Редактировать камеру")) },
        text = { Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = type == CameraKind.FIXED, onClick = { type = CameraKind.FIXED }, label = { Text(L10n.text("Стационарная")) })
                FilterChip(selected = type == CameraKind.MOBILE, onClick = { type = CameraKind.MOBILE }, label = { Text(L10n.text("Мобильная")) })
            }
            Text(L10n.text("ОГРАНИЧЕНИЕ НА КАМЕРЕ"), color = DG.Accent, style = MaterialTheme.typography.labelLarge)
            Row(Modifier.fillMaxWidth().horizontalScroll(androidx.compose.foundation.rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(30, 40, 50, 60, 70, 80, 90, 100, 110, 120, 130).forEach { limit ->
                    CameraSpeedLimitOption(limit, unit, speedText.toIntOrNull() == limit) {
                        speedText = limit.toString()
                        error = null
                    }
                }
            }
            TextButton(onClick = { speedText = ""; error = null }) {
                Text(L10n.text(if (speedText.isBlank()) "✓ Значение не указано" else "Не знаю ограничение"))
            }
            OutlinedTextField(speedText, onValueChange = { speedText = it }, label = { Text(L10n.text("Ограничение скорости, км/ч")) },
                supportingText = { Text(L10n.text("Пусто — ограничение неизвестно")) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            OutlinedTextField(directionText, onValueChange = { directionText = it }, label = { Text(L10n.text("Азимут контроля, 0–359°")) },
                supportingText = { Text(L10n.text("Пусто — обе стороны. 0° север, 90° восток.")) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            error?.let { Text(it, color = DG.Danger) }
        } },
        confirmButton = { TextButton(onClick = {
            val speed = speedText.trim().takeIf { it.isNotEmpty() }?.toIntOrNull()
            val direction = directionText.trim().takeIf { it.isNotEmpty() }?.toIntOrNull()
            error = when {
                speedText.isNotBlank() && (speed == null || speed !in 10..200) -> L10n.text("Укажите скорость от 10 до 200 км/ч")
                directionText.isNotBlank() && (direction == null || direction !in 0..359) -> L10n.text("Укажите азимут от 0 до 359°")
                else -> null
            }
            if (error == null) onSave(type, direction, speed)
        }) { Text(L10n.text("Сохранить")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L10n.text("Отмена")) } }
    )
}

@Composable private fun MapRestrictionForm(
    kind: TruckRestrictionKind, existing: TruckRestrictionUiModel?, onDismiss: () -> Unit, onSave: (Double) -> Unit
) {
    var valueText by remember(existing?.id, kind) { mutableStateOf(existing?.value?.toString() ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    val isHeight = kind == TruckRestrictionKind.BRIDGE_HEIGHT
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(L10n.text(if (isHeight) "Ограничение высоты" else "Ограничение массы")) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(valueText, onValueChange = { valueText = it },
                label = { Text(L10n.text(if (isHeight) "Высота, м" else "Масса, т")) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
            error?.let { Text(it, color = DG.Danger) }
        } },
        confirmButton = { TextButton(onClick = {
            val value = valueText.trim().replace(',', '.').toDoubleOrNull()
            val max = if (isHeight) 10.0 else 100.0
            if (value == null || !value.isFinite() || value <= 0.0 || value > max) {
                error = L10n.text(if (isHeight) "Укажите высоту от 0 до 10 м" else "Укажите массу от 0 до 100 т")
            } else onSave(value)
        }) { Text(L10n.text("Сохранить")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L10n.text("Отмена")) } }
    )
}

@Composable private fun MapPointLegend(text: String, color: androidx.compose.ui.graphics.Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(9.dp).background(color, androidx.compose.foundation.shape.CircleShape))
        Text(text, color = DG.Text, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}

private fun nearestSavedPoint(
    map: MapLibreMap, tap: LatLng, cameras: List<SpeedCameraUiModel>,
    restrictions: List<TruckRestrictionUiModel>, density: Float
): MapPointRef? {
    val touch = map.projection.toScreenLocation(tap)
    var nearest: MapPointRef? = null
    var bestDistance = 44f * density
    fun consider(ref: MapPointRef, latitude: Double, longitude: Double) {
        val location = map.projection.toScreenLocation(LatLng(latitude, longitude))
        val distance = hypot((location.x - touch.x).toDouble(), (location.y - touch.y).toDouble()).toFloat()
        if (distance < bestDistance) { bestDistance = distance; nearest = ref }
    }
    cameras.forEach { consider(MapPointRef(MapPointKind.CAMERA, it.id), it.latitude, it.longitude) }
    restrictions.forEach {
        val kind = if (it.type == TruckRestrictionKind.BRIDGE_HEIGHT) MapPointKind.HEIGHT else MapPointKind.WEIGHT
        consider(MapPointRef(kind, it.id), it.latitude, it.longitude)
    }
    return nearest
}

private fun updateSavedPointSources(
    style: Style, cameras: List<SpeedCameraUiModel>, restrictions: List<TruckRestrictionUiModel>,
    movingPoint: MapPointRef? = null, draft: LatLng? = null
) {
    fun features(points: List<Pair<Double, Double>>) = org.maplibre.geojson.FeatureCollection.fromFeatures(
        points.map { (latitude, longitude) -> org.maplibre.geojson.Feature.fromGeometry(Point.fromLngLat(longitude, latitude)) }
    )
    fun position(ref: MapPointRef, latitude: Double, longitude: Double) =
        if (ref == movingPoint && draft != null) draft.latitude to draft.longitude else latitude to longitude
    style.getSourceAs<GeoJsonSource>("saved-cameras")?.setGeoJson(features(cameras.map { position(MapPointRef(MapPointKind.CAMERA, it.id), it.latitude, it.longitude) }))
    style.getSourceAs<GeoJsonSource>("saved-bridges")?.setGeoJson(features(restrictions.filter { it.type == TruckRestrictionKind.BRIDGE_HEIGHT }
        .map { position(MapPointRef(MapPointKind.HEIGHT, it.id), it.latitude, it.longitude) }))
    style.getSourceAs<GeoJsonSource>("saved-weight-limits")?.setGeoJson(features(restrictions.filter { it.type == TruckRestrictionKind.WEIGHT_LIMIT }
        .map { position(MapPointRef(MapPointKind.WEIGHT, it.id), it.latitude, it.longitude) }))
}

private fun makeMapMarker(kind: String, fillColor: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor; style = Paint.Style.FILL }
    val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 4f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    canvas.drawCircle(36f, 36f, 31f, fill)
    canvas.drawCircle(36f, 36f, 31f, white)
    when (kind) {
        "camera" -> {
            canvas.drawRoundRect(RectF(17f, 27f, 55f, 49f), 4f, 4f, white)
            canvas.drawRect(23f, 22f, 34f, 28f, white)
            canvas.drawCircle(37f, 38f, 7f, white)
            canvas.drawCircle(37f, 38f, 3f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor; style = Paint.Style.FILL })
        }
        "height" -> {
            // Bridge clearance sign: overhead deck, roadway, and a double-headed
            // vertical arrow make this distinct from a generic bridge location.
            canvas.drawLine(15f, 23f, 57f, 23f, white)
            canvas.drawLine(15f, 52f, 57f, 52f, white)
            canvas.drawLine(18f, 24f, 18f, 31f, white)
            canvas.drawLine(54f, 24f, 54f, 31f, white)
            canvas.drawLine(36f, 29f, 36f, 47f, white)
            canvas.drawLine(36f, 29f, 30f, 36f, white)
            canvas.drawLine(36f, 29f, 42f, 36f, white)
            canvas.drawLine(36f, 47f, 30f, 40f, white)
            canvas.drawLine(36f, 47f, 42f, 40f, white)
        }
        else -> {
            // Weight-limit road sign: a white board with red rim and tonne mark.
            val panel = RectF(14f, 20f, 58f, 53f)
            val signFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; style = Paint.Style.FILL }
            val signRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.RED; style = Paint.Style.STROKE; strokeWidth = 4f }
            canvas.drawRoundRect(panel, 5f, 5f, signFill)
            canvas.drawRoundRect(panel, 5f, 5f, signRim)
            val signText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; textAlign = Paint.Align.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD }
            signText.textSize = 9f
            canvas.drawText("MAX", 36f, 31f, signText)
            signText.textSize = 22f
            canvas.drawText("t", 36f, 49f, signText)
        }
    }
    return bitmap
}

