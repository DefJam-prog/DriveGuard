package com.astrovno.driveguard.service
import com.astrovno.driveguard.core.L10n

import android.animation.ValueAnimator
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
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
import android.view.animation.DecelerateInterpolator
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

@Singleton class OverlayController @Inject constructor(@ApplicationContext private val context: Context, private val preferences: SettingsRepository) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var speed: TextView? = null
    private var unit: TextView? = null
    private var sign: TextView? = null
    private var cameraHead: ImageView? = null
    private var cameraHeadAnimator: ValueAnimator? = null
    private var cameraHeadVisible = false
    private var cameraFacesViewer = true
    private var event: TextView? = null
    private var menu: LinearLayout? = null
    private var menuViewport: ScrollView? = null
    private var cameraWarningActive = false
    private var warningAnimator: ValueAnimator? = null
    private var warningGlow: GradientDrawable? = null
    private var warningFace: GradientDrawable? = null
    private var visualCameraApproach = false
    private var latest = SettingsUiState()
    private var latestTrip = TripDashboardUiState()
    private val mutableVisible = MutableStateFlow(false)
    val visible = mutableVisible.asStateFlow()
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private fun dp(value: Float) = (value * context.resources.displayMetrics.density).toInt()
    fun allowed() = Settings.canDrawOverlays(context)
    private fun label(size: Float, bold: Boolean = false) = TextView(context).apply {
        textSize = size; setTextColor(if (latest.lightTheme) Color.rgb(16, 44, 55) else Color.WHITE); gravity = Gravity.CENTER
        if(bold) typeface = Typeface.create("sans-serif", Typeface.BOLD)
        fontFeatureSettings = "tnum"
    }
    fun show(trip: TripDashboardUiState, settings: SettingsUiState) {
        if(!trip.active || !allowed()) return
        latest = settings; latestTrip = trip
        if(root != null) { render(trip, settings); return }
        val view = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12),dp(8),dp(12),dp(8)); elevation = 0f }
        val row = object : LinearLayout(context) {
            override fun performClick(): Boolean = super.performClick()
        }.apply { gravity = Gravity.CENTER_VERTICAL }
        val numbers = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; minimumWidth = dp(60) }
        speed = label(38f, true); unit = label(12f)
        numbers.addView(speed); numbers.addView(unit); row.addView(numbers)
        sign = label(22f, true).apply { setTextColor(Color.BLACK); gravity = Gravity.CENTER }
        row.addView(sign, LinearLayout.LayoutParams(dp(48),dp(48)).apply { leftMargin = dp(12) })
        cameraHead = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            isFocusable = false
            contentDescription = L10n.text("Обнаружена камера скорости")
        }
        row.addView(cameraHead, LinearLayout.LayoutParams(0, dp(58)).apply { leftMargin = dp(4) })
        view.addView(row)
        event = label(14f).apply { setTextColor(if (settings.lightTheme) Color.rgb(0, 127, 140) else Color.rgb(0,220,232)); maxWidth = dp(210) }
        view.addView(event)
        menu = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        fun action(text: String, primary: Boolean = false, click: () -> Unit) {
            val red = Color.rgb(255, 66, 66)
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
                        setColor(red)
                        setStroke(dp(1), Color.rgb(255, 110, 110))
                    } else {
                        setColor(if (settings.lightTheme) Color.argb(235, 255, 255, 255) else Color.argb(175, 21, 38, 50))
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
        view.addView(menuViewport, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT).apply {
            title = "DriveGuard overlay"
            gravity = Gravity.TOP or Gravity.START; x = settings.overlayX; y = settings.overlayY
        }
        params = lp; root = view
        var initialX = 0; var initialY = 0; var downX = 0f; var downY = 0f; var moved = false
        var lastTapAt = 0L
        var pendingTap: Runnable? = null
        fun openMenu() { menuViewport?.visibility = if(menuViewport?.visibility == View.VISIBLE) View.GONE else View.VISIBLE; view.post { constrain() } }
        row.setOnTouchListener { _, e ->
            when(e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { initialX = lp.x; initialY = lp.y; downX = e.rawX; downY = e.rawY; moved = false; true }
                MotionEvent.ACTION_MOVE -> { val dx = e.rawX - downX; val dy = e.rawY - downY; if(abs(dx) + abs(dy) > dp(6)) moved = true; lp.x = initialX + dx.toInt(); lp.y = initialY + dy.toInt(); constrain(); true }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        pendingTap?.let(row::removeCallbacks)
                        pendingTap = null
                        lastTapAt = 0L
                        savePosition()
                    }
                    else {
                        val now = SystemClock.uptimeMillis()
                        val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong()
                        if (lastTapAt != 0L && now - lastTapAt <= doubleTapTimeout) {
                            pendingTap?.let(row::removeCallbacks)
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
                            }.also { row.postDelayed(it, doubleTapTimeout) }
                        }
                    }
                    true
                }
                else -> false
            }
        }
        row.contentDescription = L10n.text("Плавающее окно DriveGuard. Нажмите для меню, дважды нажмите чтобы открыть приложение")
        row.isFocusable = true
        row.setOnClickListener { openMenu() }
        try { wm.addView(view, lp); mutableVisible.value = true; render(trip, settings); view.post { constrain() } }
        catch(_: RuntimeException) { root = null; mutableVisible.value = false }
    }
    fun setCameraApproachAlert(active: Boolean, facesViewer: Boolean) {
        visualCameraApproach = active
        cameraFacesViewer = facesViewer
        root?.let { view -> updateCameraWarning(view, latest, active || hasCameraEvent(latestTrip, latest)) }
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
        sign?.visibility = if(settings.overlaySize != OverlaySize.MINI && settings.overlayLimit) View.VISIBLE else View.GONE
        sign?.text = trip.limitKmh?.let { if(settings.unit == SpeedUnit.KMH) it.toString() else Format.speed(it / 3.6f, settings.unit) } ?: "—"
        sign?.setTextColor(if(trip.limitKmh == null) { if(settings.lightTheme) Color.rgb(82,109,121) else Color.LTGRAY } else Color.BLACK)
        sign?.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if(trip.limitKmh == null) { if(settings.lightTheme) Color.WHITE else Color.rgb(21,38,50) } else Color.WHITE); setStroke(dp(if(trip.limitKmh == null) 2 else 5), if(trip.limitKmh == null) { if(settings.lightTheme) Color.rgb(193,211,219) else Color.rgb(41,64,75) } else Color.rgb(255,66,66)) }
        val roadEvent = trip.event?.takeIf { AlertPolicy.allowed(it, settings) }
        event?.visibility = if(settings.overlaySize == OverlaySize.EXTENDED && settings.overlayEvents && roadEvent != null) View.VISIBLE else View.GONE
        event?.text = roadEvent?.let { "${if(it.demo) L10n.text("Дорожные работы") else it.title}\n${it.meters?.let { d -> Format.distance(d) } ?: "—"}" }
        val cameraAlert = visualCameraApproach || hasCameraEvent(trip, settings)
        updateCameraWarning(view, settings, cameraAlert)
        view.contentDescription = L10n.text("{0}Скорость {1} {2}", if(trip.demo) L10n.text("Демонстрация. ") else "", speed?.text, settings.unit.label)
        view.post { constrain() }
    }

    private fun updateCameraWarning(view: View, settings: SettingsUiState, active: Boolean) {
        updateCameraHead(view, active)
        val fill = if (settings.lightTheme) Color.argb((settings.overlayOpacity * 255).toInt(), 255, 255, 255)
            else Color.argb((settings.overlayOpacity * 255).toInt(), 8, 15, 22)
        if (active) {
            if (!cameraWarningActive) {
                cameraWarningActive = true
                val glow = GradientDrawable().apply {
                    cornerRadius = dp(20).toFloat()
                    setColor(Color.argb(8, 255, 66, 66))
                    setStroke(dp(2), Color.argb(120, 255, 66, 66))
                }
                val face = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(fill)
                }
                warningGlow = glow
                warningFace = face
                view.background = LayerDrawable(arrayOf(glow, face)).apply {
                    setLayerInset(1, dp(3), dp(3), dp(3), dp(3))
                }
                view.elevation = dp(10).toFloat()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    view.outlineAmbientShadowColor = Color.argb(55, 255, 66, 66)
                    view.outlineSpotShadowColor = Color.argb(75, 255, 66, 66)
                }
                warningAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1100L
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    addUpdateListener { animation ->
                        val pulse = animation.animatedValue as Float
                        glow.setColor(Color.argb((6 + 12 * pulse).toInt(), 255, 66, 66))
                        glow.setStroke(dp(2), Color.argb((112 + 96 * pulse).toInt(), 255, 66, 66))
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            val shadowAlpha = (28 + 40 * pulse).toInt()
                            view.outlineAmbientShadowColor = Color.argb(shadowAlpha, 255, 66, 66)
                            view.outlineSpotShadowColor = Color.argb(shadowAlpha + 10, 255, 66, 66)
                        }
                        view.invalidate()
                    }
                    start()
                }
            }
            warningFace?.setColor(fill)
        } else if (cameraWarningActive || warningAnimator != null) {
            cameraWarningActive = false
            warningAnimator?.cancel()
            warningAnimator = null
            warningGlow = null
            warningFace = null
            view.elevation = 0f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                view.outlineAmbientShadowColor = Color.BLACK
                view.outlineSpotShadowColor = Color.BLACK
            }
            view.background = normalBackground(settings)
        } else {
            view.background = normalBackground(settings)
        }
    }

    private fun updateCameraHead(view: View, active: Boolean) {
        val image = cameraHead ?: return
        val drawable = if (cameraFacesViewer) R.drawable.speed_camera_head_front_lidar_v1 else R.drawable.speed_camera_head_rear_lidar_v1
        if (active && image.tag != drawable) {
            image.setImageResource(drawable)
            image.tag = drawable
        }
        if (cameraHeadVisible == active) return
        cameraHeadVisible = active
        cameraHeadAnimator?.cancel()
        cameraHeadAnimator = null
        if (active) image.visibility = View.VISIBLE

        val layout = image.layoutParams as? LinearLayout.LayoutParams ?: return
        val startWidth = layout.width.coerceAtLeast(0)
        val endWidth = if (active) dp(68) else 0
        if (active) {
            image.alpha = 0f
            image.translationX = dp(22).toFloat()
            image.scaleX = .78f
            image.scaleY = .78f
        }
        val animator = ValueAnimator.ofInt(startWidth, endWidth).apply {
            duration = 420L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animation ->
                layout.width = animation.animatedValue as Int
                image.layoutParams = layout
                val progress = animation.animatedFraction
                if (active) {
                    image.alpha = progress
                    image.translationX = dp(22f * (1f - progress)).toFloat()
                    image.scaleX = .78f + .22f * progress
                    image.scaleY = .78f + .22f * progress
                } else {
                    image.alpha = 1f - progress
                    image.translationX = -dp(12f * progress).toFloat()
                    image.scaleX = 1f - .18f * progress
                    image.scaleY = 1f - .18f * progress
                }
                view.requestLayout()
                view.post { constrain() }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (cameraHeadAnimator !== animation) return
                    if (!active) image.visibility = View.GONE
                    image.alpha = if (active) 1f else 0f
                    image.translationX = 0f
                    image.scaleX = 1f
                    image.scaleY = 1f
                    cameraHeadAnimator = null
                    view.post { constrain() }
                }
            })
        }
        cameraHeadAnimator = animator
        animator.start()
    }

    private fun hasCameraEvent(trip: TripDashboardUiState, settings: SettingsUiState): Boolean =
        trip.cameraPromptId != null ||
            trip.event?.let { it.type == EventType.CAMERA && AlertPolicy.allowed(it, settings) } == true ||
            trip.nearbyEvents.any { it.type == EventType.CAMERA && AlertPolicy.allowed(it, settings) }

    private fun normalBackground(settings: SettingsUiState) = GradientDrawable().apply {
        cornerRadius = dp(18).toFloat()
        setColor(if (settings.lightTheme) Color.argb((settings.overlayOpacity * 255).toInt(), 255, 255, 255)
            else Color.argb((settings.overlayOpacity * 255).toInt(), 8, 15, 22))
        setStroke(dp(1), if (settings.lightTheme) Color.rgb(0, 127, 140) else Color.rgb(0, 180, 195))
    }

    fun hide() {
        cameraHeadAnimator?.cancel()
        cameraHeadAnimator = null
        cameraHead = null
        cameraHeadVisible = false
        warningAnimator?.cancel()
        warningAnimator = null
        warningGlow = null
        warningFace = null
        cameraWarningActive = false
        root?.let { runCatching { wm.removeView(it) } }
        root = null; params = null; mutableVisible.value = false
    }
}
