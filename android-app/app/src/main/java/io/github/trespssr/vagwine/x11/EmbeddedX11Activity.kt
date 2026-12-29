package io.github.trespssr.vagwine.x11

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.termux.x11.LorieView
import com.termux.x11.MainActivity
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.core.WallpaperManager
import io.github.trespssr.vagwine.model.WallpaperMode
import io.github.trespssr.vagwine.service.VagWineSessionService
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Full-screen embedded X11 surface activity running in `:x11`.
 */
class EmbeddedX11Activity : MainActivity() {
    private lateinit var wallpaperView: ImageView
    private lateinit var lorieView: LorieView
    private lateinit var toolbarContainer: LinearLayout
    private lateinit var expandedScroll: HorizontalScrollView
    private lateinit var expandedBar: LinearLayout
    private lateinit var collapseToggle: TextView
    private lateinit var modeToggleBtn: TextView
    private lateinit var rightClickBtn: TextView
    private lateinit var keyboardBtn: TextView
    private lateinit var zoomResetBtn: TextView
    private lateinit var nextWindowBtn: TextView
    private lateinit var usbStatusPill: TextView
    private lateinit var stopBtn: TextView

    private var trackpadMode = true
    private var nextTapRightClick = false
    private var toolbarExpanded = false
    private var desktopW = 0
    private var desktopH = 0
    private var wallpaperMode = WallpaperMode.DEFAULT

