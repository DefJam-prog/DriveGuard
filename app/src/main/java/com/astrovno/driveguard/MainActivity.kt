package com.astrovno.driveguard
import com.astrovno.driveguard.core.L10n

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.media.*
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.*
import com.astrovno.driveguard.domain.*
import com.astrovno.driveguard.service.*
import com.astrovno.driveguard.ui.*
import com.astrovno.driveguard.ui.components.*
import com.astrovno.driveguard.ui.screens.*
import com.astrovno.driveguard.ui.theme.*
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.delay

@AndroidEntryPoint class MainActivity : ComponentActivity() {
    private val model: DriveGuardViewModel by viewModels()
    @Inject lateinit var overlay: OverlayController
    private val floatingWindowAction = MutableStateFlow<String?>(null)
    private var tts: TextToSpeech? = null
    private var voiceReady = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.rgb(8,15,22)))
        if(Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        // The screen stays on while DriveGuard is open in the foreground (the flag has no effect once it is hidden).
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        floatingWindowAction.value = intent?.getStringExtra(FloatingWindowIntent.EXTRA_ACTION)
        setContent {
            val themeSettings by model.settings.collectAsStateWithLifecycle()
            SideEffect {
                enableEdgeToEdge(
                    statusBarStyle = if (themeSettings.lightTheme) androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                        else androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
                    navigationBarStyle = if (themeSettings.lightTheme) androidx.activity.SystemBarStyle.light(android.graphics.Color.rgb(241, 246, 248), android.graphics.Color.rgb(241, 246, 248))
                        else androidx.activity.SystemBarStyle.dark(android.graphics.Color.rgb(8, 15, 22))
                )
            }
            DriveGuardTheme(themeSettings.lightTheme) {
                DriveGuardApp(model, overlay, ::testVoice, floatingWindowAction, ::consumeFloatingWindowAction)
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        floatingWindowAction.value = intent.getStringExtra(FloatingWindowIntent.EXTRA_ACTION)
    }
    private fun consumeFloatingWindowAction() {
        floatingWindowAction.value = null
        intent?.removeExtra(FloatingWindowIntent.EXTRA_ACTION)
    }
    private fun testVoice() {
        val prefs = model.settings.value
        if(prefs.sound) { val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION,65); tone.startTone(ToneGenerator.TONE_PROP_BEEP,180); Handler(Looper.getMainLooper()).postDelayed({ tone.release() },300) }
        fun speak() {
            val result = tts?.setLanguage(Locale.forLanguageTag(prefs.voiceLanguage))
            if(result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) model.session.error(L10n.text("Для выбранного языка установите голос в настройках синтеза речи Android"))
            else tts?.speak(when(prefs.voiceLanguage) { "en" -> "DriveGuard. Voice notifications are ready"; "de" -> "DriveGuard. Sprachhinweise sind bereit"; else -> "Драйв Гард. Голосовые уведомления готовы" },TextToSpeech.QUEUE_FLUSH,null,"test")
        }
        if(tts == null) tts = TextToSpeech(this) { status -> voiceReady = status == TextToSpeech.SUCCESS; if(voiceReady) speak() else model.session.error(L10n.text("Синтез речи недоступен")) }
        else if(voiceReady) speak()
    }
    override fun onDestroy() { tts?.stop(); tts?.shutdown(); super.onDestroy() }
}

