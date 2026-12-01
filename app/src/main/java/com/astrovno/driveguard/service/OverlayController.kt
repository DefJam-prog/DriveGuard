package com.astrovno.driveguard.service
import com.astrovno.driveguard.core.L10n

import android.animation.ValueAnimator
import android.content.*
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.widget.*
import com.astrovno.driveguard.MainActivity
import com.astrovno.driveguard.R
import com.astrovno.driveguard.data.SettingsRepository
import com.astrovno.driveguard.domain.*
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.abs

object FloatingWindowIntent {
    const val EXTRA_ACTION = "com.astrovno.driveguard.FLOATING_WINDOW_ACTION"
    const val OPEN_APP = "open_app"
    const val ADD_CAMERA = "add_camera"
    const val ADD_RESTRICTION = "add_restriction"
}

/**
 * Floating window. Normal mode: speed (and optionally the road speed limit) in a small panel.
 * Camera mode: speed on the left, a large speed-limit sign in the centre overlapping the panel's
 * top and bottom edges, the camera picture on the right, and a tab under the sign with the
 * distance in red digits (50 m steps). The panel gets a pulsing red border.
 */
@Singleton class OverlayController @Inject constructor(@ApplicationContext private val context: Context, private val preferences: SettingsRepository) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var cluster: LinearLayout? = null
    private var panel: LinearLayout? = null
    private var numbers: LinearLayout? = null
    private var speed: TextView? = null
    private var unit: TextView? = null
    private var sign: TextView? = null
    /** Truck limit of the camera ahead (truck profile), left of the main sign. */
    private var truckSign: TextView? = null
    private var visualCameraTruckLimit: Int? = null
    private var cameraHead: ImageView? = null
    private var distanceTab: TextView? = null
    private var cameraFacesViewer = true
    private var event: TextView? = null
    private var menu: LinearLayout? = null
    private var menuViewport: ScrollView? = null
    private var cameraMode: Boolean? = null
    private var warningAnimator: ValueAnimator? = null
    private var visualCameraApproach = false
    private var visualCameraDistance: Float? = null
    private var visualCameraLimit: Int? = null
    private var latest = SettingsUiState()
    private var latestTrip = TripDashboardUiState()
    private val mutableVisible = MutableStateFlow(false)
    val visible = mutableVisible.asStateFlow()
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private fun dp(value: Float) = (value * context.resources.displayMetrics.density).toInt()
    fun allowed() = Settings.canDrawOverlays(context)
    private val red = Color.rgb(255, 48, 88)
    private fun textColor() = if (latest.lightTheme) Color.rgb(16, 44, 55) else Color.WHITE
    private fun fillColor(settings: SettingsUiState) = if (settings.lightTheme) Color.argb((settings.overlayOpacity * 255).toInt(), 255, 255, 255)
        else Color.argb((settings.overlayOpacity * 255).toInt(), 8, 15, 22)
    private fun label(size: Float, bold: Boolean = false) = TextView(context).apply {
        textSize = size; setTextColor(textColor()); gravity = Gravity.CENTER
        if(bold) typeface = Typeface.create("sans-serif", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        includeFontPadding = false
    }
    fun show(trip: TripDashboardUiState, settings: SettingsUiState) {
        if(!trip.active || !allowed()) return
        latest = settings; latestTrip = trip
        if(root != null) { render(trip, settings); return }
        val view = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false; clipToPadding = false
        }
        val clusterView = object : LinearLayout(context) {
            override fun performClick(): Boolean = super.performClick()
        }.apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false; clipToPadding = false
            setPadding(dp(4), 0, dp(4), dp(2))
        }
        val panelView = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            clipChildren = false; clipToPadding = false
            setPadding(dp(12), dp(8), dp(12), dp(8))
            // Draw the panel (and the sign overflowing it) above the distance tab, without a shadow.
            outlineProvider = null
            translationZ = dp(1).toFloat()
        }
        val numbersView = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; minimumWidth = dp(60) }
        speed = label(38f, true); unit = label(12f)
        numbersView.addView(speed); numbersView.addView(unit)
        panelView.addView(numbersView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        truckSign = label(13f, true).apply {
            setTextColor(Color.BLACK); visibility = View.GONE; setLineSpacing(0f, .85f)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(4), red) }
            contentDescription = L10n.text("Ограничение для грузовиков")
        }
        panelView.addView(truckSign, LinearLayout.LayoutParams(dp(52), dp(52)).apply { leftMargin = dp(8) })
        sign = label(22f, true).apply { setTextColor(Color.BLACK) }
        panelView.addView(sign, LinearLayout.LayoutParams(dp(48), dp(48)).apply { leftMargin = dp(12) })
        cameraHead = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            isFocusable = false
            contentDescription = L10n.text("Обнаружена камера скорости")
        }
        panelView.addView(cameraHead, LinearLayout.LayoutParams(dp(CAMERA_SLOT_DP), dp(56)))
        clusterView.addView(panelView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        distanceTab = label(26f, true).apply {
            setTextColor(red)
            visibility = View.GONE
            // The sign overlaps the top of the tab, so keep the digits below its ring.
            setPadding(dp(14), dp(SIGN_OVERHANG_DP + 2), dp(14), dp(6))
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat())
                setColor(fillColor(settings))
                setStroke(dp(4), red)
            }
        }
        clusterView.addView(distanceTab, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = -dp(3) })
        view.addView(clusterView)
        event = label(14f).apply {
            setTextColor(if (settings.lightTheme) Color.rgb(0, 127, 140) else Color.rgb(0,220,232)); maxWidth = dp(210)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(fillColor(settings)) }
        }
        view.addView(event, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        menu = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        fun action(text: String, primary: Boolean = false, click: () -> Unit) {
            val buttonRed = Color.rgb(255, 66, 66)
            val accent = if (settings.lightTheme) Color.rgb(0, 127, 140) else Color.rgb(0, 220, 232)
            menu!!.addView(Button(context).apply {
                this.text = text
                textSize = 14f
                isAllCaps = false
                minHeight = dp(44)
                setTextColor(if (primary || !settings.lightTheme) Color.WHITE else Color.rgb(16, 44, 55))
                backgroundTintList = null
                stateListAnimator = null
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    if (primary) {
                        setColor(buttonRed)
                        setStroke(dp(1), Color.rgb(255, 110, 110))
                    } else {
                        setColor(if (settings.lightTheme) Color.argb(235, 255, 255, 255) else Color.argb(215, 21, 38, 50))
                        setStroke(dp(1), accent)
                    }
                }
                setOnClickListener { click() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { bottomMargin = dp(4) })
        }
        action(L10n.text("Добавить камеру"), primary = true) { launchApp(FloatingWindowIntent.ADD_CAMERA) }
        if (settings.truck) action(L10n.text("Добавить ограничение")) { launchApp(FloatingWindowIntent.ADD_RESTRICTION) }
        action(L10n.text("Закрыть виджет")) { hide() }
        menuViewport = ScrollView(context).apply { addView(menu); visibility = View.GONE; isVerticalScrollBarEnabled = false }
        view.addView(menuViewport, LinearLayout.LayoutParams(dp(200), LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT).apply {
            title = "DriveGuard overlay"
            gravity = Gravity.TOP or Gravity.START; x = settings.overlayX; y = settings.overlayY
        }
        params = lp; root = view; cluster = clusterView; panel = panelView; numbers = numbersView
        cameraMode = null
        var initialX = 0; var initialY = 0; var downX = 0f; var downY = 0f; var moved = false
        var lastTapAt = 0L
        var pendingTap: Runnable? = null
        fun openMenu() { menuViewport?.visibility = if(menuViewport?.visibility == View.VISIBLE) View.GONE else View.VISIBLE; view.post { constrain() } }
        clusterView.setOnTouchListener { _, e ->
            when(e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { initialX = lp.x; initialY = lp.y; downX = e.rawX; downY = e.rawY; moved = false; true }
                MotionEvent.ACTION_MOVE -> { val dx = e.rawX - downX; val dy = e.rawY - downY; if(abs(dx) + abs(dy) > dp(6)) moved = true; lp.x = initialX + dx.toInt(); lp.y = initialY + dy.toInt(); constrain(); true }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        pendingTap?.let(clusterView::removeCallbacks)
                        pendingTap = null
                        lastTapAt = 0L
                        savePosition()
                    }
                    else {
                        val now = SystemClock.uptimeMillis()
                        val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong()
                        if (lastTapAt != 0L && now - lastTapAt <= doubleTapTimeout) {
                            pendingTap?.let(clusterView::removeCallbacks)
                            pendingTap = null
                            lastTapAt = 0L
                            menuViewport?.visibility = View.GONE
                            launchApp(FloatingWindowIntent.OPEN_APP)
                        } else {
                            lastTapAt = now
                            val tapTime = now
                            pendingTap = Runnable {
                                if (lastTapAt == tapTime) {
                                    lastTapAt = 0L
                                    pendingTap = null
                                    openMenu()
                                }
                            }.also { clusterView.postDelayed(it, doubleTapTimeout) }
                        }
                    }
                    true
                }
                else -> false
            }
        }
        clusterView.contentDescription = L10n.text("Плавающее окно DriveGuard. Нажмите для меню, дважды нажмите чтобы открыть приложение")
        clusterView.isFocusable = true
        clusterView.setOnClickListener { openMenu() }
        try { wm.addView(view, lp); mutableVisible.value = true; render(trip, settings); view.post { constrain() } }
        catch(_: RuntimeException) { root = null; mutableVisible.value = false }
    }
    fun setCameraApproachAlert(active: Boolean, facesViewer: Boolean) {
        visualCameraApproach = active
        cameraFacesViewer = facesViewer
        if (root != null) render(latestTrip, latest)
    }
    /** Distance and limit of the camera the dashboard is showing (also covers demo mode). */
    fun setCameraApproachDetails(distanceMeters: Float?, speedLimitKmh: Int?, truckSpeedLimitKmh: Int? = null) {
        visualCameraDistance = distanceMeters
        visualCameraLimit = speedLimitKmh
        visualCameraTruckLimit = truckSpeedLimitKmh
        if (root != null) render(latestTrip, latest)
    }
    private fun launchApp(action: String) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(FloatingWindowIntent.EXTRA_ACTION, action)
        }
        runCatching { context.startActivity(intent) }
        menuViewport?.visibility = View.GONE
    }
    private fun savePosition() { params?.let { p -> scope.launch { preferences.position(p.x,p.y) } } }
    private fun move(dx: Int, dy: Int) { params?.let { it.x += dx; it.y += dy }; constrain(); savePosition() }
    fun resetPosition() { params?.let { it.x = dp(16); it.y = dp(70) }; constrain(); scope.launch { preferences.position(dp(16), dp(70)) } }
    fun constrain() {
        val view = root ?: return; val lp = params ?: return
        val metrics = context.resources.displayMetrics
        val width = if(Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds.width() else metrics.widthPixels
        val height = if(Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds.height() else metrics.heightPixels
        lp.x = lp.x.coerceIn(0, (width - view.width).coerceAtLeast(0))
        lp.y = lp.y.coerceIn(0, (height - view.height - dp(60)).coerceAtLeast(0))
        runCatching { wm.updateViewLayout(view,lp) }.onFailure { hide() }
    }
    fun render(trip: TripDashboardUiState, settings: SettingsUiState) {
        if(root != null && latest.truck != settings.truck) { hide(); show(trip, settings); return }
        if(root != null && latest.language != settings.language) { hide(); show(trip, settings); return }
        if(root != null && latest.lightTheme != settings.lightTheme) { hide(); show(trip, settings); return }
        latest = settings; latestTrip = trip
        if(!allowed() || !trip.active) { hide(); return }
        val view = root ?: return
        speed?.text = Format.speed(trip.speedMps, settings.unit); unit?.text = settings.unit.label

        val cameraEvent = nearestCameraEvent(trip, settings)
        val cameraAlert = visualCameraApproach || cameraEvent != null || trip.cameraPromptId != null
        val distance = (if (visualCameraApproach) visualCameraDistance else null) ?: cameraEvent?.meters?.toFloat()
        val cameraLimit = (if (visualCameraApproach) visualCameraLimit else null) ?: cameraEvent?.speedLimitKmh
        applyMode(view, settings, cameraAlert)

        val limit = if (cameraAlert) cameraLimit ?: trip.limitKmh else trip.limitKmh
        val truckLimit = if (cameraAlert && settings.truck) (if (visualCameraApproach) visualCameraTruckLimit else null) ?: cameraEvent?.truckSpeedLimitKmh else null
        truckSign?.let { t ->
            if (truckLimit != null) t.text = "🚚\n" + if (settings.unit == SpeedUnit.KMH) truckLimit.toString() else Format.speed(truckLimit / 3.6f, settings.unit)
            setVisibleAnimated(t, truckLimit != null)
        }
        sign?.visibility = if (cameraAlert || settings.overlaySize != OverlaySize.MINI && settings.overlayLimit) View.VISIBLE else View.GONE
        sign?.text = limit?.let { if(settings.unit == SpeedUnit.KMH) it.toString() else Format.speed(it / 3.6f, settings.unit) } ?: "—"
        sign?.setTextColor(if(limit == null) { if(settings.lightTheme) Color.rgb(82,109,121) else Color.LTGRAY } else Color.BLACK)
        sign?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if(limit == null && !cameraAlert) { if(settings.lightTheme) Color.WHITE else Color.rgb(21,38,50) } else Color.WHITE)
            val ring = if (cameraAlert) dp(10) else dp(if(limit == null) 2 else 5)
            setStroke(ring, if(limit == null && !cameraAlert) { if(settings.lightTheme) Color.rgb(193,211,219) else Color.rgb(41,64,75) } else red)
        }

        cameraHead?.let { image ->
            val drawable = if (cameraFacesViewer) R.drawable.speed_camera_head_front_lidar_v1 else R.drawable.speed_camera_head_rear_lidar_v1
            if (cameraAlert && image.tag != drawable) { image.setImageResource(drawable); image.tag = drawable }
        }
        distanceTab?.let { tab ->
            val show = cameraAlert && distance != null
            if (show) tab.text = Format.cameraDistance(distance!!.toDouble(), settings.unit)
            setVisibleAnimated(tab, show)
            // Without the tab, leave room below the panel for the sign's lower edge.
            val bottom = if (cameraAlert && !show) dp(SIGN_OVERHANG_DP + 2) else dp(2)
            cluster?.let { c -> if (c.paddingBottom != bottom) c.setPadding(c.paddingLeft, c.paddingTop, c.paddingRight, bottom) }
        }

        val roadEvent = trip.event?.takeIf { AlertPolicy.allowed(it, settings) && it.type != EventType.CAMERA }
        event?.visibility = if(settings.overlaySize == OverlaySize.EXTENDED && settings.overlayEvents && roadEvent != null) View.VISIBLE else View.GONE
        event?.text = roadEvent?.let { "${if(it.demo) L10n.text("Дорожные работы") else it.title}\n${it.meters?.let { d -> Format.distance(d) } ?: "—"}" }
        view.contentDescription = L10n.text("{0}Скорость {1} {2}", if(trip.demo) L10n.text("Демонстрация. ") else "", speed?.text, settings.unit.label)
        view.post { constrain() }
    }

    /** Switches the panel between the compact layout and the camera layout from the mockup. */
    private fun applyMode(view: View, settings: SettingsUiState, camera: Boolean) {
        val panelView = panel ?: return
        if (cameraMode == camera) {
            if (!camera) panelView.background = normalBackground(settings)
            return
        }
        cameraMode = camera
        val numbersLp = numbers?.layoutParams as? LinearLayout.LayoutParams
        val signLp = sign?.layoutParams as? LinearLayout.LayoutParams
        val panelLp = panelView.layoutParams
        if (camera) {
            // Symmetric slots keep the sign (and the tab under it) centred.
            numbersLp?.width = dp(CAMERA_SLOT_DP)
            signLp?.apply { width = dp(SIGN_BIG_DP); height = dp(SIGN_BIG_DP); leftMargin = dp(8); rightMargin = dp(8) }
            panelLp?.height = dp(SIGN_BIG_DP - 2 * SIGN_OVERHANG_DP)
            panelView.setPadding(dp(12), 0, dp(12), 0)
            cluster?.setPadding(dp(4), dp(SIGN_OVERHANG_DP + 2), dp(4), dp(2))
            sign?.textSize = 34f
            setVisibleAnimated(cameraHead, true)
            startWarning(panelView, settings)
        } else {
            numbersLp?.width = LinearLayout.LayoutParams.WRAP_CONTENT
            signLp?.apply { width = dp(48); height = dp(48); leftMargin = dp(12); rightMargin = 0 }
            panelLp?.height = LinearLayout.LayoutParams.WRAP_CONTENT
            panelView.setPadding(dp(12), dp(8), dp(12), dp(8))
            cluster?.setPadding(dp(4), 0, dp(4), dp(2))
            sign?.textSize = 22f
            setVisibleAnimated(cameraHead, false)
            warningAnimator?.cancel(); warningAnimator = null
            panelView.background = normalBackground(settings)
        }
        numbers?.layoutParams = numbersLp
        sign?.layoutParams = signLp
        panelView.layoutParams = panelLp
        view.requestLayout()
    }

    private fun startWarning(panelView: View, settings: SettingsUiState) {
        val glow = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(Color.TRANSPARENT); setStroke(dp(4), Color.argb(120, 255, 48, 88)) }
        val face = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(fillColor(settings)); setStroke(dp(4), red) }
        panelView.background = LayerDrawable(arrayOf(glow, face)).apply { setLayerInset(1, dp(3), dp(3), dp(3), dp(3)) }
        warningAnimator?.cancel()
        warningAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { animation ->
                val pulse = animation.animatedValue as Float
                glow.setStroke(dp(4), Color.argb((70 + 150 * pulse).toInt(), 255, 48, 88))
                panelView.invalidate()
            }
            start()
        }
    }

    private fun setVisibleAnimated(target: View?, visible: Boolean) {
        val v = target ?: return
        if (visible == (v.visibility == View.VISIBLE)) return
        v.animate().cancel()
        if (visible) {
            v.alpha = 0f; v.visibility = View.VISIBLE
            v.animate().alpha(1f).setDuration(220).start()
        } else {
            v.visibility = View.GONE; v.alpha = 1f
        }
    }

    private fun nearestCameraEvent(trip: TripDashboardUiState, settings: SettingsUiState): RoadEventUiModel? =
        trip.nearbyEvents.asSequence()
            .filter { it.type == EventType.CAMERA && AlertPolicy.allowed(it, settings) }
            .minByOrNull { it.meters ?: Double.MAX_VALUE }

    private fun normalBackground(settings: SettingsUiState) = GradientDrawable().apply {
        cornerRadius = dp(18).toFloat()
        setColor(fillColor(settings))
        setStroke(dp(1), if (settings.lightTheme) Color.rgb(0, 127, 140) else Color.rgb(0, 180, 195))
    }

    fun hide() {
        warningAnimator?.cancel()
        warningAnimator = null
        cameraMode = null
        root?.let { runCatching { wm.removeView(it) } }
        root = null; params = null; cluster = null; panel = null; numbers = null
        speed = null; unit = null; sign = null; truckSign = null; cameraHead = null; distanceTab = null; event = null
        mutableVisible.value = false
    }

    private companion object {
        const val CAMERA_SLOT_DP = 76
        const val SIGN_BIG_DP = 88
        const val SIGN_OVERHANG_DP = 10
    }
}