    private val uiHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vagwine-x11-bg").apply { isDaemon = true }
    }
    private var connectRetryCount = 0
    private var connectRetryRunnable: Runnable? = null
    private var backdropBitmap: Bitmap? = null
    private var lastBackingWpMode: WallpaperMode? = null
    private var lastBackingWpW = -1
    private var lastBackingWpH = -1
    private var lastBackingWpCustomMtime = -1L
    private var pendingHoldDragRunnable: Runnable? = null
    private var trackpadLeftHeld = false
    private var directButtonDown = 0
    private var directTapSnapper = DirectTouchDoubleTapSnapper()
    private var lastMoveX = 0f
    private var lastMoveY = 0f
    private val mainSurfaceSlot = SurfaceSlotTracker()
    private val cursorSurfaceSlot = SurfaceSlotTracker()
    private var usbDisconnectToastShown = false

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                EmbeddedX11Runtime.ACTION_USB_STATUS_CHANGED -> {
                    val label = intent.getStringExtra(EmbeddedX11Runtime.EXTRA_USB_LABEL) ?: return
                    val defaultState = if (intent.getBooleanExtra(EmbeddedX11Runtime.EXTRA_USB_CONNECTED, false)) {
                        EmbeddedX11Runtime.USB_STATE_CONNECTED
                    } else {
                        EmbeddedX11Runtime.USB_STATE_NONE
                    }
                    val state = intent.getIntExtra(EmbeddedX11Runtime.EXTRA_USB_STATE, defaultState)
                    updateUsbPill(label, state)
                }
                EmbeddedX11Runtime.ACTION_SESSION_STOPPED -> {
                    finish()
                }
                EmbeddedX11Runtime.ACTION_X11_READY -> {
                    ensureConnectedToServer()
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        reloadDisplayPreferences()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        wallpaperView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
        }
        root.addView(
            wallpaperView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        lorieView = LorieView(this).apply {
            activity = this@EmbeddedX11Activity
            setTargetResolution(desktopW, desktopH)
            setOnFramebufferResizeListener { fbW, fbH ->
                scheduleX11Wallpaper(fbW, fbH)
            }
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
        root.setOnApplyWindowInsetsListener { _, insets ->
            val topInset: Int
            val leftInset: Int
            val rightInset: Int
            val imeBottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sysInsets = insets.getInsets(WindowInsets.Type.systemBars())
                val cutoutInsets = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout())
                val safeInsets = if (isInMultiWindowMode) {
                    val mw = insets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.displayCutout() or
                            WindowInsets.Type.captionBar() or
                            WindowInsets.Type.statusBars(),
                    )
                    android.graphics.Insets.max(sysInsets, mw)
                } else {
                    android.graphics.Insets.max(sysInsets, cutoutInsets)
                }
                topInset = safeInsets.top
                leftInset = safeInsets.left
                rightInset = safeInsets.right
                imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
            } else {
                val cutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) insets.displayCutout else null
                @Suppress("DEPRECATION")
                val sysTop = if (isInMultiWindowMode) insets.systemWindowInsetTop else 0
                topInset = maxOf(cutout?.safeInsetTop ?: 0, sysTop)
                leftInset = cutout?.safeInsetLeft ?: 0
                rightInset = cutout?.safeInsetRight ?: 0
                @Suppress("DEPRECATION")
                val sysBottom = insets.systemWindowInsetBottom
                @Suppress("DEPRECATION")
                val stableBottom = insets.stableInsetBottom
                imeBottom = (sysBottom - stableBottom).coerceAtLeast(0)
            }
            (toolbarContainer.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                val newTop = dp(10) + topInset
                val newStart = dp(10) + leftInset
                val newEnd = dp(10) + rightInset
                if (lp.topMargin != newTop || lp.marginStart != newStart || lp.marginEnd != newEnd) {
                    lp.topMargin = newTop
                    lp.marginStart = newStart
                    lp.marginEnd = newEnd
                    toolbarContainer.layoutParams = lp
                }
            }
            lorieView.setObscuredBottom(imeBottom)
            insets
        }
        setContentView(root)
        root.requestApplyInsets()
        applyImmersiveFullscreen()
        refreshBackingWallpaperView()

        val usbSnap = EmbeddedX11Runtime.readPersistedUsbBannerState(this, getString(R.string.display_usb_none))
        updateUsbPill(usbSnap.label, usbSnap.state)
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(EmbeddedX11Runtime.ACTION_USB_STATUS_CHANGED)
            addAction(EmbeddedX11Runtime.ACTION_SESSION_STOPPED)
            addAction(EmbeddedX11Runtime.ACTION_X11_READY)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(sessionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(sessionReceiver, filter)
        }
    }

    override fun onStop() {
        cancelConnectRetry()
        runCatching { unregisterReceiver(sessionReceiver) }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        reloadDisplayPreferences()
        lorieView.setTargetResolution(desktopW, desktopH)
        refreshBackingWallpaperView()
    }

    override fun onPause() {
        releaseActivePointerInteractions()
        if (::lorieView.isInitialized) {
            lorieView.setPaused(true)
        }
        super.onPause()
    }

    private fun releaseActivePointerInteractions() {
        pendingHoldDragRunnable?.let { uiHandler.removeCallbacks(it) }
        pendingHoldDragRunnable = null
        directTapSnapper.reset()
        if (!::lorieView.isInitialized) {
            trackpadLeftHeld = false
            directButtonDown = 0
            return
        }
        if (trackpadLeftHeld) {
            val cur = lorieView.cursorPositionPoint
            lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_LEFT, false, false)
            trackpadLeftHeld = false
        }
        if (directButtonDown != 0) {
            val pt = lorieView.mapViewToFramebuffer(lastMoveX, lastMoveY)
            lorieView.sendPointerEvent(pt.x, pt.y, directButtonDown, false, false)
            directButtonDown = 0
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        reloadDisplayPreferences()
        lorieView.setPaused(false)
        lorieView.setTargetResolution(desktopW, desktopH)
        refreshBackingWallpaperView()
        val usbSnap = EmbeddedX11Runtime.readPersistedUsbBannerState(this, getString(R.string.display_usb_none))
        updateUsbPill(usbSnap.label, usbSnap.state)
        connectRetryCount = 0
        ensureConnectedToServer()
        lorieView.sendSurface()
        lorieView.requestFocus()
        val fb = lorieView.framebufferSize
        if (fb.x > 0 && fb.y > 0) {
            scheduleX11Wallpaper(fb.x, fb.y)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveFullscreen()
        lorieView.setTargetResolution(desktopW, desktopH)
        refreshBackingWallpaperView()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
            lorieView.sendSurface()
            lorieView.checkClipboardChange()
        }
    }

    @Suppress("DEPRECATION")
    @Deprecated("Handled for legacy back press compatibility on minSdk 26/targetSdk 28")
    override fun onBackPressed() {
        // Leave the X11 session running in the foreground service so the user can jump back in.
        finish()
    }

    override fun onDestroy() {
        windowChanged(null, 0, 0)
        cursorWindowChanged(null, 0, 0)
        cancelConnectRetry()
        pendingHoldDragRunnable?.let { uiHandler.removeCallbacks(it) }
        pendingHoldDragRunnable = null
        bgExecutor.shutdownNow()
        if (::wallpaperView.isInitialized) {
            wallpaperView.setImageBitmap(null)
        }
        backdropBitmap = null
        lastBackingWpMode = null
        lastBackingWpW = -1
        lastBackingWpH = -1
        lastBackingWpCustomMtime = -1L
        super.onDestroy()
    }

    override fun windowChanged(surface: Surface?) {
        windowChanged(surface, 0, 0)
    }

    override fun windowChanged(surface: Surface?, width: Int, height: Int) {
        LorieSurfaceBridge.dispatchSurfaceChange(
            slotName = "main",
            tracker = mainSurfaceSlot,
            cmd = EmbeddedX11Runtime.cmdEntryPoint,
            surface = surface,
            width = width,
            height = height,
        ) { cmd, delivered ->
            cmd.windowChanged(delivered)
        }
    }

    override fun cursorWindowChanged(surface: Surface?) {
        cursorWindowChanged(surface, 0, 0)
    }

    override fun cursorWindowChanged(surface: Surface?, width: Int, height: Int) {
        LorieSurfaceBridge.dispatchSurfaceChange(
            slotName = "cursor",
            tracker = cursorSurfaceSlot,
            cmd = EmbeddedX11Runtime.cmdEntryPoint,
            surface = surface,
            width = width,
            height = height,
        ) { cmd, delivered ->
            cmd.cursorWindowChanged(delivered)
        }
    }

    private fun reloadDisplayPreferences() {
        val preset = EmbeddedX11Runtime.readPersistedGeometryPreset(this).orEmpty()
        val parts = preset.lowercase().split("x")
        if (parts.size == 2) {
            val w = parts[0].toIntOrNull()
            val h = parts[1].toIntOrNull()
            if (w != null && h != null && w >= 640 && h >= 480) {
                desktopW = w
                desktopH = h
            } else {
                desktopW = 0
                desktopH = 0
            }
        } else {
            desktopW = 0
            desktopH = 0
        }
        wallpaperMode = EmbeddedX11Runtime.readPersistedWallpaperMode(this)
    }

    private fun runBg(task: () -> Unit) {
        if (bgExecutor.isShutdown || isDestroyed || isFinishing) return
        runCatching { bgExecutor.execute(task) }
    }

    private fun refreshBackingWallpaperView() {
        if (!::wallpaperView.isInitialized || bgExecutor.isShutdown || isDestroyed || isFinishing) return
        val metrics = resources.displayMetrics
        val targetW = maxOf(640, metrics.widthPixels / 2)
        val targetH = maxOf(480, metrics.heightPixels / 2)
        val mode = wallpaperMode
        val customMtime = if (mode == WallpaperMode.CUSTOM) {
            WallpaperManager.customWallpaperFile(applicationContext).lastModified()
        } else {
            0L
        }
        if (mode == lastBackingWpMode &&
            targetW == lastBackingWpW &&
            targetH == lastBackingWpH &&
            customMtime == lastBackingWpCustomMtime
        ) {
            return
        }
        lastBackingWpMode = mode
        lastBackingWpW = targetW
        lastBackingWpH = targetH
        lastBackingWpCustomMtime = customMtime
        runBg {
            val bmp = WallpaperManager.renderWallpaperBitmap(applicationContext, mode, targetW, targetH)
            uiHandler.post {
                if (isDestroyed || isFinishing) {
                    bmp.recycle()
                    return@post
                }
                backdropBitmap = bmp
                wallpaperView.setImageBitmap(bmp)
            }
        }
    }

    private fun scheduleX11Wallpaper(fbW: Int, fbH: Int) {
        if (fbW <= 0 || fbH <= 0) return
        val sockPath = PrebuiltLorieX11Host.expectedSocketPath(this, 0)
        val mode = wallpaperMode
        runBg {
            if (!File(sockPath).exists()) return@runBg
            val customMtime = if (mode == WallpaperMode.CUSTOM) {
                WallpaperManager.customWallpaperFile(applicationContext).lastModified()
            } else {
                0L
            }
            val prev = EmbeddedX11Runtime.getWallpaperState()
            if (fbW == prev.width &&
                fbH == prev.height &&
                mode == prev.mode &&
                customMtime == prev.customMtime &&
                prev.pixmapId != 0
            ) {
                return@runBg
            }
            val newId = WallpaperManager.applyX11RootWallpaper(
                context = applicationContext,
                socketPath = sockPath,
                width = fbW,
                height = fbH,
                mode = mode,
                previousPixmapId = prev.pixmapId,
            )
            if (newId != 0) {
                EmbeddedX11Runtime.updateWallpaperState(
                    pixmapId = newId,
                    width = fbW,
                    height = fbH,
                    mode = mode,
                    customMtime = customMtime,
                )
            }
        }
    }

    private fun cancelConnectRetry() {
        connectRetryRunnable?.let { uiHandler.removeCallbacks(it) }
        connectRetryRunnable = null
        connectRetryCount = 0
    }

    private fun ensureConnectedToServer() {
        if (isFinishing || isDestroyed) return
        if (lorieView.isConnected) {
            cancelConnectRetry()
            return
        }
        val cmd = EmbeddedX11Runtime.cmdEntryPoint
        if (cmd != null) {
            val connected = runCatching {
                val pfd = cmd.getXConnection()
                if (pfd != null) {
                    cancelConnectRetry()
                    lorieView.connectFd(pfd.detachFd())
                    lorieView.sendSurface()
                    lorieView.setTargetResolution(desktopW, desktopH)
                    val fb = lorieView.framebufferSize
                    if (fb.x > 0 && fb.y > 0) {
                        scheduleX11Wallpaper(fb.x, fb.y)
                    }
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (connected) return
        }
        // Do not unilaterally start EmbeddedX11Service here; VagWineSessionService owns the X11 server lifecycle.
        if (connectRetryCount < 16 && connectRetryRunnable == null) {
            connectRetryCount++
            val runnable = Runnable {
                connectRetryRunnable = null
                ensureConnectedToServer()
            }
            connectRetryRunnable = runnable
            uiHandler.postDelayed(runnable, 250L)
        } else if (connectRetryCount >= 16 && EmbeddedX11Runtime.cmdEntryPoint == null) {
            finish()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestureOverlay() {
        val viewConfig = ViewConfiguration.get(this)
        val touchSlop = viewConfig.scaledTouchSlop.toFloat()
        val doubleTapSlop = viewConfig.scaledDoubleTapSlop.toFloat()
        val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong()
        directTapSnapper = DirectTouchDoubleTapSnapper(
            maxIntervalMs = maxOf(doubleTapTimeout, DirectTouchDoubleTapSnapper.DEFAULT_MAX_INTERVAL_MS),
        )

        var activeDownX = 0f
        var activeDownY = 0f
        var movedSignificantly = false
        var scaling = false
        var pendingSecondTapDrag = false
        var lastSingleTapUpTime = 0L
        var lastSingleTapX = 0f
        var lastSingleTapY = 0f

        var twoFingerCandidate = false
        var twoFingerMaxCount = 1
        var twoFingerStartSpan = 0f
        var lastTwoFingerMidY = 0f
        var scrollAccumY = 0f
        var twoFingerScrolled = false

        fun cancelPendingHoldDrag() {
            pendingHoldDragRunnable?.let { uiHandler.removeCallbacks(it) }
            pendingHoldDragRunnable = null
        }

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (twoFingerScrolled) return false
                    cancelPendingHoldDrag()
                    directTapSnapper.reset()
                    pendingSecondTapDrag = false
                    twoFingerCandidate = false
                    movedSignificantly = true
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
        ).apply {
            isQuickScaleEnabled = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                isStylusScaleEnabled = false
            }
        }

        var directTapSuppressed = false
        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onLongPress(e: MotionEvent) {
                    if (trackpadMode || scaling || movedSignificantly) return
                    directTapSuppressed = true
                    directTapSnapper.reset()
                    lorieView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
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
                    twoFingerScrolled = false
                    scrollAccumY = 0f
                    pendingSecondTapDrag = false
                    cancelPendingHoldDrag()

                    if (trackpadMode && !scaling) {
                        val now = SystemClock.uptimeMillis()
                        val tapWindowMs = maxOf(doubleTapTimeout, 480L)
                        val isSecondTap = !nextTapRightClick &&
                            (now - lastSingleTapUpTime) <= tapWindowMs &&
                            hypot(event.x - lastSingleTapX, event.y - lastSingleTapY) <= doubleTapSlop * 1.35f
                        if (isSecondTap) {
                            // Wait for movement before engaging left-drag so we avoid Win32 double-click on title bars.
                            pendingSecondTapDrag = true
                        } else if (!nextTapRightClick) {
                            val holdRunnable = Runnable {
                                pendingHoldDragRunnable = null
                                if (!trackpadMode || scaling || movedSignificantly || twoFingerMaxCount > 1 || trackpadLeftHeld) {
                                    return@Runnable
                                }
                                trackpadLeftHeld = true
                                lorieView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                val cur = lorieView.cursorPositionPoint
                                lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_LEFT, true, false)
                            }
                            pendingHoldDragRunnable = holdRunnable
                            uiHandler.postDelayed(holdRunnable, 260L)
                        }
                    } else if (!trackpadMode && !scaling) {
                        directTapSuppressed = false
                        directButtonDown = 0
                        val rawPt = lorieView.mapViewToFramebuffer(event.x, event.y)
                        val hoverPt = if (!nextTapRightClick) {
                            directTapSnapper.previewHover(rawPt.x, rawPt.y, SystemClock.uptimeMillis())
                        } else {
                            DirectTouchDoubleTapSnapper.SnapResult(rawPt.x, rawPt.y, false)
                        }
                        // Hover first; defer left-button press until drag or tap release so long-press right-click never fires a click.
                        lorieView.sendPointerEvent(hoverPt.fbX, hoverPt.fbY, LorieView.BUTTON_UNDEFINED, false, false)
                    }
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    twoFingerMaxCount = maxOf(twoFingerMaxCount, event.pointerCount)
                    cancelPendingHoldDrag()
                    directTapSnapper.reset()
                    pendingSecondTapDrag = false
                    if (event.pointerCount == 2) {
                        twoFingerCandidate = true
                        twoFingerScrolled = false
                        scrollAccumY = 0f
                        lastTwoFingerMidY = (event.getY(0) + event.getY(1)) * 0.5f
                        twoFingerStartSpan = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
                        if (trackpadLeftHeld) {
                            val cur = lorieView.cursorPositionPoint
                            lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_LEFT, false, false)
                            trackpadLeftHeld = false
                        }
                        if (directButtonDown != 0) {
                            val pt = lorieView.mapViewToFramebuffer(lastMoveX, lastMoveY)
                            lorieView.sendPointerEvent(pt.x, pt.y, directButtonDown, false, false)
                            directButtonDown = 0
                        }
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount == 2 && trackpadMode && !scaling) {
                        val curMidY = (event.getY(0) + event.getY(1)) * 0.5f
                        val curSpan = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
                        val spanDelta = abs(curSpan - twoFingerStartSpan)
                        val dyMid = curMidY - lastTwoFingerMidY
                        if (abs(dyMid) > touchSlop * 0.6f && spanDelta < touchSlop * 2.2f) {
                            twoFingerScrolled = true
                            movedSignificantly = true
                        }
                        if (twoFingerScrolled) {
                            scrollAccumY += dyMid
                            val stepPx = dp(20).toFloat().coerceAtLeast(12f)
                            while (abs(scrollAccumY) >= stepPx) {
                                val wheelDelta = if (scrollAccumY > 0f) 40f else -40f
                                lorieView.sendPointerEvent(0f, wheelDelta, LorieView.BUTTON_SCROLL, false, true)
                                scrollAccumY += if (scrollAccumY > 0f) -stepPx else stepPx
                            }
                        }
                        lastTwoFingerMidY = curMidY
                    } else if (!scaling && event.pointerCount == 1 && twoFingerMaxCount == 1) {
                        val dx = event.x - lastMoveX
                        val dy = event.y - lastMoveY
                        val totalDist = hypot(event.x - activeDownX, event.y - activeDownY)
                        if (totalDist > touchSlop) {
                            movedSignificantly = true
                            cancelPendingHoldDrag()
                        }
                        if (trackpadMode && pendingSecondTapDrag && !trackpadLeftHeld && totalDist > touchSlop * 0.55f) {
                            pendingSecondTapDrag = false
                            cancelPendingHoldDrag()
                            trackpadLeftHeld = true
                            lastSingleTapUpTime = 0L
                            // Nudge >4px horizontally before pressing left button so Win32 SM_CXDOUBLECLK doesn't maximize/collapse.
                            lorieView.sendPointerEvent(4f, 0f, LorieView.BUTTON_UNDEFINED, false, true)
                            lorieView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            val cur = lorieView.cursorPositionPoint
                            lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_LEFT, true, false)
                        }
                        if (trackpadMode && !(pendingSecondTapDrag && !trackpadLeftHeld)) {
                            val vp = lorieView.inputViewport
                            val fb = lorieView.framebufferSize
                            val zoomFactor = (lorieView.zoomPercent / 100f).coerceIn(1f, 3.5f)
                            val scaleX = (fb.x.toFloat() / maxOf(1, vp.width()).toFloat()) / zoomFactor
                            val scaleY = (fb.y.toFloat() / maxOf(1, vp.height()).toFloat()) / zoomFactor
                            val density = maxOf(1f, resources.displayMetrics.density)
                            val distDp = hypot(dx, dy) / density
                            val gain = when {
                                distDp < 3f -> 0.72f
                                distDp < 14f -> 0.92f
                                else -> 1.25f
                            }
                            lorieView.sendPointerEvent(
                                dx * scaleX * gain,
                                dy * scaleY * gain,
                                LorieView.BUTTON_UNDEFINED,
                                false,
                                true,
                            )
                        } else if (!trackpadMode) {
                            if (directButtonDown == 0 && !directTapSuppressed && totalDist > touchSlop * 0.6f) {
                                movedSignificantly = true
                                directTapSnapper.reset()
                                val startPt = lorieView.mapViewToFramebuffer(activeDownX, activeDownY)
                                val btn = if (nextTapRightClick) LorieView.BUTTON_RIGHT else LorieView.BUTTON_LEFT
                                nextTapRightClick = false
                                updateRightClickBadge()
                                directButtonDown = btn
                                lorieView.sendPointerEvent(startPt.x, startPt.y, LorieView.BUTTON_UNDEFINED, false, false)
                                lorieView.sendPointerEvent(startPt.x, startPt.y, btn, true, false)
                            }
                            if (directButtonDown != 0) {
                                val pt = lorieView.mapViewToFramebuffer(event.x, event.y)
                                // Move without re-sending buttonDown=true on every drag sample.
                                lorieView.sendPointerEvent(pt.x, pt.y, LorieView.BUTTON_UNDEFINED, false, false)
                            }
                        }
                        lastMoveX = event.x
                        lastMoveY = event.y
                    }
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    cancelPendingHoldDrag()
                    if (trackpadMode && twoFingerCandidate && !twoFingerScrolled && !movedSignificantly && twoFingerMaxCount == 2 && event.pointerCount == 2) {
                        val cur = lorieView.cursorPositionPoint
                        lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_RIGHT, true, false)
                        lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_RIGHT, false, false)
                        twoFingerCandidate = false
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cancelPendingHoldDrag()
                    if (trackpadLeftHeld) {
                        val cur = lorieView.cursorPositionPoint
                        lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_LEFT, false, false)
                        trackpadLeftHeld = false
                        pendingSecondTapDrag = false
                        lastSingleTapUpTime = 0L
                    } else if (trackpadMode && pendingSecondTapDrag && event.actionMasked == MotionEvent.ACTION_UP) {
                        pendingSecondTapDrag = false
                        lastSingleTapUpTime = 0L
                        val cur: PointF = lorieView.cursorPositionPoint
                        lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_LEFT, true, false)
                        lorieView.sendPointerEvent(cur.x, cur.y, LorieView.BUTTON_LEFT, false, false)
                    } else if (trackpadMode && !movedSignificantly && twoFingerMaxCount == 1 && !scaling && event.actionMasked == MotionEvent.ACTION_UP) {
                        val btn = if (nextTapRightClick) LorieView.BUTTON_RIGHT else LorieView.BUTTON_LEFT
                        nextTapRightClick = false
                        updateRightClickBadge()
                        val cur: PointF = lorieView.cursorPositionPoint
                        lorieView.sendPointerEvent(cur.x, cur.y, btn, true, false)
                        lorieView.sendPointerEvent(cur.x, cur.y, btn, false, false)
                        if (btn == LorieView.BUTTON_LEFT) {
                            lastSingleTapUpTime = SystemClock.uptimeMillis()
                            lastSingleTapX = event.x
                            lastSingleTapY = event.y
                        }
                    } else if (!trackpadMode) {
                        val pt = lorieView.mapViewToFramebuffer(event.x, event.y)
                        if (directButtonDown != 0) {
                            directTapSnapper.reset()
                            lorieView.sendPointerEvent(pt.x, pt.y, directButtonDown, false, false)
                            directButtonDown = 0
                        } else if (!directTapSuppressed && twoFingerMaxCount == 1 && !scaling && event.actionMasked == MotionEvent.ACTION_UP) {
                            val btn = if (nextTapRightClick) LorieView.BUTTON_RIGHT else LorieView.BUTTON_LEFT
                            nextTapRightClick = false
                            updateRightClickBadge()
                            if (btn == LorieView.BUTTON_LEFT) {
                                val clickPt = directTapSnapper.commitTap(pt.x, pt.y, SystemClock.uptimeMillis())
                                lorieView.sendPointerEvent(clickPt.fbX, clickPt.fbY, LorieView.BUTTON_UNDEFINED, false, false)
                                lorieView.sendPointerEvent(clickPt.fbX, clickPt.fbY, btn, true, false)
                                lorieView.sendPointerEvent(clickPt.fbX, clickPt.fbY, btn, false, false)
                            } else {
                                directTapSnapper.reset()
                                lorieView.sendPointerEvent(pt.x, pt.y, LorieView.BUTTON_UNDEFINED, false, false)
                                lorieView.sendPointerEvent(pt.x, pt.y, btn, true, false)
                                lorieView.sendPointerEvent(pt.x, pt.y, btn, false, false)
                            }
                        } else {
                            directTapSnapper.reset()
                        }
                        directTapSuppressed = false
                    }
                    pendingSecondTapDrag = false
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

        val toolsLabel = getString(R.string.display_tools)
        collapseToggle = makePillButton(toolsLabel) {
            toolbarExpanded = !toolbarExpanded
            expandedScroll.visibility = if (toolbarExpanded) View.VISIBLE else View.GONE
            collapseToggle.text = if (toolbarExpanded) "×" else toolsLabel
        }

        expandedScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
        }

        expandedBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        modeToggleBtn = makePillButton(
            getString(if (trackpadMode) R.string.display_trackpad_mode else R.string.display_touch_mode),
        ) {
            trackpadMode = !trackpadMode
            directTapSnapper.reset()
            nextTapRightClick = false
            updateRightClickBadge()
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

        nextWindowBtn = makePillButton(getString(R.string.display_next_window)) {
            val sockPath = PrebuiltLorieX11Host.expectedSocketPath(this, 0)
            if (File(sockPath).exists()) {
                runBg {
                    NativeX11WindowGuard.cycleTopWindow(sockPath)
                }
            }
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
            VagWineSessionService.startAction(this, VagWineSessionService.ACTION_KILL_SESSION)
            finish()
        }

        expandedBar.addView(modeToggleBtn, pillParams())
        expandedBar.addView(rightClickBtn, pillParams())
        expandedBar.addView(keyboardBtn, pillParams())
        expandedBar.addView(zoomResetBtn, pillParams())
        expandedBar.addView(nextWindowBtn, pillParams())
        expandedBar.addView(usbStatusPill, pillParams())
        expandedBar.addView(stopBtn, pillParams())

        expandedScroll.addView(
            expandedBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        toolbarContainer.addView(collapseToggle)
        toolbarContainer.addView(
            expandedScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        root.addView(
            toolbarContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = dp(10)
                marginStart = dp(10)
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

    private fun updateUsbPill(label: String, state: Int) {
        if (!::usbStatusPill.isInitialized) return
        usbStatusPill.text = label
        val bg = usbStatusPill.background as? GradientDrawable ?: return
        bg.setColor(
            when (state) {
                EmbeddedX11Runtime.USB_STATE_CONNECTED -> Color.argb(200, 22, 115, 68)
                EmbeddedX11Runtime.USB_STATE_DISCONNECTED -> Color.argb(230, 185, 36, 36)
                else -> Color.argb(180, 90, 50, 44)
            },
        )
        if (state == EmbeddedX11Runtime.USB_STATE_DISCONNECTED) {
            if (!usbDisconnectToastShown) {
                usbDisconnectToastShown = true
                if (!toolbarExpanded && ::expandedScroll.isInitialized && ::collapseToggle.isInitialized) {
                    toolbarExpanded = true
                    expandedScroll.visibility = View.VISIBLE
                    collapseToggle.text = "×"
                }
                Toast.makeText(this, getString(R.string.display_usb_lost_notice), Toast.LENGTH_LONG).show()
            }
        } else {
            usbDisconnectToastShown = false
        }
    }

    private fun makePillButton(
        label: String,
        bgColor: Int = Color.argb(190, 44, 52, 68),
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        minWidth = dp(40)
        minHeight = dp(40)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(14).toFloat()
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
        if (isInMultiWindowMode) return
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
