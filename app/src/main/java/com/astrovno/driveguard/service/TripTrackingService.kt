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
import com.astrovno.driveguard.R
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
    /** When the "camera ahead" sound last played for each camera (elapsed realtime, ms). */
    private val farCameraAlertPlayedAt = mutableMapOf<String, Long>()
    private val flashCameraAlertsPlayed = mutableSetOf<String>()
    private var lastTruckRestrictionEventId: String? = null
    private var lastCameraPromptId: Long? = null
    private var lastTrafficAnnouncement = 0
    private var stopping = false
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        // The old "trip" channel was IMPORTANCE_LOW: phones put it in the collapsed "silent" section,
        // where the End trip button is hidden. A channel's importance cannot be raised after creation,
        // so a new channel is used: default importance (shown expanded with its buttons) but silent.
        runCatching { nm.deleteNotificationChannel("trip") }
        nm.createNotificationChannel(NotificationChannel(TRIP_CHANNEL, L10n.text("Активная поездка"), NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = L10n.text("Фоновое измерение скорости GPS")
            setSound(null, null); enableVibration(false); enableLights(false); setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        })
        voice = TextToSpeech(this) { voiceReady = it == TextToSpeech.SUCCESS }
        // Fallback for phones that let the user swipe the notification away without calling the
        // delete intent: while a trip is active, put the notification back if it is missing.
        scope.launch { while (isActive) {
            delay(NOTIFICATION_WATCHDOG_MS)
            if (!stopping && session.state.value.active &&
                runCatching { nm.activeNotifications.none { it.id == NOTIFICATION_ID } }.getOrDefault(false)) reshowNotification(nm)
        } }
        scope.launch { combine(session.state, session.settings) { trip, prefs -> trip to prefs }.collect { (trip,prefs) ->
            if (!trip.active) {
                gpsReadyAnnounced = false
                lastTrafficAnnouncement = trip.trafficAnnouncement
                closeCameraAlertsPlayed.clear()
                farCameraAlertPlayedAt.clear()
                flashCameraAlertsPlayed.clear()
            }
            if(trip.active) {
                if(prefs.overlayAuto && !autoShown && overlay.allowed()) { overlay.show(trip,prefs); autoShown = true }
                overlay.render(trip,prefs)
                updateNotification(nm, trip)
                val cameraEvent = trip.nearbyEvents.firstOrNull { it.type == EventType.CAMERA && AlertPolicy.allowed(it, prefs) }
                if (cameraEvent?.id != lastCameraEventId) {
                    lastCameraEventId = cameraEvent?.id
                    // A camera that drops out for a fix or two (GPS noise at the edge of the corridor)
                    // and comes back is the same alert: no second sound for it within a few minutes.
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    val lastPlayed = cameraEvent?.let { farCameraAlertPlayedAt[it.id] }
                    if (cameraEvent != null && (cameraEvent.meters ?: 0.0) > 100.0 && prefs.sound &&
                        (lastPlayed == null || nowMs - lastPlayed >= CAMERA_ALERT_REPEAT_MS)) {
                        farCameraAlertPlayedAt[cameraEvent.id] = nowMs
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
                if (trip.trafficAnnouncement != lastTrafficAnnouncement) {
                    // Traffic jam ahead / all clear (test mode): one tone, and the voice if enabled.
                    lastTrafficAnnouncement = trip.trafficAnnouncement
                    if (prefs.trafficJams && prefs.events && prefs.sound) {
                        playCameraTone()
                        if (prefs.voice && voiceReady) {
                            val jam = trip.trafficAnnouncementJam
                            voice?.language = Locale.forLanguageTag(prefs.voiceLanguage)
                            voice?.speak(when (prefs.voiceLanguage) {
                                "en" -> if (jam) "Traffic jam ahead" else "The traffic jam ahead has cleared"
                                "de" -> if (jam) "Stau voraus" else "Der Stau voraus hat sich aufgelöst"
                                else -> if (jam) "Впереди затор" else "Затор впереди рассосался"
                            }, TextToSpeech.QUEUE_ADD, null, "traffic")
                        }
                    }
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
        nm.notify(NOTIFICATION_ID, notification(trip))
    }
    private fun reshowNotification(nm: NotificationManager) {
        lastNotificationHeader = null; lastNotificationContent = null
        nm.notify(NOTIFICATION_ID, notification(session.state.value))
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
        val openIntent = Intent(this,MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val open = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this,1,Intent(this,TripTrackingService::class.java).setAction(ACTION_STOP_AND_EXIT),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // Android 14+ lets the user swipe away even a foreground-service notification. The delete
        // intent tells the service, which posts it again straight away.
        val reshow = PendingIntent.getService(this,2,Intent(this,TripTrackingService::class.java).setAction(ACTION_RESHOW),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val promptId = trip.cameraPromptId
        val (title, content) = notificationText(trip)
        val builder = NotificationCompat.Builder(this,TRIP_CHANNEL).setSmallIcon(com.astrovno.driveguard.R.drawable.ic_notification)
            .setContentTitle(title).setContentText(content).setContentIntent(open).setDeleteIntent(reshow)
            .setOngoing(true).setAutoCancel(false).setOnlyAlertOnce(true).setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION).setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(R.drawable.ic_notification,L10n.text("Завершить поездку"),stop)
        if (trip.active && trip.startedAt > 0L) builder.setShowWhen(true).setUsesChronometer(true).setWhen(trip.startedAt)
        if(promptId != null) {
            val yes = PendingIntent.getService(this, (promptId * 2).toInt(), Intent(this,TripTrackingService::class.java).setAction("CAMERA_YES:$promptId"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val no = PendingIntent.getService(this, (promptId * 2 + 1).toInt(), Intent(this,TripTrackingService::class.java).setAction("CAMERA_NO:$promptId"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(0,L10n.text("Есть сейчас"),yes).addAction(0,L10n.text("Нет · удалить"),no)
        }
        return builder.build().apply { flags = flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cameraAction = intent?.action?.let { Regex("^CAMERA_(YES|NO):(\\d+)$").matchEntire(it) }
        if(cameraAction != null) {
            val cameraId = cameraAction.groupValues[2].toLongOrNull()
            if(cameraId != null) session.confirmCameraPresence(cameraId, cameraAction.groupValues[1] == "YES")
            return START_NOT_STICKY
        }
        if(intent?.action == ACTION_RESHOW) {
            if(!stopping && session.state.value.active) reshowNotification(getSystemService(NotificationManager::class.java))
            return START_NOT_STICKY
        }
        if(intent?.action == "STOP") {
            // End trip inside the app: save the trip and stop the service, the app stays open.
            stopping = true; overlay.hide()
            session.stop { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
            return START_NOT_STICKY
        }
        if(intent?.action == ACTION_STOP_AND_EXIT) {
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
            ServiceCompat.startForeground(this,NOTIFICATION_ID,notification(session.state.value), if(Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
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
private const val NOTIFICATION_WATCHDOG_MS = 5_000L
private const val NOTIFICATION_ID = 1001
private const val TRIP_CHANNEL = "trip_active"
private const val ACTION_RESHOW = "RESHOW_NOTIFICATION"
private const val ACTION_STOP_AND_EXIT = "STOP_AND_EXIT"
private const val CAMERA_ALERT_REPEAT_MS = 3 * 60_000L
