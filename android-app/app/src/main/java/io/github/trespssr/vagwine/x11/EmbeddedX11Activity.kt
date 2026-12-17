package io.github.trespssr.vagwine.x11

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.termux.x11.LorieView
import com.termux.x11.MainActivity
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.core.SettingsStore
import io.github.trespssr.vagwine.service.VagWineSessionService
import java.io.File
import kotlin.math.abs

/**
 * Full-screen embedded X11 surface activity running in `:x11`.
 *
 * Connects directly to [EmbeddedX11Runtime.cmdEntryPoint], adapts desktop aspect ratios for
 * phones and wide landscape car head units, and provides a collapsible floating micro-toolbar.
 */
class EmbeddedX11Activity : MainActivity() {
    private lateinit var lorieView: LorieView
    private lateinit var toolbarContainer: LinearLayout
    private lateinit var expandedBar: LinearLayout
    private lateinit var collapseToggle: TextView
    private lateinit var modeToggleBtn: TextView
    private lateinit var rightClickBtn: TextView
    private lateinit var keyboardBtn: TextView
    private lateinit var zoomResetBtn: TextView
    private lateinit var usbStatusPill: TextView
    private lateinit var stopBtn: TextView

    private var trackpadMode = false
    private var nextTapRightClick = false
    private var toolbarExpanded = false
    private var desktopW = 1024
    private var desktopH = 768

