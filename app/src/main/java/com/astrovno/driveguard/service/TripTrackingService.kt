package com.astrovno.driveguard.service
import com.astrovno.driveguard.core.L10n
import com.astrovno.driveguard.core.CameraAlertSound

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.*
import android.os.*
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.astrovno.driveguard.MainActivity
import com.astrovno.driveguard.domain.*
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.Locale

@AndroidEntryPoint class TripTrackingService : Service() {
    @Inject lateinit var session: TripSessionManager
    @Inject lateinit var overlay: OverlayController
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var voice: TextToSpeech? = null
    private var voiceReady = false
    private var lastAlert = 0L
    private var autoShown = false
    private var gpsReadyAnnounced = false
    private var lastCameraEventId: String? = null
    private val closeCameraAlertsPlayed = mutableSetOf<String>()
    private val flashCameraAlertsPlayed = mutableSetOf<String>()
    private var lastTruckRestrictionEventId: String? = null
    private var lastCameraPromptId: Long? = null
    private var stopping = false
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("trip", L10n.text("Активная поездка"), NotificationManager.IMPORTANCE_LOW).apply { description = L10n.text("Фоновое измерение скорости GPS") })
        voice = TextToSpeech(this) { voiceReady = it == TextToSpeech.SUCCESS }
        scope.launch { combine(session.state, session.settings) { trip, prefs -> trip to prefs }.collect { (trip,prefs) ->
            if (!trip.active) {
                gpsReadyAnnounced = false
                closeCameraAlertsPlayed.clear()
                flashCameraAlertsPlayed.clear()
            }
            if(trip.active) {
                if(prefs.overlayAuto && !autoShown && overlay.allowed()) { overlay.show(trip,prefs); autoShown = true }
                overlay.render(trip,prefs)
                updateNotification(nm, trip)
                val cameraEvent = trip.nearbyEvents.firstOrNull { it.type == EventType.CAMERA && AlertPolicy.allowed(it, prefs) }
                if (cameraEvent?.id != lastCameraEventId) {
                    lastCameraEventId = cameraEvent?.id
                    if (cameraEvent != null && (cameraEvent.meters ?: 0.0) > 100.0 && prefs.sound) {
                        CameraAlertSound.play(this@TripTrackingService)
                    }
                }
                if (cameraEvent != null && (cameraEvent.meters ?: Double.MAX_VALUE) > 20.0 &&
                    (cameraEvent.meters ?: Double.MAX_VALUE) <= 100.0 &&
                    prefs.sound && closeCameraAlertsPlayed.add(cameraEvent.id)) {
                    CameraAlertSound.playAt100Meters(this@TripTrackingService)
                }
                if (cameraEvent != null && (cameraEvent.meters ?: Double.MAX_VALUE) <= 20.0 &&
                    prefs.sound && flashCameraAlertsPlayed.add(cameraEvent.id)) {
                    CameraAlertSound.playAtFlash(this@TripTrackingService)
                }
                val truckRestrictionEvent = trip.event?.takeIf { it.type == EventType.BRIDGE_HEIGHT || it.type == EventType.WEIGHT_LIMIT }
                if (truckRestrictionEvent?.id != lastTruckRestrictionEventId) {
                    lastTruckRestrictionEventId = truckRestrictionEvent?.id
                    if (truckRestrictionEvent != null && prefs.sound) playCameraTone()
                }
                if (trip.cameraPromptId != lastCameraPromptId) {
                    lastCameraPromptId = trip.cameraPromptId
                    if (trip.cameraPromptId != null && cameraEvent == null && prefs.sound) playCameraTone()
                }
                if (!trip.demo && prefs.initialized && trip.quality.status == GpsStatus.AVAILABLE && !gpsReadyAnnounced) {
                    gpsReadyAnnounced = true
                    if (prefs.sound && prefs.gpsReadyChime) {
                        val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60)
                        tone.startTone(ToneGenerator.TONE_PROP_ACK, 260)
                        scope.launch { delay(350); tone.release() }
                    }
                }
                val speed = (trip.speedMps ?: 0f) * 3.6f
                if(prefs.speedThresholdKmh > 0 && speed > prefs.speedThresholdKmh && SystemClock.elapsedRealtime() - lastAlert > 30_000) {
                    lastAlert = SystemClock.elapsedRealtime()
                    if(prefs.sound) {
                        val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 65); tone.startTone(ToneGenerator.TONE_PROP_BEEP, 180); scope.launch { delay(250); tone.release() }
                        if(prefs.voice && voiceReady) { voice?.language = Locale.forLanguageTag(prefs.voiceLanguage); voice?.speak(when(prefs.voiceLanguage) { "en" -> "Your speed threshold is exceeded"; "de" -> "Ihre Geschwindigkeitsschwelle ist überschritten"; else -> "Превышен ваш порог скорости" }, TextToSpeech.QUEUE_FLUSH, null, "threshold") }
                    }
                    if(prefs.vibration > 0) { val vibrator = getSystemService(Vibrator::class.java); if(vibrator.hasVibrator()) vibrator.vibrate(VibrationEffect.createOneShot(180, listOf(1,60,140,255)[prefs.vibration.coerceIn(1,3)])) }
                }
            } else overlay.hide()
        } }
    }
    private var lastNotificationHeader: String? = null
    private var lastNotificationContent: String? = null
    private var lastNotificationAt = 0L
    /**
     * Re-posting the notification is a binder call plus PendingIntent creation on the main
     * thread. Previously it ran on every state emission (each second and each GPS fix). Now the
     * trip duration is shown by the system chronometer, and the notification is re-posted only
     * when its text changes, with speed-only changes limited to one every 2 seconds.
     */
    private fun updateNotification(nm: NotificationManager, trip: TripDashboardUiState) {
        val text = notificationText(trip)
        val header = "${text.first}|${trip.cameraPromptId}|${trip.startedAt}"
        val now = SystemClock.elapsedRealtime()
        if (header == lastNotificationHeader) {
            if (text.second == lastNotificationContent || now - lastNotificationAt < NOTIFICATION_MIN_INTERVAL_MS) return
        }
        lastNotificationHeader = header
        lastNotificationContent = text.second
        lastNotificationAt = now
        nm.notify(1001, notification(trip))
    }
    private fun notificationText(trip: TripDashboardUiState): Pair<String, String> {
        val promptId = trip.cameraPromptId
        val title = when {
            promptId != null -> L10n.text("Мобильная камера рядом")
            trip.demo -> L10n.text("DriveGuard · демонстрация")
            else -> L10n.text("DriveGuard · поездка")
        }
        val content = if(promptId != null) L10n.text("Камера сейчас на месте? Выберите действие.")
            else "${Format.speed(trip.speedMps,session.settings.value.unit)} ${session.settings.value.unit.label}"
        return title to content
    }
    private fun notification(trip: TripDashboardUiState): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this,MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this,1,Intent(this,TripTrackingService::class.java).setAction("STOP"),PendingIntent.FLAG_IMMUTABLE)
        val promptId = trip.cameraPromptId
        val (title, content) = notificationText(trip)
        val builder = NotificationCompat.Builder(this,"trip").setSmallIcon(com.astrovno.driveguard.R.drawable.ic_notification)
            .setContentTitle(title).setContentText(content).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(0,L10n.text("Завершить поездку"),stop)
        if (trip.active && trip.startedAt > 0L) builder.setShowWhen(true).setUsesChronometer(true).setWhen(trip.startedAt)
        if(promptId != null) {
            val yes = PendingIntent.getService(this, (promptId * 2).toInt(), Intent(this,TripTrackingService::class.java).setAction("CAMERA_YES:$promptId"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val no = PendingIntent.getService(this, (promptId * 2 + 1).toInt(), Intent(this,TripTrackingService::class.java).setAction("CAMERA_NO:$promptId"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(0,L10n.text("Есть сейчас"),yes).addAction(0,L10n.text("Нет · удалить"),no)
        }
        return builder.build()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cameraAction = intent?.action?.let { Regex("^CAMERA_(YES|NO):(\\d+)$").matchEntire(it) }
        if(cameraAction != null) {
            val cameraId = cameraAction.groupValues[2].toLongOrNull()
            if(cameraId != null) session.confirmCameraPresence(cameraId, cameraAction.groupValues[1] == "YES")
            return START_NOT_STICKY
        }
        if(intent?.action == "STOP") {
            // "Завершить поездку" in the notification: save the trip, then close the whole app.
            stopping = true; overlay.hide()
            session.stop {
                stopForeground(STOP_FOREGROUND_REMOVE)
                runCatching { getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() } }
                stopSelf()
                scope.launch { delay(500); android.os.Process.killProcess(android.os.Process.myPid()) }
            }
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(this,1001,notification(session.state.value), if(Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
            session.start(intent?.getBooleanExtra("demo", false) == true)
            scope.launch { delay(1500); if(!session.state.value.active) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } }
        } catch(e: RuntimeException) { session.error(L10n.text("Не удалось запустить GPS-службу: {0}", e.localizedMessage)); stopSelf() }
        return START_NOT_STICKY
    }
    private fun playCameraTone() {
        val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70)
        tone.startTone(ToneGenerator.TONE_PROP_ACK, 300)
        scope.launch { delay(400); tone.release() }
    }
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); overlay.constrain() }
    override fun onDestroy() { overlay.hide(); if(!stopping) session.stop(); scope.cancel(); voice?.stop(); voice?.shutdown(); super.onDestroy() }
    override fun onBind(intent: Intent?) = null
}

private const val NOTIFICATION_MIN_INTERVAL_MS = 2_000L