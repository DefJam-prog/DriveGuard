package com.astrovno.driveguard.ui.screens
import com.astrovno.driveguard.core.L10n

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.astrovno.driveguard.domain.*
import com.astrovno.driveguard.ui.components.*
import com.astrovno.driveguard.ui.theme.*

@Composable fun SettingsCategory(title: String, content: @Composable ColumnScope.() -> Unit) {
    Text(title, color = DG.Accent, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp, bottom = 8.dp))
    Panel(Modifier.fillMaxWidth(), content)
}
@Composable fun SettingsRow(title: String, subtitle: String? = null, icon: ImageVector = Icons.Outlined.Tune, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 56.dp).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, Modifier.size(24.dp), tint = DG.Secondary)
        Column(Modifier.weight(1f)) { Text(title); if(subtitle != null) Text(subtitle, color = DG.Secondary, style = MaterialTheme.typography.bodySmall) }
        Icon(Icons.Outlined.ChevronRight, null, tint = DG.Secondary)
    }
    HorizontalDivider(color = DG.Outline)
}
@Composable fun SettingsSwitchRow(title: String, value: Boolean, subtitle: String? = null, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) { Text(title); subtitle?.let { Text(it, color = DG.Secondary, style = MaterialTheme.typography.bodySmall) } }
        Switch(value, onChange, modifier = Modifier.semanticsLabel(title))
    }
    HorizontalDivider(color = DG.Outline)
}
private fun Modifier.semanticsLabel(title: String): Modifier = this.then(Modifier.semantics { contentDescription = title })
@Composable private fun Choice(title: String, choices: List<String>, selected: Int, change: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    SettingsRow(title, choices.getOrElse(selected) { "—" }) { open = true }
    if(open) AlertDialog(onDismissRequest = { open = false }, title = { Text(title) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) { choices.forEachIndexed { i, text ->
            Row(Modifier.fillMaxWidth().clickable { change(i); open = false }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected == i, { change(i); open = false }); Text(text)
            }
        } }
    }, confirmButton = { TextButton(onClick = { open = false }) { Text(L10n.text("Закрыть")) } })
}
@Composable fun SettingsScreen(s: SettingsUiState, section: String?, navigate: (String) -> Unit,
    bool: (String, Boolean) -> Unit, integer: (String, Int) -> Unit, decimal: (String, Float) -> Unit, string: (String, String) -> Unit,
    overlayVisible: Boolean, toggleOverlay: () -> Unit, resetOverlay: () -> Unit, testVoice: () -> Unit, clearHistory: () -> Unit, demo: () -> Unit,
    /** Anonymous id of this phone on the DriveGuard server (for the master-device allowlist). */
    deviceId: () -> String = { "" }) {
    var clearConfirm by remember { mutableStateOf(false) }
    var trackConfirm by remember { mutableStateOf(false) }
    var otherCountryConfirm by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        s.error?.let { Text(it, color = DG.Danger) }
        when(section) {
            null -> Panel(Modifier.fillMaxWidth()) {
                SettingsRow(L10n.text("Профиль транспорта"), if(s.truck) L10n.text("Грузовой автомобиль") else L10n.text("Легковой автомобиль"), Icons.Outlined.DirectionsCar) { navigate("transport") }
                SettingsRow(L10n.text("Звуки и голос"), if(s.sound) L10n.text("Звук включён") else L10n.text("Без звука"), Icons.Outlined.GraphicEq) { navigate("sound") }
                SettingsRow(L10n.text("Дорожные события"), L10n.text("Категории и ограничения"), Icons.Outlined.NotificationsNone) { navigate("events") }
                SettingsRow(L10n.text("Карта"), L10n.text("Отображение и офлайн-карты"), Icons.Outlined.Map) { navigate("map") }
                SettingsRow(L10n.text("Плавающее окно"), s.overlaySize.name.lowercase().replaceFirstChar { it.uppercase() }, Icons.Outlined.PictureInPictureAlt) { navigate("overlay") }
                SettingsRow(L10n.text("История и приватность"), L10n.text("Хранение поездок и GPS-трека"), Icons.Outlined.History) { navigate("history") }
                SettingsRow(L10n.text("Интерфейс"), L10n.text(if (s.lightTheme) "Светлая тема" else "Тёмная тема"), Icons.Outlined.Palette) { navigate("interface") }
                SettingsRow(L10n.text("Демонстрационный режим"), L10n.text("Поездка 100 км/ч · деревья и камера"), Icons.Outlined.PlayCircle) { demo() }
                SettingsRow(L10n.text("О приложении"), "DriveGuard 1.0", Icons.Outlined.Info) { navigate("about") }
            }
            "transport" -> SettingsCategory(L10n.text("Транспорт")) {
                Choice(L10n.text("Профиль"), listOf(L10n.text("Легковой автомобиль"), L10n.text("Грузовой автомобиль")), if(s.truck) 1 else 0) { bool("truck", it == 1) }
                Choice(L10n.text("Единицы скорости"), listOf(L10n.text("км/ч"), L10n.text("миль/ч")), s.unit.ordinal) { string("unit", SpeedUnit.entries[it].name) }
                val thresholds = listOf(0, 30, 50, 60, 80, 90, 100, 120, 130)
                Choice(L10n.text("Личный порог скорости"), thresholds.map { if(it == 0) L10n.text("Выключен") else L10n.text("{0} км/ч", it) }, thresholds.indexOf(s.speedThresholdKmh)) { integer("threshold", thresholds[it]) }
                Text(L10n.text("Личный порог — ваше напоминание, а не дорожный лимит."), Modifier.padding(top = 12.dp), color = DG.Secondary)
            }
            "sound" -> SettingsCategory(L10n.text("Звуки и голос")) {
                SettingsSwitchRow(L10n.text("Звуковые сигналы"), s.sound) { bool("sound", it) }
                SettingsSwitchRow(L10n.text("Звук после подключения GPS"), s.gpsReadyChime, L10n.text("Один короткий сигнал после первого точного GPS-фикса поездки")) { bool("gpsReadyChime", it) }
                SettingsSwitchRow(L10n.text("Начинать поездку при открытии"), s.autoStartOnLaunch, L10n.text("Запросит разрешение и запустит GPS-службу при следующем открытии приложения")) { bool("autoStartOnLaunch", it) }
                SettingsSwitchRow(L10n.text("Голосовые уведомления"), s.voice) { bool("voice", it) }
                Choice(L10n.text("Язык голоса"), listOf(L10n.text("Русский"), "Deutsch", "English"), listOf("ru", "de", "en").indexOf(s.voiceLanguage)) { string("voiceLanguage", listOf("ru", "de", "en")[it]) }
                Choice(L10n.text("Вибрация"), listOf(L10n.text("Выключена"), L10n.text("Слабая"), L10n.text("Средняя"), L10n.text("Сильная")), s.vibration) { integer("vibration", it) }
                SettingsRow(L10n.text("Проверить звук и голос"), L10n.text("Воспроизвести тестовое сообщение"), Icons.Outlined.PlayCircle) { testVoice() }
            }
            "events" -> SettingsCategory(L10n.text("Дорожные события")) {
                SettingsSwitchRow(L10n.text("Показывать события"), s.events) { bool("events", it) }
                SettingsSwitchRow(L10n.text("Режим Германии"), s.germanyMode, L10n.text("Включён — предупреждения о камерах выключены. Выключите только в стране, где они разрешены.")) {
                    if (it) bool("germanyMode", true) else otherCountryConfirm = true
                }
                SettingsSwitchRow(L10n.text("Опасности"), s.hazards) { bool("hazards", it) }
                SettingsSwitchRow(L10n.text("Дорожные работы"), s.roadwork) { bool("roadwork", it) }
                SettingsSwitchRow(L10n.text("Аварии"), s.accidents) { bool("accidents", it) }
                SettingsSwitchRow(L10n.text("Пользовательские сообщения"), s.userEvents) { bool("userEvents", it) }
                SettingsSwitchRow(L10n.text("Журнал событий"), s.eventLog, L10n.text("Локально, без координат")) { bool("eventLog", it) }
                Text(L10n.text("События Autobahn отображаются при включённой отправке точки GPS. Режим страны не определяется автоматически. Выключая режим Германии, вы подтверждаете, что находитесь в месте, где использование камеры-предупреждений разрешено."), Modifier.padding(top = 16.dp), color = DG.Secondary)
            }
            "map" -> SettingsCategory(L10n.text("Карта")) {
                SettingsSwitchRow(L10n.text("Следовать за автомобилем"), s.follow) { bool("follow", it) }
                SettingsSwitchRow(L10n.text("Север сверху"), s.northUp, L10n.text("Выключите для поворота по направлению движения")) { bool("northUp", it) }
                Choice(L10n.text("Масштаб по умолчанию"), (10..18).map(Int::toString), s.zoom - 10) { integer("zoom", it + 10) }
                SettingsSwitchRow(L10n.text("Ночной стиль карты"), s.mapNightMode, L10n.text("Затемнённая малонасыщенная подложка для тёмного времени суток")) { bool("mapNightMode", it) }
                SettingsSwitchRow(L10n.text("Загружать карту из интернета"), s.mapConsent, L10n.text("OpenStreetMap получает IP и область карты")) { bool("mapConsent", it) }
                SettingsSwitchRow(L10n.text("Запрашивать дорожные данные OSM"), s.roadDataConsent, L10n.text("При поездке GPS-область передаётся для дорожных событий. Знаки ограничений грузовика загружаются вместе с приложением и работают локально.")) { bool("roadDataConsent", it) }
                SettingsSwitchRow(L10n.text("Обмен мобильными камерами"), s.cameraSync, L10n.text("Без аккаунта. Отмеченные в поездке мобильные камеры и ответы «есть / нет» отправляются на сервер DriveGuard вместе с координатами. Камеры других водителей загружаются для района поездки и показываются после подтверждения несколькими устройствами.")) { bool("cameraSync", it) }
                SettingsSwitchRow(L10n.text("Предупреждения о заторах (тест)"), s.trafficJams, L10n.text("Тестовый режим. Во время поездки каждые 15 с на сервер DriveGuard отправляются координаты, скорость и направление, без аккаунта. Сервер хранит их не дольше 5 минут только в памяти и предупреждает о заторах впереди по вашему направлению.")) { bool("trafficJams", it) }
                SettingsRow(L10n.text("Офлайн-карты"), L10n.text("Нет подключённого поставщика"), Icons.Outlined.Download) { navigate("offline") }
                SettingsRow(L10n.text("Дорожные объекты"), L10n.text("Настроить разрешённые категории")) { navigate("events") }
            }
            "offline" -> {
                EmptyStateView(L10n.text("Офлайн-карты"), L10n.text("Поставщик пакетов пока не подключён. Массовая загрузка тайлов OpenStreetMap не выполняется. Спидометр продолжает работать без сети."), Icons.Outlined.CloudOff)
                Text(L10n.text("Загруженные регионы: 0"), color = DG.Secondary)
            }
            "overlay" -> {
                SettingsCategory(L10n.text("Плавающее окно")) {
                    SettingsSwitchRow(L10n.text("Показать окно"), overlayVisible, L10n.text("Доступно во время активной поездки")) { toggleOverlay() }
                    Choice(L10n.text("Размер"), listOf(L10n.text("Mini · только скорость"), L10n.text("Standard · скорость и знак"), L10n.text("Extended · скорость и событие")), s.overlaySize.ordinal) { string("overlaySize", OverlaySize.entries[it].name) }
                    Text(L10n.text("Прозрачность фона · {0}%", (s.overlayOpacity * 100).toInt()), Modifier.padding(top = 12.dp))
                    var opacity by remember(s.overlayOpacity) { mutableFloatStateOf(s.overlayOpacity) }
                    Slider(opacity, { opacity = it }, onValueChangeFinished = { decimal("overlayOpacity", opacity) }, valueRange = .35f..1f)
                    SettingsSwitchRow(L10n.text("Показывать ограничение"), s.overlayLimit) { bool("overlayLimit", it) }
                    SettingsSwitchRow(L10n.text("Показывать события"), s.overlayEvents) { bool("overlayEvents", it) }
                    SettingsSwitchRow(L10n.text("Показывать при старте поездки"), s.overlayAuto, L10n.text("Только после явного запуска поездки и выдачи разрешения")) { bool("overlayAuto", it) }
                    SettingsRow(L10n.text("Сбросить положение"), L10n.text("Левый верхний угол"), Icons.Outlined.OpenWith) { resetOverlay() }
                }
                Panel { Text(L10n.text("Предпросмотр"), color = DG.Secondary); when(s.overlaySize) { OverlaySize.MINI -> OverlayMini(FakeRepository.trip, s.unit); OverlaySize.STANDARD -> OverlayStandard(FakeRepository.trip, s.unit, s.overlayLimit); OverlaySize.EXTENDED -> OverlayExtended(FakeRepository.trip.copy(event = if(s.overlayEvents) FakeRepository.trip.event else null), s.unit, s.overlayLimit) }; Text(L10n.text("Демонстрационные данные"), style = MaterialTheme.typography.bodySmall, color = DG.Secondary) }
                Text(L10n.text("Перетащите окно пальцем. Касание открывает меню; в меню есть кнопки перемещения для управления без жеста."), color = DG.Secondary)
            }
            "history" -> SettingsCategory(L10n.text("История и приватность")) {
                SettingsSwitchRow(L10n.text("Сохранять поездки"), s.history, L10n.text("Только на этом устройстве")) { bool("history", it) }
                SettingsSwitchRow(L10n.text("Сохранять GPS-трек"), s.track, L10n.text("Точные координаты; по умолчанию выключено")) { if(it) trackConfirm = true else bool("track", false) }
                val days = listOf(7, 30, 90, 0)
                Choice(L10n.text("Срок хранения"), listOf(L10n.text("7 дней"), L10n.text("30 дней"), L10n.text("90 дней"), L10n.text("Без ограничения")), days.indexOf(s.retentionDays)) { integer("retention", days[it]) }
                SettingsRow(L10n.text("Очистить историю"), L10n.text("Удалить поездки, треки и события"), Icons.Outlined.DeleteOutline) { clearConfirm = true }
            }
            "interface" -> SettingsCategory(L10n.text("Интерфейс")) {
                SettingsSwitchRow(L10n.text("Светлая тема"), s.lightTheme) { bool("lightTheme", it) }
                Choice(L10n.text("Язык интерфейса: русский"), listOf("Русский", "English"), if(s.language == "en") 1 else 0) { string("language", if(it == 1) "en" else "ru") }
                Choice(L10n.text("Единицы измерения"), listOf(L10n.text("км/ч"), L10n.text("миль/ч")), s.unit.ordinal) { string("unit", SpeedUnit.entries[it].name) }
                SettingsSwitchRow(L10n.text("Фон с дорогой"), s.road) { bool("road", it) }
                SettingsSwitchRow(L10n.text("Уменьшить анимации"), s.reduceMotion) { bool("reduceMotion", it) }
            }
            "about" -> SettingsCategory("DriveGuard · 1.0") {
                Text(L10n.text("GPS-помощник водителя"), style = MaterialTheme.typography.titleMedium)
                SettingsRow(L10n.text("Источники и лицензии"), "MapLibre, OpenStreetMap, AndroidX", Icons.Outlined.Description) { navigate("licenses") }
                SettingsRow(L10n.text("Конфиденциальность"), L10n.text("Локальное хранение данных"), Icons.Outlined.PrivacyTip) { navigate("privacy") }
                SettingsRow(L10n.text("Юридическая информация"), L10n.text("Ограничения и точность"), Icons.Outlined.Gavel) { navigate("legal") }
                val id = remember { runCatching(deviceId).getOrDefault("") }
                if (id.isNotEmpty()) {
                    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                    var copied by remember { mutableStateOf(false) }
                    SettingsRow(L10n.text("ID устройства"), if (copied) L10n.text("Скопировано: {0}", id) else id, Icons.Outlined.Fingerprint) {
                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(id)); copied = true
                    }
                }
            }
            "licenses" -> Panel {
                Text(L10n.text("Открытые компоненты"), style = MaterialTheme.typography.titleLarge)
                Text(L10n.text("AndroidX / Compose / Room / DataStore / Navigation — Apache 2.0\nDagger Hilt — Apache 2.0\nKotlin и Coroutines — Apache 2.0\nMapLibre Native — BSD 2-Clause\nMaterial Icons — Apache 2.0\nДанные карты и камеры © OpenStreetMap contributors — ODbL 1.0"))
                Text(L10n.text("Источник камер и грузовых ограничений: OpenStreetMap contributors, лицензия ODbL 1.0. В APK включён локальный снимок грузовых ограничений Германии от 24.11.2026: высота 3,0–3,9 м и масса ровно 16 т. В нём 19 772 уникальные точки: 15 865 по высоте и 3 907 по массе; для отображения и предупреждений сервер не нужен. База OSM может быть неполной или устаревшей.\nКарта и данные: https://www.openstreetmap.org/copyright\nДорожные события и камеры обновляются только при отдельном разрешении на дорожные данные. События автобанов: Die Autobahn GmbH des Bundes.\nMapLibre: https://github.com/maplibre/maplibre-native\nЛицензии и уведомления включены в assets/licenses."), color = DG.Secondary)
            }
            "privacy" -> Panel {
                Text(L10n.text("Конфиденциальность"), style = MaterialTheme.typography.titleLarge)
                Text(L10n.text("Аккаунт и аналитика отсутствуют. Скорость вычисляется на устройстве. История хранится локально, если включена; точный GPS-трек выключен по умолчанию. Данные не включены в резервную копию Android. Вы можете удалить их в настройках истории.\n\nПри разрешённой загрузке карты OpenStreetMap получает IP и номера тайлов просматриваемой области. Если отдельно включить дорожные данные, координаты GPS-фикса отправляются Overpass API для поиска камер, лимитов скорости и дорожных событий. Знаки грузовых ограничений Германии уже включены в приложение и загружаются локально. Для событий автобанов приложение обращается к Autobahn API. Ни история, ни GPS-трек на сервер не отправляются.\n\nСистемный синтезатор речи может использовать сеть согласно своим настройкам. Фоновая геолокация работает только в явно запущенной поездке и сопровождается уведомлением."))
                Text(L10n.text("В приложении есть снимок стационарных камер OpenStreetMap В приложении есть многорегиональный снимок стационарных камер OpenStreetMap из Европы, Америки, Африки, Азии и Океании, выгрузка от 25.11.2026. Он включает точечные объекты, отмеченные в OSM тегом highway=speed_camera; покрытие может быть неполным или устаревшим. Если включить дорожные данные, камеры дополнительно обновляются через Overpass API рядом с GPS-положением; запрашиваемый район передаётся серверу. Снимок и обновления кешируются на устройстве. Пользовательские стационарные записи не истекают, мобильные удаляются через 6 часов без подтверждения."), Modifier.padding(top = 12.dp))
            }
            "legal" -> Panel {
                Text(L10n.text("Ограничения"), style = MaterialTheme.typography.titleLarge)
                Text(L10n.text("GPS может запаздывать и терять точность. При включённых дорожных данных ограничение скорости берётся из OSM только при наличии явного числового значения; оно может быть неполным или устаревшим. События автобанов тоже могут отсутствовать или запаздывать. Всегда следуйте реальным дорожным знакам и указаниям.\n\nРежим Германии включён по умолчанию и отключает предупреждения о камерах. Выключая его, вы самостоятельно подтверждаете, что находитесь в стране, где эти функции разрешены. Приложение не определяет страну и не проверяет местные правила. В Германии §23 Abs.1c StVO ограничивает использование устройств и функций предупреждения о контроле движения.\n\nУправляйте настройками только во время безопасной остановки."))
            }
        }
    }
    if(clearConfirm) AlertDialog(onDismissRequest = { clearConfirm = false }, title = { Text(L10n.text("Удалить историю?")) }, text = { Text(L10n.text("Это действие нельзя отменить.")) }, confirmButton = { TextButton(onClick = { clearHistory(); clearConfirm = false }) { Text(L10n.text("Удалить"), color = DG.Danger) } }, dismissButton = { TextButton(onClick = { clearConfirm = false }) { Text(L10n.text("Отмена")) } })
    if(otherCountryConfirm) AlertDialog(onDismissRequest = { otherCountryConfirm = false }, title = { Text(L10n.text("Включить функции камер?")) }, text = { Text(L10n.text("Это отключит режим Германии и включит добавление и предупреждения о камерах. Приложение не проверяет ваше местоположение или местные законы. В Германии водителю запрещено использовать такие предупреждения (§23 Abs.1c StVO). Включайте только там, где они разрешены.")) }, confirmButton = { TextButton(onClick = { bool("germanyMode", false); otherCountryConfirm = false }) { Text(L10n.text("Я нахожусь в другой стране")) } }, dismissButton = { TextButton(onClick = { otherCountryConfirm = false }) { Text(L10n.text("Отмена")) } })
    if(trackConfirm) AlertDialog(onDismissRequest = { trackConfirm = false }, title = { Text(L10n.text("Сохранять точный GPS-трек?")) }, text = { Text(L10n.text("Координаты будут записываться локально только при включённом сохранении поездок. Их можно удалить вместе с поездкой.")) }, confirmButton = { TextButton(onClick = { bool("track", true); trackConfirm = false }) { Text(L10n.text("Включить")) } }, dismissButton = { TextButton(onClick = { trackConfirm = false }) { Text(L10n.text("Отмена")) } })
}