    private val uiHandler = Handler(Looper.getMainLooper())
    private var retryConnectPosted = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != EmbeddedX11Runtime.ACTION_USB_STATUS_CHANGED) return
            val label = intent.getStringExtra(EmbeddedX11Runtime.EXTRA_USB_LABEL) ?: return
            val connected = intent.getBooleanExtra(EmbeddedX11Runtime.EXTRA_USB_CONNECTED, false)
            updateUsbPill(label, connected)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        parseDesiredResolution()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        lorieView = LorieView(this).apply {
            activity = this@EmbeddedX11Activity
            setTargetResolution(desktopW, desktopH)
        }
        root.addView(
            lorieView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        setupGestureOverlay()
        buildFloatingToolbar(root)
        setContentView(root)
        applyImmersiveFullscreen()

        val (usbLabel, usbConnected) = EmbeddedX11Runtime.readPersistedUsbBanner(this)
        updateUsbPill(usbLabel, usbConnected)
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(EmbeddedX11Runtime.ACTION_USB_STATUS_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbReceiver, filter)
        }
    }

    override fun onStop() {
        runCatching { unregisterReceiver(usbReceiver) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        val (usbLabel, usbConnected) = EmbeddedX11Runtime.readPersistedUsbBanner(this)
        updateUsbPill(usbLabel, usbConnected)
        ensureConnectedToServer()
        lorieView.sendSurface()
        lorieView.requestFocus()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
            lorieView.sendSurface()
        }
    }

    override fun windowChanged(surface: Surface?) {
        EmbeddedX11Runtime.cmdEntryPoint?.windowChanged(surface)
    }

    override fun cursorWindowChanged(surface: Surface?) {
        EmbeddedX11Runtime.cmdEntryPoint?.cursorWindowChanged(surface)
    }

    private fun parseDesiredResolution() {
        val preset = EmbeddedX11Runtime.readPersistedGeometryPreset(this)
            ?: runCatching { SettingsStore(this).load().geometryPreset }.getOrDefault("1024x768")
        val parts = preset.lowercase().split("x")
        if (parts.size == 2) {
            val w = parts[0].toIntOrNull()
            val h = parts[1].toIntOrNull()
            if (w != null && h != null && w >= 640 && h >= 480) {
                desktopW = w
                desktopH = h
                return
            }
        }
        desktopW = 0
        desktopH = 0
    }

    private fun ensureConnectedToServer() {
        if (lorieView.isConnected) return
        val cmd = EmbeddedX11Runtime.cmdEntryPoint
        if (cmd == null) {
            val sock = File(PrebuiltLorieX11Host.socketDirFor(this), "X0")
            if (sock.exists() && !retryConnectPosted) {
                retryConnectPosted = true
                uiHandler.postDelayed({
                    retryConnectPosted = false
                    ensureConnectedToServer()
                }, 250L)
            }
            return
        }
        runCatching {
            val pfd = cmd.getXConnection()
            if (pfd != null) {
                lorieView.connectFd(pfd.detachFd())
                lorieView.sendSurface()
                lorieView.setTargetResolution(desktopW, desktopH)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestureOverlay() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        var activeDownX = 0f
        var activeDownY = 0f
        var lastMoveX = 0f
        var lastMoveY = 0f
        var movedSignificantly = false
        var directButtonDown = 0
        var scaling = false
        var twoFingerCandidate = false
        var twoFingerMaxCount = 1

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    scaling = true
                    val pt = lorieView.mapViewToFramebuffer(detector.focusX, detector.focusY)
                    val vp = lorieView.inputViewport
                    val fracX = if (vp.width() > 0) ((detector.focusX - vp.left) / vp.width()).coerceIn(0f, 1f) else 0.5f
                    val fracY = if (vp.height() > 0) ((detector.focusY - vp.top) / vp.height()).coerceIn(0f, 1f) else 0.5f
                    lorieView.setPinchZoomFocus(pt.x, pt.y, fracX, fracY)
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    lorieView.adjustZoomByFactor(detector.scaleFactor)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    scaling = false
                    lorieView.clearPinchZoomFocus()
                }
            },
        )

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onLongPress(e: MotionEvent) {
                    if (trackpadMode || scaling) return
                    val pt = lorieView.mapViewToFramebuffer(e.x, e.y)
                    if (directButtonDown != 0) {
                        lorieView.sendPointerEvent(pt.x, pt.y, directButtonDown, false, false)
                        directButtonDown = 0
                    }
                    lorieView.sendPointerEvent(pt.x, pt.y, LorieView.BUTTON_RIGHT, true, false)
                    lorieView.sendPointerEvent(pt.x, pt.y, LorieView.BUTTON_RIGHT, false, false)
                }
            },
        )

        lorieView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeDownX = event.x
                    activeDownY = event.y
                    lastMoveX = event.x
                    lastMoveY = event.y
                    movedSignificantly = false
                    twoFingerMaxCount = 1
                    twoFingerCandidate = false
                    if (!trackpadMode && !scaling) {
                        val pt = lorieView.mapViewToFramebuffer(event.x, event.y)
                        val btn = if (nextTapRightClick) LorieView.BUTTON_RIGHT else LorieView.BUTTON_LEFT
                        nextTapRightClick = false
                        updateRightClickBadge()
                        directButtonDown = btn
                        lorieView.sendPointerEvent(pt.x, pt.y, btn, true, false)
                    }
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    twoFingerMaxCount = maxOf(twoFingerMaxCount, event.pointerCount)
                    if (event.pointerCount == 2) {
                        twoFingerCandidate = true
                        if (directButtonDown != 0) {
                            val pt = lorieView.mapViewToFramebuffer(lastMoveX, lastMoveY)
                            lorieView.sendPointerEvent(pt.x, pt.y, directButtonDown, false, false)
                            directButtonDown = 0
                        }
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!scaling && event.pointerCount == 1) {
                        val dx = event.x - lastMoveX
                        val dy = event.y - lastMoveY
                        if (abs(event.x - activeDownX) > touchSlop || abs(event.y - activeDownY) > touchSlop) {
                            movedSignificantly = true
                        }
                        if (trackpadMode) {
                            lorieView.sendPointerEvent(dx * 1.4f, dy * 1.4f, LorieView.BUTTON_UNDEFINED, false, true)
                        } else if (directButtonDown != 0) {
                            val pt = lorieView.mapViewToFramebuffer(event.x, event.y)
                            lorieView.sendPointerEvent(pt.x, pt.y, directButtonDown, true, false)
                        }
                        lastMoveX = event.x
                        lastMoveY = event.y
                    }
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    if (trackpadMode && twoFingerCandidate && !movedSignificantly && twoFingerMaxCount == 2 && event.pointerCount == 2) {
                        val cur = lorieView.cursorPositionPoint
                        lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_RIGHT, true, false)
                        lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_RIGHT, false, false)
                        twoFingerCandidate = false
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (trackpadMode && !movedSignificantly && twoFingerMaxCount == 1 && !scaling) {
                        val btn = if (nextTapRightClick) LorieView.BUTTON_RIGHT else LorieView.BUTTON_LEFT
                        nextTapRightClick = false
                        updateRightClickBadge()
                        val cur: PointF = lorieView.cursorPositionPoint
                        lorieView.sendPointerEvent(cur.x, cur.y, btn, true, false)
                        lorieView.sendPointerEvent(cur.x, cur.y, btn, false, false)
                    } else if (directButtonDown != 0) {
                        val pt = lorieView.mapViewToFramebuffer(event.x, event.y)
                        lorieView.sendPointerEvent(pt.x, pt.y, directButtonDown, false, false)
                        directButtonDown = 0
                    }
                }
            }
            true
        }
    }

    private fun buildFloatingToolbar(root: FrameLayout) {
        toolbarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(200, 20, 24, 32))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.argb(90, 255, 255, 255))
            }
        }

        collapseToggle = makePillButton("Tools") {
            toolbarExpanded = !toolbarExpanded
            expandedBar.visibility = if (toolbarExpanded) View.VISIBLE else View.GONE
            collapseToggle.text = if (toolbarExpanded) "×" else "Tools"
        }

        expandedBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }

        modeToggleBtn = makePillButton(getString(R.string.display_touch_mode)) {
            trackpadMode = !trackpadMode
            modeToggleBtn.text = getString(
                if (trackpadMode) R.string.display_trackpad_mode else R.string.display_touch_mode,
            )
        }

        rightClickBtn = makePillButton(getString(R.string.display_right_click)) {
            if (trackpadMode) {
                val cur = lorieView.cursorPositionPoint
                lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_RIGHT, true, false)
                lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_RIGHT, false, false)
            } else {
                nextTapRightClick = !nextTapRightClick
                updateRightClickBadge()
            }
        }

        keyboardBtn = makePillButton(getString(R.string.display_keyboard)) {
            lorieView.toggleKeyboardVisible()
        }

        zoomResetBtn = makePillButton(getString(R.string.display_zoom_reset)) {
            lorieView.resetZoom()
        }

        usbStatusPill = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.argb(170, 38, 45, 58))
                cornerRadius = dp(12).toFloat()
            }
        }

        stopBtn = makePillButton(getString(R.string.display_stop), bgColor = Color.argb(220, 175, 42, 42)) {
            startService(
                Intent(this, VagWineSessionService::class.java).apply {
                    action = VagWineSessionService.ACTION_KILL_SESSION
                },
            )
            finish()
        }

        expandedBar.addView(modeToggleBtn, pillParams())
        expandedBar.addView(rightClickBtn, pillParams())
        expandedBar.addView(keyboardBtn, pillParams())
        expandedBar.addView(zoomResetBtn, pillParams())
        expandedBar.addView(usbStatusPill, pillParams())
        expandedBar.addView(stopBtn, pillParams())

        toolbarContainer.addView(collapseToggle)
        toolbarContainer.addView(expandedBar)

        root.addView(
            toolbarContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = dp(10)
                marginEnd = dp(10)
            },
        )
    }

    private fun updateRightClickBadge() {
        val bg = rightClickBtn.background as? GradientDrawable ?: return
        bg.setColor(
            if (nextTapRightClick) Color.argb(230, 34, 120, 196) else Color.argb(190, 44, 52, 68),
        )
    }

    private fun updateUsbPill(label: String, connected: Boolean) {
        if (!::usbStatusPill.isInitialized) return
        usbStatusPill.text = label
        val bg = usbStatusPill.background as? GradientDrawable ?: return
        bg.setColor(
            if (connected) Color.argb(200, 22, 115, 68) else Color.argb(180, 90, 50, 44),
        )
    }

    private fun makePillButton(
        label: String,
        bgColor: Int = Color.argb(190, 44, 52, 68),
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(Color.WHITE)
        setPadding(dp(10), dp(5), dp(10), dp(5))
        background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(12).toFloat()
        }
        setOnClickListener { onClick() }
    }

    private fun pillParams(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply {
        marginStart = dp(6)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun applyImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }
}
