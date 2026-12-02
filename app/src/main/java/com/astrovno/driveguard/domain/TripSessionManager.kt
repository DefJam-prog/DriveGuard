package com.astrovno.driveguard.domain
import com.astrovno.driveguard.core.L10n

import android.location.Location
import android.os.SystemClock
import com.astrovno.driveguard.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

@Singleton class TripSessionManager @Inject constructor(private val location: LocationRepository, private val preferences: SettingsRepository, private val history: HistoryRepository, private val roadData: RoadDataRepository, private val cameraRepository: SpeedCameraRepository, private val restrictionRepository: TruckRestrictionRepository, private val osmRestrictionRepository: OsmTruckRestrictionRepository, private val cameraSync: CameraSyncClient) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Mutex()
    private val mutable = MutableStateFlow(TripDashboardUiState())
    val state = mutable.asStateFlow()
    private val cameraRows = MutableStateFlow<List<SpeedCameraEntity>>(emptyList())
    private val restrictionRows = MutableStateFlow<List<TruckRestrictionEntity>>(emptyList())
    private val cameraAlertsReported = mutableSetOf<Long>()
    private var lastCameraFix: Fix? = null
    private var previousCameraFix: Fix? = null
    val settings = preferences.settings.onEach { L10n.language = if(it.language == "en") "en" else "ru" }.stateIn(scope, SharingStarted.Eagerly, SettingsUiState())
    private var ticker: Job? = null
    private var collector: Job? = null
    private var roadLookup: Job? = null
    private var sharedCameraSync: Job? = null
    private var sharedCameraSyncAt = 0L
    private var tripId: Long? = null
    // Traffic jams (test mode), see TrafficJams.kt and server/src/traffic.js.
    private val trafficSampler = TrafficSampler()
    private val trafficTracker = TrafficJamTracker()
    private var trafficJob: Job? = null
    private var trafficAnswerAt = 0L
    private var previous: Fix? = null
    private var startedElapsed = 0L
    private var trackAt = 0L
    private val ready = scope.async(Dispatchers.IO) {
        runCatching { history.dao.recoverInterrupted() }.onFailure { error(L10n.text("Не удалось восстановить историю: {0}", it.localizedMessage)) }
    }
    init {
        scope.launch {
            ready.await()
            preferences.settings.map { it.retentionDays }.distinctUntilChanged().collect { days ->
                if(days > 0) runCatching { history.dao.expire(System.currentTimeMillis() - days * 86_400_000L) }
                    .onFailure { error(L10n.text("Не удалось применить срок хранения истории")) }
            }
        }
        scope.launch {
            settings.map { it.roadDataConsent }.distinctUntilChanged().collect { enabled ->
                if (!enabled) {
                    roadLookup?.cancel()
                    roadLookup = null
                    val localEvents = state.value.nearbyEvents.filter(::isLocalRestrictionEvent)
                    mutable.update { it.copy(limitKmh = null, event = localEvents.firstOrNull { event -> AlertPolicy.allowed(event, settings.value) }, nearbyEvents = localEvents) }
                    roadData.reset()
                }
            }
        }
        scope.launch {
            // Only cameras within ±5 km of the position are kept in memory; the query is
            // re-run after the car has moved ~1.5 km from the previous query centre.
            state.map { it.location?.let { fix -> fix.latitude to fix.longitude } }
                .filterNotNull()
                .cameraQueryCentres()
                .flatMapLatest { (lat, lon) -> cameraRepository.around(lat, lon) }
                .collect { rows ->
                val now = System.currentTimeMillis()
                cameraRows.value = rows.filter { it.expiresAt == null || it.expiresAt > now }
                val liveIds = cameraRows.value.mapTo(mutableSetOf()) { it.id }
                cameraAlertsReported.retainAll(liveIds)
                mutable.update { state -> state.copy(cameraPromptId = state.cameraPromptId?.takeIf(liveIds::contains)) }
                val current = state.value.location
                if (state.value.active && current != null) updateLocalWarnings(current)
            }
        }
        scope.launch {
            restrictionRepository.restrictions.collect { rows ->
                restrictionRows.value = rows
                val current = state.value.location
                if (state.value.active && current != null) updateLocalWarnings(current)
            }
        }
        scope.launch {
            settings.map { listOf(it.truck, it.germanyMode, it.events) }.distinctUntilChanged().collect {
                val current = state.value.location
                if (state.value.active && current != null) updateLocalWarnings(current)
            }
        }
        scope.launch {
            settings.map { it.germanyMode }.distinctUntilChanged().collect { germany ->
                if (germany) {
                    cameraAlertsReported.clear()
                    mutable.update { it.copy(cameraPromptId = null) }
                }
            }
        }
    }
    fun error(message: String) { mutable.update { it.copy(error = message) } }
    fun clearError() { mutable.update { it.copy(error = null) } }
    fun start(demo: Boolean = false) { scope.launch { lock.withLock {
        if(state.value.active || state.value.saving) return@withLock
        ready.await()
        if(!demo && !location.permitted()) { mutable.value = TripDashboardUiState(quality = LocationQualityUiModel(GpsStatus.DENIED), error = L10n.text("Разрешите точную геолокацию для измерения скорости")); return@withLock }
        if(!demo && !location.enabled()) { mutable.value = TripDashboardUiState(quality = LocationQualityUiModel(GpsStatus.DISABLED), error = L10n.text("Включите геолокацию в настройках Android")); return@withLock }
        val now = System.currentTimeMillis()
        startedElapsed = SystemClock.elapsedRealtime(); previous = null; trackAt = 0
        cameraAlertsReported.clear()
        lastCameraFix = null; previousCameraFix = null
        resetTraffic()
        sharedCameraSyncAt = 0L
        roadLookup?.cancel(); roadLookup = null
        if (!demo) roadData.reset()
        mutable.value = if(demo) FakeRepository.trip.copy(startedAt = now, elapsedSeconds = 0, distanceMeters = 0.0) else TripDashboardUiState(active = true, startedAt = now, quality = LocationQualityUiModel(GpsStatus.SEARCHING))
        try {
            val prefs = settings.value
            if(prefs.retentionDays > 0) history.dao.expire(now - prefs.retentionDays * 86_400_000L)
            tripId = if(prefs.history) history.dao.insert(entity()) else null
            if(demo && prefs.eventLog) history.dao.insert(EventEntity(tripId = tripId, title = L10n.text("Демонстрационные дорожные работы"), time = now, source = L10n.text("Демо"), details = L10n.text("Тестовое событие, не дорожные данные"), demo = true))
        } catch(e: Exception) { error(L10n.text("История недоступна: {0}", e.localizedMessage)) }
        if(!demo) collector = scope.launch { location.fixes().catch { error("GPS: ${it.localizedMessage}") }.collect { receive(it) } }
        ticker = scope.launch {
            while(isActive && state.value.active) {
                delay(1000)
                val s = state.value
                val seconds = (SystemClock.elapsedRealtime() - startedElapsed) / 1000
                val quality = when {
                    s.demo -> s.quality
                    !location.permitted() -> LocationQualityUiModel(GpsStatus.DENIED, stale = s.location != null)
                    !location.enabled() -> LocationQualityUiModel(GpsStatus.DISABLED, stale = s.location != null)
                    s.location == null -> LocationQualityUiModel(GpsStatus.SEARCHING)
                    !TrackingRules.reliable(s.location, SystemClock.elapsedRealtimeNanos()) -> LocationQualityUiModel(GpsStatus.UNAVAILABLE, s.location.accuracy, true)
                    else -> s.quality
                }
                mutable.update { it.copy(elapsedSeconds = seconds, quality = quality, speedMps = if(quality.status == GpsStatus.AVAILABLE) it.speedMps else null,
                    distanceMeters = if(s.demo) seconds * (87.0 / 3.6) else it.distanceMeters) }
                if(seconds % 5 == 0L) checkpoint()
            }
        }
    } } }
    private suspend fun receive(fix: Fix) {
        if(!state.value.active || !TrackingRules.reliable(fix, SystemClock.elapsedRealtimeNanos())) return
        val old = previous
        val results = FloatArray(1)
        var delta = 0.0
        if(old != null) {
            Location.distanceBetween(old.latitude, old.longitude, fix.latitude, fix.longitude, results)
            val seconds = (fix.elapsedNanos - old.elapsedNanos) / 1e9f
            if(TrackingRules.acceptSegment(results[0], seconds, maxOf(old.accuracy, fix.accuracy)) && (fix.speedMps ?: 1f) > .5f) delta = results[0].toDouble()
        }
        previous = fix
        mutable.update { it.copy(speedMps = fix.speedMps, maxSpeedMps = maxOf(it.maxSpeedMps, fix.speedMps ?: 0f), location = fix,
            distanceMeters = it.distanceMeters + delta, quality = LocationQualityUiModel(GpsStatus.AVAILABLE, fix.accuracy)) }
        updateLocalWarnings(fix)
        maybeSendTrafficSample(fix)
        // Shared temporary cameras: at trip start and then every few minutes.
        val wallNow = System.currentTimeMillis()
        if (settings.value.cameraSync && sharedCameraSync?.isActive != true && wallNow - sharedCameraSyncAt >= SHARED_CAMERA_SYNC_INTERVAL_MS) {
            sharedCameraSyncAt = wallNow
            sharedCameraSync = scope.launch {
                runCatching { cameraRepository.syncShared(fix.latitude, fix.longitude) }
                    .onFailure { android.util.Log.w("DriveGuard", "Shared camera sync failed", it) }
            }
        }
        if (settings.value.roadDataConsent && roadLookup?.isActive != true) {
            roadLookup = scope.launch {
                val snapshot = runCatching { roadData.lookup(fix) }.getOrNull()
                if (snapshot != null && settings.value.roadDataConsent && state.value.active) {
                    val current = state.value.location
                    if (current != null) {
                        val moved = FloatArray(1)
                        Location.distanceBetween(fix.latitude, fix.longitude, current.latitude, current.longitude, moved)
                        if (moved[0] <= 250f) {
                            val localEvents = state.value.nearbyEvents.filter(::isLocalRestrictionEvent)
                            val allEvents = (snapshot.events + localEvents).sortedBy { it.meters ?: Double.MAX_VALUE }
                            val visibleEvent = allEvents.firstOrNull { AlertPolicy.allowed(it, settings.value) }
                            mutable.update { it.copy(limitKmh = snapshot.limitKmh, nearbyEvents = allEvents, event = visibleEvent) }
                        }
                    }
                }
                if (settings.value.roadDataConsent && state.value.active) {
                    // Share the public Overpass endpoint sequentially with road lookups.
                    runCatching { cameraRepository.syncOsmNear(fix.latitude, fix.longitude) }
                }
            }
        } else if (!settings.value.roadDataConsent) {
            val localEvents = state.value.nearbyEvents.filter(::isLocalRestrictionEvent)
            val visible = localEvents.firstOrNull { AlertPolicy.allowed(it, settings.value) }
            mutable.update { it.copy(limitKmh = null, nearbyEvents = localEvents, event = visible) }
        }
        val id = tripId
        if(id != null && settings.value.history && settings.value.track && fix.time - trackAt >= 5000) {
            trackAt = fix.time
            try { history.dao.insert(TrackPoint(tripId = id, latitude = fix.latitude, longitude = fix.longitude, time = fix.time)) }
            catch(e: Exception) { error(L10n.text("Не удалось сохранить трек")) }
        }
    }
    private suspend fun updateLocalWarnings(fix: Fix) {
        val prefs = settings.value
        val cameraEnabled = !prefs.germanyMode && prefs.events
        val truckEnabled = prefs.truck && prefs.events
        var promptId = state.value.cameraPromptId.takeIf { cameraEnabled }
        val now = System.currentTimeMillis()
        val cameraEvents = mutableListOf<RoadEventUiModel>()
        // Positions of the last two GPS fixes: this function also runs when camera rows change,
        // so the previous position must be the previous fix, not the previous call.
        if (lastCameraFix?.elapsedNanos != fix.elapsedNanos) { previousCameraFix = lastCameraFix; lastCameraFix = fix }
        val previousFix = previousCameraFix
        val heading = fix.bearing?.takeIf { it.isFinite() }
        val candidates = mutableListOf<Pair<SpeedCameraEntity, Double>>()
        if (cameraEnabled) for (camera in cameraRows.value) {
            val kind = runCatching { CameraKind.valueOf(camera.type) }.getOrDefault(CameraKind.FIXED)
            // Mobile cameras, shared fixed cameras and OSM cameras under review ask drivers whether they exist.
            val underReview = camera.remoteId != null && !camera.verified
            val asks = kind == CameraKind.MOBILE || underReview
            val distance = CameraAlertRules.distanceMeters(fix.latitude, fix.longitude, camera.latitude, camera.longitude)
            if (distance > CAMERA_REARM_DISTANCE_M) {
                cameraAlertsReported.remove(camera.id)
                if (promptId == camera.id) promptId = null
                continue
            }
            val offset = heading?.let { CameraAlertRules.offset(fix.latitude, fix.longitude, it, camera.latitude, camera.longitude) }
            val zone = when {
                offset != null -> CameraAlertRules.zone(offset)
                distance <= CameraAlertRules.CLOSE_M -> CameraAlertRules.Zone.CLOSE
                else -> CameraAlertRules.Zone.OUTSIDE // no heading (standing still): only the camera right here
            }
            val applies = CameraAlertRules.directionMatches(camera.directionDegrees, heading, eitherWay = camera.osmId != null)
            if (asks && applies && camera.id !in cameraAlertsReported && promptId == null) {
                // Ask only when the driver has just passed the camera closely and could see it.
                val previousOffset = if (heading != null && previousFix != null)
                    CameraAlertRules.offset(previousFix.latitude, previousFix.longitude, heading, camera.latitude, camera.longitude) else null
                val passed = if (offset != null) CameraAlertRules.passedClose(previousOffset, offset) else distance <= CameraAlertRules.ASK_PASS_M
                if (passed) {
                    promptId = camera.id
                    cameraAlertsReported.add(camera.id)
                }
            }
            // An unanswered question goes away once the camera is more than 200 m behind or off the road.
            val gone = if (offset != null) zone == CameraAlertRules.Zone.OUTSIDE else distance > CameraAlertRules.BEHIND_M
            if (promptId == camera.id && gone) promptId = null
            if (!applies || (zone != CameraAlertRules.Zone.AHEAD && zone != CameraAlertRules.Zone.CLOSE)) continue
            candidates += camera to distance
        }
        // The same camera is often in the data twice (OSM and a driver's report, or two OSM nodes):
        // alert once. Prefer drivers' cameras, then the lower id, so the shown camera does not
        // switch between the two on every fix (each switch replayed the alert sound).
        val kept = mutableListOf<Pair<SpeedCameraEntity, Double>>()
        for (candidate in candidates.sortedWith(compareBy<Pair<SpeedCameraEntity, Double>>({ it.first.osmId != null }, { it.first.id }))) {
            val (camera, _) = candidate
            val duplicateOf = kept.indexOfFirst { (other, _) ->
                CameraAlertRules.distanceMeters(other.latitude, other.longitude, camera.latitude, camera.longitude) <= CameraAlertRules.DUPLICATE_M &&
                    CameraAlertRules.sameDirection(other.directionDegrees, camera.directionDegrees)
            }
            if (duplicateOf < 0) { kept += candidate; continue }
            val (other, otherDistance) = kept[duplicateOf]
            kept[duplicateOf] = other.copy(
                speedLimitKmh = other.speedLimitKmh ?: camera.speedLimitKmh,
                truckSpeedLimitKmh = other.truckSpeedLimitKmh ?: camera.truckSpeedLimitKmh,
                directionDegrees = other.directionDegrees ?: camera.directionDegrees
            ) to otherDistance
        }
        for ((camera, distance) in kept) {
            val kind = runCatching { CameraKind.valueOf(camera.type) }.getOrDefault(CameraKind.FIXED)
            val underReview = camera.remoteId != null && !camera.verified
            if (kind != CameraKind.MOBILE && !underReview) cameraAlertsReported.add(camera.id)
            cameraEvents += RoadEventUiModel(
                id = "camera-${camera.id}", type = EventType.CAMERA,
                title = L10n.text(when {
                    kind == CameraKind.FIXED && underReview -> "Стационарная камера (на проверке)"
                    kind == CameraKind.FIXED -> "Стационарная камера"
                    !camera.verified -> "Мобильная камера (не подтверждена)"
                    else -> "Мобильная камера"
                }),
                meters = distance, source = L10n.text("Локальная база"), updatedAt = now,
                latitude = camera.latitude, longitude = camera.longitude,
                details = L10n.text("Направление контроля: {0}", camera.directionDegrees?.let(::directionText) ?: L10n.text("оба направления")),
                speedLimitKmh = camera.speedLimitKmh,
                truckSpeedLimitKmh = camera.truckSpeedLimitKmh
            )
        }
        val restrictionEvents = mutableListOf<RoadEventUiModel>()
        if (truckEnabled) for (restriction in restrictionRows.value) {
            val kind = runCatching { TruckRestrictionKind.valueOf(restriction.type) }.getOrNull() ?: continue
            if (!restriction.value.exceedsTruckProfile(kind)) continue
            val meters = FloatArray(1)
            Location.distanceBetween(fix.latitude, fix.longitude, restriction.latitude, restriction.longitude, meters)
            val distance = meters[0].toDouble()
            if (distance > TRUCK_RESTRICTION_ALERT_RADIUS_M) continue
            val isHeight = kind == TruckRestrictionKind.BRIDGE_HEIGHT
            val valueText = String.format(L10n.locale, "%.1f", restriction.value)
            restrictionEvents += RoadEventUiModel(
                id = "restriction-${restriction.id}",
                type = if (isHeight) EventType.BRIDGE_HEIGHT else EventType.WEIGHT_LIMIT,
                title = L10n.text(if (isHeight) "Низкий мост" else "Ограничение массы"),
                meters = distance, source = L10n.text("Локальная база"), updatedAt = now,
                latitude = restriction.latitude, longitude = restriction.longitude,
                details = if (isHeight) L10n.text("Высота проезда: {0} м", valueText) else L10n.text("Максимальная масса: {0} т", valueText),
                restrictionValue = restriction.value
            )
        }
        val osmRows = if (truckEnabled) runCatching {
            osmRestrictionRepository.nearby(fix.latitude, fix.longitude, TRUCK_RESTRICTION_ALERT_RADIUS_M.toDouble())
        }.getOrDefault(emptyList()) else emptyList()
        if (truckEnabled) for (restriction in osmRows) {
            val kind = runCatching { TruckRestrictionKind.valueOf(restriction.type) }.getOrNull() ?: continue
            val value = restriction.value ?: continue
            if (!value.exceedsTruckProfile(kind)) continue
            val meters = FloatArray(1)
            Location.distanceBetween(fix.latitude, fix.longitude, restriction.latitude, restriction.longitude, meters)
            val distance = meters[0].toDouble()
            if (distance > TRUCK_RESTRICTION_ALERT_RADIUS_M) continue
            val isHeight = kind == TruckRestrictionKind.BRIDGE_HEIGHT
            val valueText = String.format(L10n.locale, "%.1f", value)
            restrictionEvents += RoadEventUiModel(
                id = "osm-restriction-${restriction.osmWayId}-${restriction.tagKey}",
                type = if (isHeight) EventType.BRIDGE_HEIGHT else EventType.WEIGHT_LIMIT,
                title = L10n.text(if (isHeight) "Низкий мост" else "Ограничение массы"),
                meters = distance, source = L10n.text("OpenStreetMap"), updatedAt = now,
                latitude = restriction.latitude, longitude = restriction.longitude,
                restrictionValue = value,
                details = when {
                    isHeight -> L10n.text("Ограничение высоты: {0} м", valueText)
                    restriction.tagKey.startsWith("maxweight") -> L10n.text("Ограничение фактической массы: {0} т", valueText)
                    else -> L10n.text("Допустимая масса грузовика: {0} т", valueText)
                }
            )
        }
        val others = state.value.nearbyEvents.filterNot(::isLocalRestrictionEvent)
        val allEvents = (others + cameraEvents + restrictionEvents + trafficEvents(fix, now)).sortedBy { it.meters ?: Double.MAX_VALUE }
        val visibleEvent = allEvents.firstOrNull { AlertPolicy.allowed(it, prefs) }
        mutable.update { it.copy(nearbyEvents = allEvents, event = visibleEvent, cameraPromptId = promptId) }
    }

    private fun isLocalRestrictionEvent(event: RoadEventUiModel): Boolean =
        event.type == EventType.CAMERA || event.type == EventType.BRIDGE_HEIGHT || event.type == EventType.WEIGHT_LIMIT ||
            event.type == EventType.TRAFFIC_JAM

    /**
     * Sends a speed sample every 15 s during a real trip (not the demo) while traffic warnings are
     * on. The answer carries jams ahead in this direction and "all clear" for jams that dissolved.
     */
    private fun maybeSendTrafficSample(fix: Fix) {
        if (!settings.value.trafficJams || state.value.demo) return
        val speedMps = fix.speedMps?.takeIf { it.isFinite() && it >= 0f } ?: return
        val now = System.currentTimeMillis()
        val speedKmh = speedMps * 3.6f
        val heading = trafficSampler.heading(speedKmh, fix.bearing, now)
        if (trafficJob?.isActive == true || !trafficSampler.due(fix.latitude, fix.longitude, speedKmh, now)) return
        val limit = TrafficRules.limitFor(state.value.limitKmh, fix.latitude, fix.longitude, heading?.toFloat(),
            cameraRows.value.map { TrafficRules.CameraLimit(it.latitude, it.longitude, it.directionDegrees, it.speedLimitKmh) })
        trafficJob = scope.launch {
            val answer = runCatching { cameraSync.trafficSample(fix.latitude, fix.longitude, speedKmh.toDouble(), heading, limit) }
                .onFailure { android.util.Log.w("DriveGuard", "Traffic sample failed", it) }
                .getOrNull() ?: return@launch
            if (!state.value.active || !settings.value.trafficJams) return@launch
            val answeredAt = System.currentTimeMillis()
            trafficAnswerAt = answeredAt
            when (trafficTracker.apply(answer.warnings, answer.cleared, answeredAt)) {
                TrafficJamTracker.Announcement.JAM_AHEAD -> mutable.update { it.copy(trafficAnnouncement = it.trafficAnnouncement + 1, trafficAnnouncementJam = true) }
                TrafficJamTracker.Announcement.ALL_CLEAR -> mutable.update { it.copy(trafficAnnouncement = it.trafficAnnouncement + 1, trafficAnnouncementJam = false) }
                TrafficJamTracker.Announcement.NONE -> Unit
            }
            state.value.location?.let { updateLocalWarnings(it) }
        }
    }

    /** The jam warning (or the short "all clear") as a road event, with the distance from [fix]. */
    private fun trafficEvents(fix: Fix, now: Long): List<RoadEventUiModel> {
        if (!settings.value.trafficJams) return emptyList()
        val source = L10n.text("DriveGuard · тестовый режим")
        // No fresh answer (offline): do not keep showing an old jam.
        val jam = trafficTracker.current?.takeIf { now - trafficAnswerAt <= TRAFFIC_ANSWER_MAX_AGE_MS }
        if (jam != null) return listOf(RoadEventUiModel(
            id = "traffic-${jam.id}", type = EventType.TRAFFIC_JAM, title = L10n.text("Затор впереди"),
            meters = TrafficRules.distanceM(fix.latitude, fix.longitude, jam.latitude, jam.longitude), source = source, updatedAt = now,
            latitude = jam.latitude, longitude = jam.longitude,
            details = L10n.text("Средняя скорость {0} км/ч · устройств: {1}", jam.avgSpeedKmh, jam.devices)
        ))
        if (trafficTracker.showAllClear(now)) return listOf(RoadEventUiModel(
            id = "traffic-clear-${trafficTracker.allClearUntil}", type = EventType.TRAFFIC_JAM, title = L10n.text("Затор впереди рассосался"),
            meters = null, source = source, updatedAt = now, details = L10n.text("Движение восстановилось")
        ))
        return emptyList()
    }

    private fun resetTraffic() {
        trafficJob?.cancel(); trafficJob = null
        trafficSampler.reset(); trafficTracker.reset(); trafficAnswerAt = 0L
    }

    private fun Double.exceedsTruckProfile(kind: TruckRestrictionKind): Boolean {
        return when (kind) {
            TruckRestrictionKind.BRIDGE_HEIGHT -> StandardTruckProfile.HEIGHT_M > this
            TruckRestrictionKind.WEIGHT_LIMIT -> StandardTruckProfile.GROSS_WEIGHT_T > this
        }
    }

    private fun directionText(degrees: Int): String = when (degrees) {
        0 -> L10n.text("север")
        45 -> L10n.text("северо-восток")
        90 -> L10n.text("восток")
        135 -> L10n.text("юго-восток")
        180 -> L10n.text("юг")
        225 -> L10n.text("юго-запад")
        270 -> L10n.text("запад")
        else -> L10n.text("северо-запад")
    }

    fun confirmCameraPresence(id: Long, present: Boolean) {
        scope.launch {
            val shareFrom = state.value.location?.takeIf { settings.value.cameraSync }?.let { it.latitude to it.longitude }
            runCatching { cameraRepository.confirmCamera(id, present, shareFrom) }
                .onFailure { error(L10n.text("Не удалось обновить мобильную камеру")) }
            cameraAlertsReported.add(id)
            if (!present) {
                val remaining = state.value.nearbyEvents.filterNot { it.id == "camera-$id" }
                mutable.update { it.copy(cameraPromptId = it.cameraPromptId?.takeIf { prompt -> prompt != id }, nearbyEvents = remaining, event = remaining.firstOrNull { event -> AlertPolicy.allowed(event, settings.value) }) }
            } else mutable.update { it.copy(cameraPromptId = it.cameraPromptId?.takeIf { prompt -> prompt != id }) }
        }
    }
    private fun entity(finished: Boolean = false) = state.value.let { TripEntity(id = tripId ?: 0, start = it.startedAt, end = System.currentTimeMillis(), seconds = it.elapsedSeconds,
        meters = it.distanceMeters, maxMps = if(it.demo) 87f / 3.6f else it.maxSpeedMps, demo = it.demo, finished = finished) }
    private suspend fun checkpoint() {
        val id = tripId ?: return
        try {
            if(!settings.value.history) { history.delete(id); tripId = null }
            else history.dao.update(entity())
        } catch(e: Exception) { error(L10n.text("Не удалось сохранить поездку: {0}", e.localizedMessage)) }
    }
    fun stop(onDone: () -> Unit = {}) { scope.launch { lock.withLock {
        ticker?.cancel(); collector?.cancel(); ticker = null; collector = null
        if(state.value.active) {
            mutable.update { it.copy(saving = true) }
            try { tripId?.let { if(settings.value.history) history.dao.update(entity(true)) else history.delete(it) } }
            catch(e: Exception) { error(L10n.text("Ошибка сохранения поездки: {0}", e.localizedMessage)) }
            tripId = null; previous = null
            roadLookup?.cancel(); roadLookup = null
            cameraAlertsReported.clear()
            lastCameraFix = null; previousCameraFix = null
            resetTraffic()
            mutable.update { it.copy(active = false, saving = false, speedMps = null, event = null, nearbyEvents = emptyList(), cameraPromptId = null, limitKmh = null, quality = LocationQualityUiModel(GpsStatus.IDLE, stale = it.location != null)) }
        }
        onDone()
    } } }
}

private const val CAMERA_REARM_DISTANCE_M = 2_000f
private const val SHARED_CAMERA_SYNC_INTERVAL_MS = 3 * 60_000L
private const val TRUCK_RESTRICTION_ALERT_RADIUS_M = 2_000f
private const val TRAFFIC_ANSWER_MAX_AGE_MS = 60_000L


