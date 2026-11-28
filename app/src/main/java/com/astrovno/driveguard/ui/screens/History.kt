package com.astrovno.driveguard.ui.screens
import com.astrovno.driveguard.core.L10n

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import com.astrovno.driveguard.data.*
import com.astrovno.driveguard.domain.*
import com.astrovno.driveguard.ui.components.*
import com.astrovno.driveguard.ui.theme.*
import java.time.*
import java.time.format.DateTimeFormatter

fun dateLabel(time: Long): String {
    val date = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate()
    return when(date) { LocalDate.now() -> L10n.text("Сегодня"); LocalDate.now().minusDays(1) -> L10n.text("Вчера"); else -> date.format(DateTimeFormatter.ofPattern("dd.MM.yyyy")) }
}
fun timeLabel(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
@Composable fun HistoryTripCard(trip: TripEntity, unit: SpeedUnit, onClick: () -> Unit) {
    Panel(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Outlined.DirectionsCar, null, tint = DG.Secondary)
            Column(Modifier.weight(1f)) { Text(Format.distance(trip.meters, unit), style = MaterialTheme.typography.titleMedium); Text("${timeLabel(trip.start)} — ${timeLabel(trip.end)}", color = DG.Secondary) }
            Text(Format.duration(trip.seconds), style = MaterialTheme.typography.bodyMedium)
            Icon(Icons.Outlined.ChevronRight, L10n.text("Детали поездки"))
        }
        if(trip.demo || trip.interrupted) Text(if(trip.demo) L10n.text("Демонстрационная поездка") else L10n.text("Запись прервана · сохранённые данные"), color = DG.Secondary, style = MaterialTheme.typography.bodySmall)
    }
}
@Composable fun HistoryEventCard(event: EventEntity) { Panel(Modifier.fillMaxWidth()) { Text(event.title, style = MaterialTheme.typography.titleMedium); Text("${dateLabel(event.time)} · ${timeLabel(event.time)}", color = DG.Secondary); Text(event.source); Text(event.details, color = DG.Secondary) } }
@Composable fun HistoryScreen(trips: List<TripEntity>, events: List<EventEntity>, state: HistoryUiState, settings: SettingsUiState, details: (Long) -> Unit, clear: () -> Unit) {
    var tab by remember { mutableIntStateOf(0) }; var confirm by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(L10n.text("Поездки"), L10n.text("События")).forEachIndexed { i, label -> FilterChip(selected = tab == i, onClick = { tab = i }, label = { Text(label) }, modifier = Modifier.weight(1f)) }
            IconButton(onClick = { confirm = true }, enabled = trips.isNotEmpty() || events.isNotEmpty()) { Icon(Icons.Outlined.DeleteOutline, L10n.text("Очистить историю")) }
        }
        if(state.loading) LoadingStateView()
        state.error?.let { Text(it, color = DG.Danger) }
        if(tab == 0 && !state.loading && trips.isEmpty()) EmptyStateView(L10n.text("Пока нет поездок"), if(settings.history) L10n.text("Начните и завершите поездку — она появится здесь.") else L10n.text("Сохранение истории выключено в настройках."))
        if(tab == 1 && events.isEmpty()) EmptyStateView(L10n.text("Нет событий"), if(settings.eventLog) L10n.text("Здесь появятся разрешённые события поездок. Источник дорожных данных пока не подключён.") else L10n.text("Журнал событий выключен в настройках."), Icons.Outlined.NotificationsNone)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
            if(tab == 0) trips.groupBy { dateLabel(it.start) }.forEach { (date, group) ->
                item(key = date) { Text(date, Modifier.padding(top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.titleMedium) }
                items(group, key = { it.id }) { trip -> HistoryTripCard(trip, settings.unit) { details(trip.id) } }
            } else items(events, key = { it.id }) { HistoryEventCard(it) }
        }
    }
    if(confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text(L10n.text("Очистить историю?")) }, text = { Text(L10n.text("Завершённые поездки, их треки и журнал событий будут удалены с устройства.")) }, confirmButton = { TextButton(onClick = { clear(); confirm = false }) { Text(L10n.text("Удалить"), color = DG.Danger) } }, dismissButton = { TextButton(onClick = { confirm = false }) { Text(L10n.text("Отмена")) } })
}
@Composable fun TripDetailsScreen(trip: TripEntity?, points: List<TrackPoint>, unit: SpeedUnit, onDelete: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    if(trip == null) { EmptyStateView(L10n.text("Поездка недоступна"), L10n.text("Запись удалена или ещё загружается.")); return }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(dateLabel(trip.start), style = MaterialTheme.typography.titleLarge)
        if(trip.demo) Text(L10n.text("Демонстрационная поездка"), color = DG.Accent)
        if(trip.interrupted) Text(L10n.text("Запись прервана. Показаны данные последнего сохранения."), color = DG.Secondary)
        Panel(Modifier.fillMaxWidth()) {
            listOf(L10n.text("Начало") to timeLabel(trip.start), L10n.text("Завершение") to timeLabel(trip.end), L10n.text("Длительность") to Format.duration(trip.seconds),
                L10n.text("Расстояние") to Format.distance(trip.meters, unit), L10n.text("Средняя скорость") to "${Format.speed(if(trip.seconds > 0) (trip.meters / trip.seconds).toFloat() else 0f, unit)} ${unit.label}",
                L10n.text("Максимальная скорость") to "${Format.speed(trip.maxMps, unit)} ${unit.label}").forEach { (title, value) ->
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) { Text(title, Modifier.weight(1f), color = DG.Secondary); Text(value) }
            }
        }
        if(points.isEmpty()) Text(L10n.text("GPS-трек не записывался."), color = DG.Secondary)
        else {
            Text(L10n.text("Сохранённый трек · {0} точек", points.size), style = MaterialTheme.typography.titleMedium)
            TrackPreview(points, Modifier.fillMaxWidth().height(220.dp))
            Text(L10n.text("Схема записанного GPS-трека без подложки карты"), color = DG.Secondary, style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Outlined.DeleteOutline, null); Spacer(Modifier.width(8.dp)); Text(L10n.text("Удалить поездку"), color = DG.Danger) }
    }
    if(confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text(L10n.text("Удалить поездку?")) }, text = { Text(L10n.text("Запись и её GPS-трек будут удалены.")) }, confirmButton = { TextButton(onClick = { confirm = false; onDelete() }) { Text(L10n.text("Удалить")) } }, dismissButton = { TextButton(onClick = { confirm = false }) { Text(L10n.text("Отмена")) } })
}
@Composable fun TrackPreview(points: List<TrackPoint>, modifier: Modifier) {
    Canvas(modifier.background(DG.Surface)) {
        if(points.size < 2) return@Canvas
        val minX = points.minOf { it.longitude }; val minY = points.minOf { it.latitude }
        val spanX = (points.maxOf { it.longitude } - minX).coerceAtLeast(.00001)
        val spanY = (points.maxOf { it.latitude } - minY).coerceAtLeast(.00001)
        val scale = minOf((size.width - 40) / spanX, (size.height - 40) / spanY)
        val path = androidx.compose.ui.graphics.Path()
        points.forEachIndexed { i, p -> val x = (20 + (p.longitude - minX) * scale).toFloat(); val y = (size.height - 20 - (p.latitude - minY) * scale).toFloat(); if(i == 0) path.moveTo(x,y) else path.lineTo(x,y) }
        drawPath(path, DG.Accent, style = androidx.compose.ui.graphics.drawscope.Stroke(5f))
    }
}