@Composable fun DriveGuardApp(vm: DriveGuardViewModel, overlay: OverlayController, testVoice: () -> Unit, floatingActions: kotlinx.coroutines.flow.StateFlow<String?>, consumeFloatingAction: () -> Unit) {
    val trip by vm.trip.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val serverOnline by vm.serverOnline.collectAsStateWithLifecycle()
    val roadTemperature by vm.roadTemperature.collectAsStateWithLifecycle()
    val trips by vm.trips.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val events by vm.events.collectAsStateWithLifecycle()
    val cameras by vm.cameras.collectAsStateWithLifecycle()
    val cameraCount by vm.cameraCount.collectAsStateWithLifecycle()
    val truckRestrictions by vm.truckRestrictions.collectAsStateWithLifecycle()
    val overlayVisible by overlay.visible.collectAsStateWithLifecycle()
    val floatingAction by floatingActions.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val nav = rememberNavController()
    val backEntry by nav.currentBackStackEntryAsState()
    val route = backEntry?.destination?.route ?: "trip"
    var menu by remember { mutableStateOf(false) }
    var stopConfirm by remember { mutableStateOf(false) }
    var permissionInfo by remember { mutableStateOf(false) }
    var overlayInfo by remember { mutableStateOf(false) }
    var pendingDemo by rememberSaveable { mutableStateOf(false) }
    var visualDemo by rememberSaveable { mutableStateOf(false) }
    var demoElapsedMillis by remember { mutableLongStateOf(0L) }
    LaunchedEffect(visualDemo) {
        if (visualDemo) {
            val started = android.os.SystemClock.elapsedRealtime()
            while (true) {
                demoElapsedMillis = android.os.SystemClock.elapsedRealtime() - started
                delay(100)
            }
        } else demoElapsedMillis = 0L
    }
    val displayTrip = if (visualDemo) FakeRepository.trip.copy(
        speedMps = 100f / 3.6f,
        elapsedSeconds = demoElapsedMillis / 1000,
        distanceMeters = demoElapsedMillis / 1000.0 * (100.0 / 3.6),
        event = null
    ) else trip
    var autoStartAttempted by rememberSaveable { mutableStateOf(false) }
    fun navigate(destination: String) {
        if(destination == "trip") {
            if(!nav.popBackStack("trip", false)) nav.navigate("trip") { launchSingleTop = true }
        } else nav.navigate(destination) {
            launchSingleTop = true
            if(destination == "map" || destination == "history") popUpTo("trip")
        }
        menu = false
    }
    LaunchedEffect(floatingAction, route) { if (floatingAction != null && route != "trip") navigate("trip") }
    fun startService(demo: Boolean) {
        if(trip.active) { vm.session.error(L10n.text("Сначала завершите текущую поездку")); return }
        try { ContextCompat.startForegroundService(context, Intent(context,TripTrackingService::class.java).putExtra("demo", demo)) }
        catch(e: RuntimeException) { vm.session.error(L10n.text("Запуск поездки недоступен: {0}", e.localizedMessage)) }
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { /* foreground notification remains in system task manager if denied */ }
    val location = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if(result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            startService(pendingDemo)
            if(Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else permissionInfo = true
    }
    fun start(demo: Boolean = false) {
        pendingDemo = demo
        if(ContextCompat.checkSelfPermission(context,Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) location.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        else { startService(demo); if(Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }
    LaunchedEffect(settings.initialized, settings.autoStartOnLaunch, trip.active) {
        if (settings.initialized && settings.autoStartOnLaunch && !trip.active && !autoStartAttempted) {
            autoStartAttempted = true
            start(false)
        }
    }
    LaunchedEffect(settings.initialized, settings.autoStartOnLaunch) {
        if (settings.initialized && !settings.autoStartOnLaunch) autoStartAttempted = true
    }
    val overlayPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if(overlay.allowed()) overlay.show(vm.trip.value, vm.settings.value) else vm.session.error(L10n.text("Разрешение «Поверх других приложений» не выдано. Окно выключено."))
    }
    fun toggleOverlay() {
        if(overlayVisible) overlay.hide()
        else if(!trip.active) vm.session.error(L10n.text("Сначала начните поездку"))
        else if(overlay.allowed()) overlay.show(trip,settings)
        else overlayInfo = true
    }
    val topTitle = when { route == "history" -> L10n.text("История"); route.startsWith("settings") -> L10n.text("Настройки"); route.startsWith("details") -> L10n.text("Поездка"); else -> "DriveGuard" }
    var topEdgeCues by remember { mutableStateOf(emptyList<androidx.compose.ui.graphics.Color>()) }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    DriveGuardScaffold(top = {
        // The "camera ahead" glow sits behind the header's title and icons.
        Box(Modifier.background(DG.Background)) {
            TopEdgeGlow(if (route == "trip") topEdgeCues else emptyList(), top = statusBarTop, modifier = Modifier.matchParentSize())
            DriveGuardTopBar(topTitle, back = route.startsWith("settings") || route.startsWith("details"), onMenu = { if(route.startsWith("settings") || route.startsWith("details")) nav.popBackStack() else menu = true }, onSettings = if(route.startsWith("settings")) null else { { navigate("settings") } }, containerColor = androidx.compose.ui.graphics.Color.Transparent)
        }
    },
        bottom = { if(route == "map" || route == "history") DriveGuardBottomNavigation(route, ::navigate) }) { padding ->
        val duration = if(settings.reduceMotion) 0 else 200
        NavHost(nav, startDestination = "trip", modifier = Modifier.padding(padding), enterTransition = { fadeIn(tween(duration)) }, exitTransition = { fadeOut(tween(duration)) }) {
            composable("trip") { TripDashboardScreen(displayTrip,settings,cameras,truckRestrictions, onTrip = { if(visualDemo) visualDemo = false else if(trip.active) stopConfirm = true else start() }, onMap = { navigate("map") }, onSound = { vm.set("sound",!settings.sound) }, onAddCamera = vm::addCamera, onDeleteCamera = vm::deleteCamera, onConfirmCamera = vm::confirmCamera, onGermanyMode = { vm.set("germanyMode",it) }, onTruckMode = { vm.set("truck",it) }, onLightTheme = { vm.set("lightTheme",it) }, overlayVisible = overlayVisible, onToggleOverlay = ::toggleOverlay, onCameraApproach = overlay::setCameraApproachAlert, floatingAction = floatingAction, onFloatingActionHandled = consumeFloatingAction, onAddRestriction = vm::addTruckRestriction, onDeleteRestriction = vm::deleteTruckRestriction, onTopEdgeCues = { topEdgeCues = it }, onCameraApproachDetails = { d, l, t -> overlay.setCameraApproachDetails(d, l, t) }, cameraCount = cameraCount, serverOnline = serverOnline, roadTemperature = roadTemperature, onReportMissingCamera = vm::reportMissingCamera) }
            composable("map") {
                // The OSM snapshot can contain hundreds of thousands of rows. Subscribe to
                // its location-bounded query only while the map screen is actually visible;
                // collecting it from the app root made GPS cell changes recompose the driving UI.
                val osmTruckRestrictions by vm.osmTruckRestrictions.collectAsStateWithLifecycle()
                val mapTruckRestrictions = remember(truckRestrictions, osmTruckRestrictions) {
                    truckRestrictions + osmTruckRestrictions
                }
                // All cameras in the database: points in the visible area when zoomed in,
                // SQL grid clusters when zoomed out (see DriveGuardViewModel.mapCameras).
                val mapCameras by vm.mapCameras.collectAsStateWithLifecycle()
                // Traffic heatmap (test mode): empty on every phone except the server's master device.
                val trafficCells by vm.trafficHeatmap.collectAsStateWithLifecycle()
                MapScreen(
                trip, settings, mapCameras.cameras, mapTruckRestrictions,
                cameraClusters = mapCameras.clusters,
                trafficCells = trafficCells,
                onViewportChanged = vm::setMapViewport,
                consent = { vm.set("mapConsent", true) },
                addCamera = { latitude, longitude, type, direction, limit ->
                    if (!trip.active) vm.addCamera(latitude, longitude, type, direction, limit)
                },
                addRestriction = { latitude, longitude, type, value ->
                    if (!trip.active) vm.addTruckRestriction(latitude, longitude, type, value)
                },
                moveCamera = vm::moveCamera, moveRestriction = vm::moveTruckRestriction,
                editCamera = vm::editCamera, editRestriction = vm::editTruckRestriction,
                deleteCamera = { if (!trip.active) vm.deleteCamera(it) },
                deleteRestriction = { if (!trip.active) vm.deleteTruckRestriction(it) }
            ) }
            composable("history") { HistoryScreen(trips,events,history,settings,{ navigate("details/$it") }, vm::clear) }
            composable("details/{id}") { entry ->
                val id = entry.arguments?.getString("id")?.toLongOrNull() ?: 0
                val points by remember(id) { vm.track(id) }.collectAsStateWithLifecycle(emptyList())
                TripDetailsScreen(trips.find { it.id == id },points,settings.unit) { vm.delete(id); nav.popBackStack() }
            }
            fun androidx.navigation.NavGraphBuilder.settingsPage(path: String) {
                composable(path) { entry -> SettingsScreen(settings,entry.arguments?.getString("section"), { navigate("settings/$it") },
                    { k,v -> vm.set(k,v) }, { k,v -> vm.set(k,v) }, { k,v -> vm.set(k,v) }, { k,v -> vm.set(k,v) },
                    overlayVisible, ::toggleOverlay, overlay::resetPosition, testVoice, vm::clear, { visualDemo = !visualDemo; navigate("trip") }, vm::deviceId) }
            }
            settingsPage("settings"); settingsPage("settings/{section}")
        }
    }
    if(menu) AlertDialog(onDismissRequest = { menu = false }, title = { Text("DriveGuard") }, text = { Column {
        listOf(L10n.text("Поездка") to "trip", L10n.text("Карта") to "map", L10n.text("История") to "history", L10n.text("Настройки") to "settings", L10n.text("Плавающее окно") to "settings/overlay").forEach { (title,destination) -> TextButton(onClick = { navigate(destination) }, Modifier.fillMaxWidth()) { Text(title) } }
    } }, confirmButton = { TextButton(onClick = { menu = false }) { Text(L10n.text("Закрыть")) } })
    if(stopConfirm) AlertDialog(onDismissRequest = { stopConfirm = false }, title = { Text(L10n.text("Завершить поездку?")) }, text = { Text(if(settings.history) L10n.text("Поездка будет сохранена в истории.") else L10n.text("Сохранение истории выключено. Данные этой поездки будут потеряны.")) }, confirmButton = { TextButton(onClick = { stopConfirm = false; context.startService(Intent(context,TripTrackingService::class.java).setAction("STOP")) }) { Text(L10n.text("Завершить")) } }, dismissButton = { TextButton(onClick = { stopConfirm = false }) { Text(L10n.text("Продолжить")) } })
    if(permissionInfo) AlertDialog(onDismissRequest = { permissionInfo = false }, title = { Text(L10n.text("Нужна точная геолокация")) }, text = { Text(L10n.text("GPS используется только во время поездки для измерения скорости. В разрешениях выберите точное местоположение. Если запрос больше не появляется, откройте настройки приложения.")) }, confirmButton = { TextButton(onClick = { permissionInfo = false; context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }) { Text(L10n.text("Настройки Android")) } }, dismissButton = { TextButton(onClick = { permissionInfo = false }) { Text(L10n.text("Закрыть")) } })
    if(overlayInfo) AlertDialog(onDismissRequest = { overlayInfo = false }, title = { Text(L10n.text("Поверх других приложений")) }, text = { Text(L10n.text("Разрешите DriveGuard показывать компактную скорость поверх навигации. Окно можно скрыть нажатием; при завершении поездки оно закроется.")) }, confirmButton = { TextButton(onClick = { overlayInfo = false; overlayPermission.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:${context.packageName}"))) }) { Text(L10n.text("Открыть разрешение")) } }, dismissButton = { TextButton(onClick = { overlayInfo = false }) { Text(L10n.text("Отмена")) } })
    trip.error?.let { error -> AlertDialog(onDismissRequest = vm.session::clearError, title = { Text("DriveGuard") }, text = { Text(error) }, confirmButton = { TextButton(onClick = vm.session::clearError) { Text(L10n.text("Понятно")) } }, dismissButton = { if(trip.quality.status == GpsStatus.DISABLED) TextButton(onClick = { vm.session.clearError(); context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }) { Text(L10n.text("Включить GPS")) } }) }
}
