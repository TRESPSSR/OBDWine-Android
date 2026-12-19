package io.github.trespssr.vagwine.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.trespssr.vagwine.MainActivity
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.core.BionicRuntimeBootstrapper
import io.github.trespssr.vagwine.core.CableCatalog
import io.github.trespssr.vagwine.core.CableDetector
import io.github.trespssr.vagwine.core.ExitCodeClassifier
import io.github.trespssr.vagwine.core.LogRepository
import io.github.trespssr.vagwine.core.NsisExtractOutcome
import io.github.trespssr.vagwine.core.NsisPackageExtractor
import io.github.trespssr.vagwine.core.RuntimeEngineRegistry
import io.github.trespssr.vagwine.core.SettingsStore
import io.github.trespssr.vagwine.core.SixStageProbeRunner
import io.github.trespssr.vagwine.core.WineLocaleManager
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.SessionState
import io.github.trespssr.vagwine.model.SessionStatus
import io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport
import io.github.trespssr.vagwine.usb.FtdiD2xxBroker
import io.github.trespssr.vagwine.usb.FtdiPtyUsbTransport
import io.github.trespssr.vagwine.usb.HidBrokerUsbTransport
import io.github.trespssr.vagwine.usb.UsbPermissionHelper
import io.github.trespssr.vagwine.x11.EmbeddedX11Runtime
import io.github.trespssr.vagwine.x11.PrebuiltLorieX11Host
import io.github.trespssr.vagwine.x11.X11HostResolver
import io.github.trespssr.vagwine.x11.X11Session
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class VagWineSessionService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val androidUsbTransport by lazy { AndroidUsbManagerTransport(this) }

    private var wakeLock: PowerManager.WakeLock? = null
    private val wakeLockLock = Any()
    private val teardownMutex = Mutex()
    @Volatile
    private var activeJob: Job? = null
    @Volatile
    private var killJob: Job? = null
    @Volatile
    private var activeProcess: Process? = null
    @Volatile
    private var activeX11Session: X11Session? = null
    @Volatile
    private var ftdiTransport: FtdiPtyUsbTransport? = null
    @Volatile
    private var ftdiD2xxBroker: FtdiD2xxBroker? = null
    @Volatile
    private var hidTransport: HidBrokerUsbTransport? = null
    @Volatile
    private var usbHotplugReceiver: BroadcastReceiver? = null
    private val receiverLock = Any()
    @Volatile
    private var serviceDestroyed = false
    private var latestStartId: Int = 0
    private val sessionGen = AtomicLong(0L)
    private val userRequestedStop = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        serviceDestroyed = false
        LogRepository.init(this)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_KILL_SESSION -> handleKillSession()
            ACTION_RUN_PROBE -> handleRunProbe()
            ACTION_LAUNCH_INSTALLER -> handleLaunch(installerHostPath = intent.getStringExtra(EXTRA_INSTALLER_PATH))
            ACTION_LAUNCH -> handleLaunch(installerHostPath = null)
            else -> {
                if (activeJob?.isActive != true && killJob?.isActive != true) {
                    startForegroundSession("OBDWine service idle")
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundSession(statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } catch (_: SecurityException) {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        acquireWakeLock()
    }

    private fun acquireWakeLock() {
        synchronized(wakeLockLock) {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vagwine:session").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockLock) {
            runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
            wakeLock = null
        }
    }

    private fun handleLaunch(installerHostPath: String?) {
        startForegroundSession("Starting session...")
        if (activeJob?.isActive == true) {
            LogRepository.append("service", "Session already active")
            return
        }
        userRequestedStop.set(false)
        val gen = sessionGen.incrementAndGet()
        val pendingKill = killJob
        val settings = SettingsStore(this).load()

        activeJob = serviceScope.launch {
            withTimeoutOrNull(1_500L) { pendingKill?.join() }
            if (sessionGen.get() != gen) return@launch
            runNonRootLaunch(gen, settings, installerHostPath)
        }
    }

    private suspend fun runNonRootLaunch(
        gen: Long,
        settings: AppSettings,
        installerHostPath: String?,
    ) {
        val x11Host = X11HostResolver.resolve()
        var x11Session: X11Session? = null
        var ftdiSessionTokenHex: String? = null
        var ftdiActive = false
        var hidActive = false
        var rc = 1
        val sessionLogs = ArrayDeque<String>(400)
        fun recordSessionLog(line: String) {
            synchronized(sessionLogs) {
                if (sessionLogs.size >= 400) {
                    sessionLogs.removeFirst()
                }
                sessionLogs.addLast(line)
            }
        }
        fun snapshotSessionLogs(): List<String> = synchronized(sessionLogs) { sessionLogs.toList() }

        try {
            val engine = RuntimeEngineRegistry.forSettings(settings)
            if (!engine.isReady(this, settings)) {
                updateStateError("Runtime not installed yet. Tap Install Runtime Engine to continue.")
                return
            }

            _sessionState.update {
                it.copy(
                    status = SessionStatus.STARTING,
                    diagnosticBanners = emptyList(),
                    statusMessage = "Starting ${engine.engineName}...",
                )
            }

            if (!installerHostPath.isNullOrBlank()) {
                val installerFile = File(installerHostPath)
                if (installerFile.isFile) {
                    if (NsisPackageExtractor.isHelperExecutableName(installerFile.name)) {
                        val appDir = engine.appDir(this, settings).apply { mkdirs() }
                        val dst = File(appDir, installerFile.name)
                        if (installerFile.canonicalPath != dst.canonicalPath) {
                            installerFile.copyTo(dst, overwrite = true)
                        }
                        runCatching { android.system.Os.chmod(dst.absolutePath, 0b111_101_101) }
                        LogRepository.append("installer", "Copied ${dst.name} into ${appDir.absolutePath}")
                        _sessionState.update {
                            it.copy(
                                status = SessionStatus.IDLE,
                                activeMode = null,
                                statusMessage = "Added ${dst.name} to app folder",
                            )
                        }
                        return
                    }

                    updateNotification("Extracting 32-bit app...")
                    _sessionState.update { it.copy(statusMessage = "Extracting 32-bit app from ${installerFile.name}...") }
                    when (NsisPackageExtractor.tryExtractWin32FromNsis(this, settings, installerFile) { LogRepository.appendRaw(it) }) {
                        NsisExtractOutcome.INSTALLED_32BIT -> {
                            val appDir = engine.appDir(this, settings)
                            val detectedLocale = WineLocaleManager.resolveEffectiveLocale(
                                settings.localeMode,
                                appDir,
                                installerFile,
                            )
                            LogRepository.append(
                                "locale",
                                "Detected encoding for ${installerFile.name}: ${detectedLocale.posixLocale} (${detectedLocale.reason})",
                            )
                            _sessionState.update {
                                it.copy(
                                    status = SessionStatus.IDLE,
                                    activeMode = null,
                                    diagnosticBanners = emptyList(),
                                    statusMessage = "32-bit binary extracted and ready",
                                )
                            }
                            return
                        }
                        NsisExtractOutcome.EXTRACTION_FAILED -> {
                            updateStateError("Failed to extract 32-bit binary from ${installerFile.name}")
                            return
                        }
                        NsisExtractOutcome.NOT_NSIS_32BIT_APP -> Unit
                    }
                }
            }
            val winePrefixHost = engine.winePrefixDir(this, settings).apply { mkdirs() }
            val tmpDir = engine.tmpDir(this, settings).apply { mkdirs() }
            val hidSockPath = File(tmpDir, "vcds-hid.sock").absolutePath

            val cables = CableDetector(androidUsbTransport).detectAll()
            val effectiveMode = if (installerHostPath != null) {
                LaunchMode.DIRECT_EXE
            } else {
                CableDetector.resolveEffectiveMode(settings.launchMode, cables)
            }

            val usbDevices = androidUsbTransport.findMatchingUsbDevices()
            var ftdiBrokerPort: Int? = null
            for (dev in usbDevices) {
                if (!androidUsbTransport.hasPermission(dev)) {
                    val granted = UsbPermissionHelper.ensurePermission(this, dev)
                    LogRepository.append(
                        "usb",
                        "Launch USB permission %04x:%04x -> %s".format(
                            dev.vendorId,
                            dev.productId,
                            if (granted) "GRANTED" else "DENIED",
                        ),
                    )
                    if (!granted) continue
                }
                val spec = CableCatalog.lookup(dev.vendorId, dev.productId)
                val isHid = AndroidUsbManagerTransport.isHidDevice(dev, spec)
                val isFtdi = !isHid && spec?.type == CableType.FTDI_SERIAL
                if (isHid && !hidActive) {
                    val hid = HidBrokerUsbTransport()
                    if (hid.start(this, dev, hidSockPath, settings.diagnosticPreset) { LogRepository.append("usb", it) }) {
                        hidTransport = hid
                        hidActive = true
                    }
                } else if (isFtdi && !ftdiActive) {
                    if (CableCatalog.isDirectFtdiD2xx(dev.vendorId, dev.productId)) {
                        val token = ByteArray(16).also { SecureRandom().nextBytes(it) }
                        val broker = FtdiD2xxBroker(token)
                        val port = broker.start(this, dev, settings.diagnosticPreset) { LogRepository.append("usb", it) }
                        if (port != null) {
                            ftdiD2xxBroker = broker
                            ftdiBrokerPort = port
                            ftdiSessionTokenHex = token.joinToString("") { "%02x".format(it) }
                            ftdiActive = true
                        }
                    } else {
                        val ftdi = FtdiPtyUsbTransport()
                        if (ftdi.start(this, dev, winePrefixHost.absolutePath, settings.diagnosticPreset) { LogRepository.append("usb", it) }) {
                            ftdiTransport = ftdi
                            ftdiActive = true
                        }
                    }
                }
            }

            updateNotification("Starting ${x11Host.backendName}...")
            x11Session = x11Host.startDisplay(this, 0) { msg ->
                recordSessionLog("[x11] $msg")
                LogRepository.append("x11", msg)
            }
            if (x11Session == null) {
                updateStateError("X11 display failed to start (${x11Host.backendName})")
                return
            }
            activeX11Session = x11Session

            _sessionState.update {
                it.copy(
                    status = SessionStatus.RUNNING,
                    activeMode = effectiveMode,
                    statusMessage = "Running ${effectiveMode.title}",
                )
            }
            updateNotification("${effectiveMode.title} active on :${x11Session.displayNumber}")
            EmbeddedX11Runtime.persistGeometryPreset(this, settings.geometryPreset)
            EmbeddedX11Runtime.persistWallpaperConfig(this, settings.wallpaperMode)
            publishUsbBanner(usbDevices)
            registerUsbHotplugReceiver(gen, settings)
            runCatching { x11Host.bringToForeground(this) }

            val outcome = engine.launchTargetApp(
                context = this,
                settings = settings,
                effectiveMode = effectiveMode,
                displayNumber = x11Session.displayNumber,
                x11SocketDir = x11Session.socketDir,
                hidSocketPath = if (hidActive) hidSockPath else null,
                ftdiBrokerPort = ftdiBrokerPort,
                ftdiSessionTokenHex = ftdiSessionTokenHex,
                installerExeHostPath = installerHostPath,
                onProcessStarted = { activeProcess = it },
                onLog = { line ->
                    recordSessionLog(line)
                    LogRepository.appendRaw(line)
                },
            )
            activeProcess = null
            rc = outcome.exitCode
            if (rc == 137 && userRequestedStop.get()) {
                rc = 0
            }
            val exitLine = "[session] ${engine.engineName} session exited with code $rc"
            recordSessionLog(exitLine)
            LogRepository.append("session", "${engine.engineName} session exited with code $rc")

            if (sessionGen.get() == gen) {
                val banners = ExitCodeClassifier.classify(
                    exitCode = rc,
                    recentLogLines = snapshotSessionLogs(),
                    context = this@VagWineSessionService,
                    userStopped = userRequestedStop.get(),
                )
                _sessionState.update {
                    it.copy(
                        status = if (rc == 0) SessionStatus.IDLE else SessionStatus.ERROR,
                        activeMode = null,
                        diagnosticBanners = banners,
                        statusMessage = if (rc == 0) "Ready" else "Session exited with code $rc",
                    )
                }
            }
        } catch (_: CancellationException) {
            LogRepository.append("service", "Session cancelled")
        } catch (t: Throwable) {
            recordSessionLog("[service] Error: ${t.message}")
            LogRepository.append("service", "Error: ${t.message}")
            if (sessionGen.get() == gen) {
                val banners = ExitCodeClassifier.classify(
                    exitCode = rc,
                    recentLogLines = snapshotSessionLogs(),
                    context = this@VagWineSessionService,
                    userStopped = userRequestedStop.get(),
                )
                _sessionState.update {
                    it.copy(
                        status = SessionStatus.ERROR,
                        activeMode = null,
                        diagnosticBanners = banners,
                        statusMessage = t.message ?: "Unexpected launch error",
                    )
                }
            }
        } finally {
            withContext(NonCancellable) {
                teardownMutex.withLock {
                    if (sessionGen.get() == gen) {
                        cleanupStagedInstallerIfCached(installerHostPath)
                        unregisterUsbHotplugReceiver()
                        stopUsbBridges()
                        publishUsbBanner(emptyList())
                        val sessionToStop = x11Session ?: activeX11Session
                        activeX11Session = null
                        if (sessionToStop != null) {
                            x11Host.stopDisplay(this@VagWineSessionService, sessionToStop)
                        }
                        sendBroadcast(
                            Intent(EmbeddedX11Runtime.ACTION_SESSION_STOPPED).setPackage(packageName),
                        )
                        refreshStatusNow(this@VagWineSessionService, settings)
                        activeJob = null
                        stopServiceIfCurrent(gen)
                    }
                }
            }
        }
    }

    private fun cleanupStagedInstallerIfCached(installerHostPath: String?) {
        val installerCacheDir = File(cacheDir, "vcds-installer")
        runCatching {
            val cacheCanon = installerCacheDir.canonicalPath
            if (!installerHostPath.isNullOrBlank()) {
                val target = File(installerHostPath)
                val targetCanon = target.canonicalPath
                if (targetCanon == cacheCanon || targetCanon.startsWith(cacheCanon + File.separator)) {
                    target.delete()
                }
            }
            if (installerCacheDir.isDirectory) {
                installerCacheDir.listFiles()?.forEach { child ->
                    if (child.isDirectory) child.deleteRecursively() else child.delete()
                }
            }
        }
    }

    private fun handleRunProbe() {
        startForegroundSession("Running system check...")
        if (activeJob?.isActive == true) {
            LogRepository.append("probe", "Cannot run probe while another session is active")
            return
        }
        userRequestedStop.set(false)
        val gen = sessionGen.incrementAndGet()
        val pendingKill = killJob
        val settings = SettingsStore(this).load()
        activeJob = serviceScope.launch {
            withTimeoutOrNull(1_500L) { pendingKill?.join() }
            if (sessionGen.get() != gen) return@launch
            val probeLogs = ArrayDeque<String>(400)
            fun recordProbeLog(line: String) {
                synchronized(probeLogs) {
                    if (probeLogs.size >= 400) {
                        probeLogs.removeFirst()
                    }
                    probeLogs.addLast(line)
                }
            }
            fun snapshotProbeLogs(): List<String> = synchronized(probeLogs) { probeLogs.toList() }
            try {
                _sessionState.update {
                    it.copy(
                        status = SessionStatus.STARTING,
                        probeStages = emptyList(),
                        statusMessage = "Running system check...",
                    )
                }
                val x11Host = X11HostResolver.resolve()
                val stages = SixStageProbeRunner.runNonRootProbe(
                    context = this@VagWineSessionService,
                    settings = settings,
                    x11Host = x11Host,
                    androidUsb = androidUsbTransport,
                    onLog = { line ->
                        recordProbeLog(line)
                        LogRepository.appendRaw(line)
                    },
                )
                val allPassed = stages.isNotEmpty() && stages.all { it.passed }
                val banners = ExitCodeClassifier.classify(
                    exitCode = if (allPassed) 0 else 1,
                    recentLogLines = snapshotProbeLogs(),
                    context = this@VagWineSessionService,
                    userStopped = userRequestedStop.get(),
                )
                if (sessionGen.get() == gen) {
                    _sessionState.update {
                        it.copy(
                            status = if (allPassed) SessionStatus.IDLE else SessionStatus.ERROR,
                            probeStages = stages,
                            diagnosticBanners = banners,
                            statusMessage = if (allPassed) {
                                "System check passed"
                            } else {
                                "System check found ${stages.count { !it.passed }} issue(s)"
                            },
                        )
                    }
                }
            } catch (_: CancellationException) {
                LogRepository.append("probe", "Probe cancelled")
            } catch (t: Throwable) {
                recordProbeLog("[probe] Probe error: ${t.message}")
                LogRepository.append("probe", "Probe error: ${t.message}")
                if (sessionGen.get() == gen) {
                    val banners = ExitCodeClassifier.classify(
                        exitCode = 1,
                        recentLogLines = snapshotProbeLogs(),
                        context = this@VagWineSessionService,
                        userStopped = userRequestedStop.get(),
                    )
                    _sessionState.update {
                        it.copy(
                            status = SessionStatus.ERROR,
                            diagnosticBanners = banners,
                            statusMessage = t.message ?: "System check failed",
                        )
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    if (sessionGen.get() == gen) {
                        refreshStatusNow(this@VagWineSessionService, settings)
                        activeJob = null
                        stopServiceIfCurrent(gen)
                    }
                }
            }
        }
    }

    private fun handleKillSession() {
        startForegroundSession("Stopping session...")
        userRequestedStop.set(true)
        val killGen = sessionGen.incrementAndGet()
        val settings = SettingsStore(this).load()
        _sessionState.update {
            it.copy(status = SessionStatus.STOPPING, statusMessage = "Stopping session...")
        }
        val prevProcess = activeProcess
        val prevJob = activeJob
        val prevKill = killJob
        activeProcess = null
        activeJob = null
        killJob = serviceScope.launch {
            withTimeoutOrNull(800L) { prevKill?.join() }
            prevProcess?.destroyForcibly()
            prevJob?.cancel()
            withTimeoutOrNull(800L) { prevJob?.join() }
            teardownMutex.withLock {
                unregisterUsbHotplugReceiver()
                stopUsbBridges()
                publishUsbBanner(emptyList())

                val killedCount = RuntimeEngineRegistry.forSettings(settings)
                    .stopAllProcesses(this@VagWineSessionService, settings)
                LogRepository.append("session", "Stopped Wine processes (killed=$killedCount) and USB bridges")

                activeX11Session?.let { sess ->
                    X11HostResolver.resolve().stopDisplay(this@VagWineSessionService, sess)
                }
                activeX11Session = null
                sendBroadcast(
                    Intent(EmbeddedX11Runtime.ACTION_SESSION_STOPPED).setPackage(packageName),
                )
                if (sessionGen.get() == killGen) {
                    _sessionState.update {
                        it.copy(
                            status = SessionStatus.IDLE,
                            activeMode = null,
                            statusMessage = "Session stopped",
                        )
                    }
                    refreshStatusNow(this@VagWineSessionService, settings)
                    stopServiceIfCurrent(killGen)
                }
            }
        }
    }

    private suspend fun handleUsbHotplugEvent(gen: Long, action: String, settings: AppSettings) {
        if (serviceDestroyed || userRequestedStop.get() || sessionGen.get() != gen) {
            return
        }
        val currentDevices = androidUsbTransport.findMatchingUsbDevices()
        if (action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
            if (userRequestedStop.get() || sessionGen.get() != gen) return
            LogRepository.append("usb", "USB cable detached during active session")
            if (currentDevices.none { dev ->
                    val spec = CableCatalog.lookup(dev.vendorId, dev.productId)
                    !AndroidUsbManagerTransport.isHidDevice(dev, spec) && spec?.type == CableType.FTDI_SERIAL
                }
            ) {
                ftdiD2xxBroker?.onDeviceDetached { LogRepository.append("usb", it) }
                ftdiTransport?.onDeviceDetached { LogRepository.append("usb", it) }
            }
            if (currentDevices.none { dev ->
                    AndroidUsbManagerTransport.isHidDevice(dev, CableCatalog.lookup(dev.vendorId, dev.productId))
                }
            ) {
                hidTransport?.onDeviceDetached { LogRepository.append("usb", it) }
            }
            _sessionState.update {
                it.copy(statusMessage = "Cable detached during active session")
            }
            if (!userRequestedStop.get() && sessionGen.get() == gen) {
                publishUsbBanner(currentDevices)
            }
            return
        }

        if (action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            var reattachedFtdi = false
            var reattachedHid = false
            for (dev in currentDevices) {
                if (!androidUsbTransport.hasPermission(dev)) {
                    val granted = UsbPermissionHelper.ensurePermission(this, dev)
                    LogRepository.append(
                        "usb",
                        "Hotplug USB permission %04x:%04x -> %s".format(
                            dev.vendorId,
                            dev.productId,
                            if (granted) "GRANTED" else "DENIED",
                        ),
                    )
                    if (!granted) continue
                }
                val spec = CableCatalog.lookup(dev.vendorId, dev.productId)
                val isHid = AndroidUsbManagerTransport.isHidDevice(dev, spec)
                val isFtdi = !isHid && spec?.type == CableType.FTDI_SERIAL
                if (isHid && !reattachedHid && hidTransport != null) {
                    reattachedHid = hidTransport?.reattachDevice(this, dev, settings.diagnosticPreset) {
                        LogRepository.append("usb", it)
                    } == true
                } else if (isFtdi && !reattachedFtdi) {
                    if (ftdiD2xxBroker != null && CableCatalog.isDirectFtdiD2xx(dev.vendorId, dev.productId)) {
                        reattachedFtdi = ftdiD2xxBroker?.reattachDevice(this, dev) {
                            LogRepository.append("usb", it)
                        } == true
                    } else if (ftdiTransport != null && !CableCatalog.isDirectFtdiD2xx(dev.vendorId, dev.productId)) {
                        reattachedFtdi = ftdiTransport?.reattachDevice(this, dev, settings.diagnosticPreset) {
                            LogRepository.append("usb", it)
                        } == true
                    }
                }
            }
            publishUsbBanner(currentDevices)
        }
    }

    private fun publishUsbBanner(usbDevices: List<UsbDevice>) {
        val first = usbDevices.firstOrNull()
        val connected = first != null
        val label = if (first != null) {
            "USB: %04x:%04x".format(first.vendorId, first.productId)
        } else {
            "USB: none"
        }
        EmbeddedX11Runtime.persistUsbBanner(this, label, connected)
        sendBroadcast(
            Intent(EmbeddedX11Runtime.ACTION_USB_STATUS_CHANGED)
                .setPackage(packageName)
                .putExtra(EmbeddedX11Runtime.EXTRA_USB_LABEL, label)
                .putExtra(EmbeddedX11Runtime.EXTRA_USB_CONNECTED, connected),
        )
    }

    private suspend fun stopServiceIfCurrent(expectedGen: Long) {
        withContext(Dispatchers.Main.immediate) {
            if (sessionGen.get() == expectedGen) {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(latestStartId)
            }
        }
    }

    private fun registerUsbHotplugReceiver(gen: Long, settings: AppSettings) {
        synchronized(receiverLock) {
            if (serviceDestroyed || sessionGen.get() != gen) return
            unregisterUsbHotplugReceiverLocked()
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val action = intent?.action ?: return
                    if (action != UsbManager.ACTION_USB_DEVICE_ATTACHED &&
                        action != UsbManager.ACTION_USB_DEVICE_DETACHED
                    ) {
                        return
                    }
                    serviceScope.launch {
                        handleUsbHotplugEvent(gen, action, settings)
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            usbHotplugReceiver = receiver
        }
    }

    private fun unregisterUsbHotplugReceiverLocked() {
        val receiver = usbHotplugReceiver ?: return
        usbHotplugReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    private fun unregisterUsbHotplugReceiver() {
        synchronized(receiverLock) {
            unregisterUsbHotplugReceiverLocked()
        }
    }

    private fun stopUsbBridges() {
        runCatching { ftdiTransport?.stop() }
        ftdiTransport = null
        runCatching { ftdiD2xxBroker?.stop() }
        ftdiD2xxBroker = null
        runCatching { hidTransport?.stop() }
        hidTransport = null
    }

    private fun updateStateError(msg: String) {
        _sessionState.update { it.copy(status = SessionStatus.ERROR, activeMode = null, statusMessage = msg) }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val killIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VagWineSessionService::class.java).apply { action = ACTION_KILL_SESSION },
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title_running))
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notification_action_stop), killIntent)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        nm.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        synchronized(receiverLock) {
            serviceDestroyed = true
            unregisterUsbHotplugReceiverLocked()
        }
        activeProcess?.destroyForcibly()
        activeProcess = null
        stopUsbBridges()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_LAUNCH = "io.github.trespssr.vagwine.action.LAUNCH"
        const val ACTION_LAUNCH_INSTALLER = "io.github.trespssr.vagwine.action.LAUNCH_INSTALLER"
        const val ACTION_KILL_SESSION = "io.github.trespssr.vagwine.action.KILL_SESSION"
        const val ACTION_RUN_PROBE = "io.github.trespssr.vagwine.action.RUN_PROBE"
        const val EXTRA_INSTALLER_PATH = "installer_path"

        private const val CHANNEL_ID = "vcds_session"
        private const val NOTIFICATION_ID = 4201

        private val _sessionState = MutableStateFlow(SessionState())
        val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

        fun startAction(context: Context, action: String, installerPath: String? = null) {
            val intent = Intent(context, VagWineSessionService::class.java).apply {
                this.action = action
                if (installerPath != null) putExtra(EXTRA_INSTALLER_PATH, installerPath)
            }
            context.startForegroundService(intent)
        }

        fun updateBootstrapProgress(progress: String?) {
            _sessionState.update { it.copy(bootstrapProgress = progress) }
        }

        fun updateStatusError(message: String) {
            _sessionState.update {
                it.copy(
                    status = SessionStatus.ERROR,
                    activeMode = null,
                    statusMessage = message,
                )
            }
        }

        fun updateStatusMessage(message: String) {
            _sessionState.update {
                it.copy(
                    status = SessionStatus.IDLE,
                    activeMode = null,
                    statusMessage = message,
                )
            }
        }

        suspend fun refreshStatusNow(
            context: Context,
            settings: AppSettings,
            includeStorageScan: Boolean = true,
        ) = withContext(Dispatchers.IO) {
            val engine = RuntimeEngineRegistry.forSettings(settings)
            val nonRootReady = engine.isReady(context, settings)
            val summary = engine.inspectInstall(context, settings)
            _sessionState.update {
                it.copy(
                    nonRootRuntimeReady = nonRootReady,
                    installSummary = summary,
                )
            }
            if (includeStorageScan) {
                val storageBytes = io.github.trespssr.vagwine.core.WineRuntimeUtils.computeAppStorageBytes(context)
                _sessionState.update { it.copy(storageBytes = storageBytes) }
            }
        }
    }
}
