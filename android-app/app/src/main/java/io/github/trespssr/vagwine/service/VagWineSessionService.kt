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
import io.github.trespssr.vagwine.core.JetMdacManager
import io.github.trespssr.vagwine.core.LogRepository
import io.github.trespssr.vagwine.core.NsisExtractOutcome
import io.github.trespssr.vagwine.core.NsisPackageExtractor
import io.github.trespssr.vagwine.core.PeHeaderParser
import io.github.trespssr.vagwine.core.RuntimeEngineRegistry
import io.github.trespssr.vagwine.core.SettingsStore
import io.github.trespssr.vagwine.core.SixStageProbeRunner
import io.github.trespssr.vagwine.core.WineLocaleManager
import io.github.trespssr.vagwine.core.WineMonoManager
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.BannerSeverity
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.DiagnosticBanner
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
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
    private data class UsbDetachEvent(val gen: Long, val deviceId: Int?, val reason: String)
    private val detachChannel = Channel<UsbDetachEvent>(Channel.UNLIMITED)
    @Volatile
    private var activeJob: Job? = null
    private val isJobFinishing = AtomicBoolean(false)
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
    private val activeUsbDevices = mutableListOf<UsbDevice>()
    @Volatile
    private var usbDisconnectedDuringSession = false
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
        serviceScope.launch {
            for (ev in detachChannel) {
                try {
                    handleUsbDetachEvent(ev)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    LogRepository.append("usb", "USB detach handler error (${ev.reason}): ${t.message}")
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_KILL_SESSION -> handleKillSession()
            ACTION_RUN_PROBE -> handleRunProbe()
            ACTION_LAUNCH_INSTALLER -> handleLaunch(
                installerHostPath = intent.getStringExtra(EXTRA_INSTALLER_PATH),
                skipUsbPrompt = true,
                preservePrimary = intent.getBooleanExtra(EXTRA_PRESERVE_PRIMARY, false),
            )
            ACTION_LAUNCH -> handleLaunch(
                installerHostPath = null,
                skipUsbPrompt = intent.getBooleanExtra(EXTRA_SKIP_USB_PROMPT, false),
                preservePrimary = false,
            )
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
            } catch (e: SecurityException) {
                LogRepository.append("service", "Foreground connectedDevice permission restricted (${e.message}); falling back")
                try {
                    startForeground(NOTIFICATION_ID, notification)
                } catch (fallbackErr: SecurityException) {
                    LogRepository.append("service", "Foreground fallback failed: ${fallbackErr.message}; stopping service")
                    stopSelf()
                    return
                }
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

    private fun handleLaunch(
        installerHostPath: String?,
        skipUsbPrompt: Boolean,
        preservePrimary: Boolean = false,
    ) {
        startForegroundSession("Starting session...")
        val currentJob = activeJob
        if (currentJob?.isActive == true && !isJobFinishing.get()) {
            LogRepository.append("service", "Session already active")
            return
        }
        val prevFinishing = if (currentJob?.isActive == true) currentJob else null
        userRequestedStop.set(false)
        usbDisconnectedDuringSession = false
        val gen = sessionGen.incrementAndGet()
        val pendingKill = killJob
        val settings = SettingsStore(this).load()

        activeJob = serviceScope.launch {
            pendingKill?.join()
            prevFinishing?.join()
            if (sessionGen.get() != gen) return@launch
            runNonRootLaunch(gen, settings, installerHostPath, skipUsbPrompt, preservePrimary)
        }
    }

    private suspend fun runNonRootLaunch(
        gen: Long,
        settings: AppSettings,
        installerHostPath: String?,
        skipUsbPrompt: Boolean,
        preservePrimary: Boolean = false,
    ) {
        val x11Host = X11HostResolver.resolve()
        var x11Session: X11Session? = null
        var ownedHid: HidBrokerUsbTransport? = null
        var ownedD2xx: FtdiD2xxBroker? = null
        var ownedFtdi: FtdiPtyUsbTransport? = null
        var ownedReceiver: BroadcastReceiver? = null
        val ownedDeviceIds = HashSet<Int>()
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
                val isMsiOrRegInstaller = installerFile.name.endsWith(".msi", ignoreCase = true) ||
                    installerFile.name.endsWith(".reg", ignoreCase = true)
                if (installerFile.isFile && !preservePrimary && !isMsiOrRegInstaller) {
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
                            val rossAppDir = BionicRuntimeBootstrapper.resolveRossTechAppDir(this, settings)
                            val extractedExe = io.github.trespssr.vagwine.core.WineRuntimeUtils.findPrimaryExeInDir(rossAppDir)
                            if (extractedExe != null) {
                                recordDetectedTargetExe(extractedExe)
                            }
                            val detectedLocale = WineLocaleManager.resolveEffectiveLocale(
                                settings.localeMode,
                                rossAppDir,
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
            val serialCtrlSockPath = File(tmpDir, "vagwine-serial-ctrl.sock").absolutePath

            val cables = CableDetector(androidUsbTransport).detectAll()
            val effectiveMode = if (installerHostPath != null) {
                LaunchMode.DIRECT_EXE
            } else {
                CableDetector.resolveEffectiveMode(settings.launchMode, cables)
            }

            val isInstallerRun = !installerHostPath.isNullOrBlank()
            val beforeInstalledApps = if (isInstallerRun) {
                io.github.trespssr.vagwine.core.WineRuntimeUtils.discoverInstalledApps(winePrefixHost)
                    .map { it.absolutePath }
                    .toSet()
            } else {
                emptySet()
            }
            var ftdiBrokerPort: Int? = null
            synchronized(activeUsbDevices) { activeUsbDevices.clear() }
            if (!isInstallerRun) {
                val usbDevices = androidUsbTransport.findMatchingUsbDevices()
                val hasPrimaryCable = usbDevices.any {
                    CableCatalog.lookup(it.vendorId, it.productId) != null ||
                        AndroidUsbManagerTransport.isGenericFtdiDevice(it)
                }
                for (dev in usbDevices) {
                    val spec = CableCatalog.lookup(dev.vendorId, dev.productId)
                    val isGenericFtdi = AndroidUsbManagerTransport.isGenericFtdiDevice(dev, spec)
                    // Never probe/claim unknown generic HID peripherals when a known diagnostic cable or FTDI interface is present.
                    if (hasPrimaryCable && spec == null && !isGenericFtdi) continue
                    if (!androidUsbTransport.hasPermission(dev)) {
                        if (skipUsbPrompt) {
                            LogRepository.append(
                                "usb",
                                "USB permission not granted for %04x:%04x; skipping bridge".format(
                                    dev.vendorId,
                                    dev.productId,
                                ),
                            )
                            continue
                        }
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
                    val isHid = AndroidUsbManagerTransport.isHidDevice(dev, spec)
                    val isFtdi = !isHid && (spec?.type == CableType.FTDI_SERIAL || isGenericFtdi)
                    if (isHid && !hidActive) {
                        val hid = HidBrokerUsbTransport()
                        val started = hid.start(
                            context = this,
                            device = dev,
                            sockPath = hidSockPath,
                            diagnosticPreset = settings.diagnosticPreset,
                            onUnexpectedDisconnect = { reason ->
                                detachChannel.trySend(UsbDetachEvent(gen, dev.deviceId, reason))
                            },
                            onLog = ::logUsbMessage,
                        )
                        if (started) {
                            var kept = false
                            teardownMutex.withLock {
                                if (!serviceDestroyed && !userRequestedStop.get() && sessionGen.get() == gen) {
                                    hidTransport = hid
                                    ownedHid = hid
                                    ownedDeviceIds.add(dev.deviceId)
                                    hidActive = true
                                    synchronized(activeUsbDevices) { activeUsbDevices.add(dev) }
                                    kept = true
                                }
                            }
                            if (!kept) runCatching { hid.stop() }
                        }
                    } else if (isFtdi && !ftdiActive) {
                        if (CableCatalog.shouldUseFtdiD2xx(dev.vendorId, dev.productId, settings.ftdiBridgeMode)) {
                            val token = ByteArray(16).also { SecureRandom().nextBytes(it) }
                            val broker = FtdiD2xxBroker(token)
                            val port = broker.start(
                                context = this,
                                usbDevice = dev,
                                diagnosticPreset = settings.diagnosticPreset,
                                onUnexpectedDisconnect = { reason ->
                                    detachChannel.trySend(UsbDetachEvent(gen, dev.deviceId, reason))
                                },
                                onLog = ::logUsbMessage,
                            )
                            if (port != null) {
                                var kept = false
                                teardownMutex.withLock {
                                    if (!serviceDestroyed && !userRequestedStop.get() && sessionGen.get() == gen) {
                                        ftdiD2xxBroker = broker
                                        ownedD2xx = broker
                                        ownedDeviceIds.add(dev.deviceId)
                                        ftdiBrokerPort = port
                                        ftdiSessionTokenHex = token.joinToString("") { "%02x".format(it) }
                                        ftdiActive = true
                                        synchronized(activeUsbDevices) { activeUsbDevices.add(dev) }
                                        kept = true
                                    }
                                }
                                if (!kept) runCatching { broker.stop() }
                            }
                        } else {
                            val ftdi = FtdiPtyUsbTransport()
                            val started = ftdi.start(
                                context = this,
                                device = dev,
                                winePrefixHostPath = winePrefixHost.absolutePath,
                                diagnosticPreset = settings.diagnosticPreset,
                                ctrlSockPath = serialCtrlSockPath,
                                onUnexpectedDisconnect = { reason ->
                                    detachChannel.trySend(UsbDetachEvent(gen, dev.deviceId, reason))
                                },
                                onLog = ::logUsbMessage,
                            )
                            if (started) {
                                var kept = false
                                teardownMutex.withLock {
                                    if (!serviceDestroyed && !userRequestedStop.get() && sessionGen.get() == gen) {
                                        ftdiTransport = ftdi
                                        ownedFtdi = ftdi
                                        ownedDeviceIds.add(dev.deviceId)
                                        ftdiActive = true
                                        synchronized(activeUsbDevices) { activeUsbDevices.add(dev) }
                                        kept = true
                                    }
                                }
                                if (!kept) runCatching { ftdi.stop() }
                            }
                        }
                    }
                }
                ownedReceiver = registerUsbHotplugReceiver(gen)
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
            if (!isInstallerRun) {
                // Verify no active bridge vanished during X11 startup.
                handleUsbDetachEvent(UsbDetachEvent(gen, null, "startup check"))
            }
            publishActiveUsbBanner()
            if (installerHostPath?.endsWith(".reg", ignoreCase = true) != true) {
                runCatching { x11Host.bringToForeground(this) }
            }

            val outcome = engine.launchTargetApp(
                context = this,
                settings = settings,
                effectiveMode = effectiveMode,
                displayNumber = x11Session.displayNumber,
                x11SocketDir = x11Session.socketDir,
                hidSocketPath = if (hidActive) hidSockPath else null,
                ftdiBrokerPort = ftdiBrokerPort,
                ftdiSessionTokenHex = ftdiSessionTokenHex,
                com1SlavePath = if (ftdiActive) ftdiTransport?.slavePath else null,
                serialCtrlSocketPath = if (ftdiActive) ftdiTransport?.activeCtrlSocketPath else null,
                installerExeHostPath = installerHostPath,
                onProcessStarted = { activeProcess = it },
                onLog = { line ->
                    recordSessionLog(line)
                    LogRepository.appendRaw(line)
                },
            )
            if (isInstallerRun) {
                val afterApps = io.github.trespssr.vagwine.core.WineRuntimeUtils.discoverInstalledApps(winePrefixHost)
                val newExe = afterApps.firstOrNull { it.absolutePath !in beforeInstalledApps }
                if (newExe != null) {
                    val hasExistingPrimary = BionicRuntimeBootstrapper.resolvePrimaryExe(this, settings) != null
                    if (preservePrimary && hasExistingPrimary) {
                        LogRepository.append(
                            "installer",
                            "Extra installer completed; kept active app (found ${newExe.name})",
                        )
                    } else {
                        recordDetectedTargetExe(newExe)
                        LogRepository.append("installer", "Detected newly installed app: ${newExe.absolutePath}")
                    }
                }
            }
            activeProcess = null
            rc = outcome.exitCode
            if (rc == 137 && userRequestedStop.get()) {
                rc = 0
            }
            val exitLine = "[session] ${engine.engineName} session exited with code $rc"
            recordSessionLog(exitLine)
            LogRepository.append("session", "${engine.engineName} session exited with code $rc")

            if (sessionGen.get() == gen) {
                val launchedExeForClassify = if (isInstallerRun) {
                    installerHostPath?.let(::File)
                } else {
                    BionicRuntimeBootstrapper.resolvePrimaryExe(this@VagWineSessionService, settings)
                }
                val launchedExeRequiresDotNet =
                    launchedExeForClassify?.let { PeHeaderParser.parseEntryPage(it)?.isDotNet } == true
                val hasWineMono = WineMonoManager.isInstalled(this@VagWineSessionService)
                val hasJetMdac = JetMdacManager.isInstalled(this@VagWineSessionService, settings)
                val banners = ExitCodeClassifier.classify(
                    exitCode = rc,
                    recentLogLines = snapshotSessionLogs(),
                    context = this@VagWineSessionService,
                    userStopped = userRequestedStop.get(),
                    primaryExeRequiresDotNet = launchedExeRequiresDotNet,
                    hasWineMono = hasWineMono,
                    hasJetMdac = hasJetMdac,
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
                val launchedExeForClassify = if (!installerHostPath.isNullOrBlank()) {
                    File(installerHostPath)
                } else {
                    BionicRuntimeBootstrapper.resolvePrimaryExe(this@VagWineSessionService, settings)
                }
                val launchedExeRequiresDotNet =
                    launchedExeForClassify?.let { PeHeaderParser.parseEntryPage(it)?.isDotNet } == true
                val hasWineMono = WineMonoManager.isInstalled(this@VagWineSessionService)
                val hasJetMdac = JetMdacManager.isInstalled(this@VagWineSessionService, settings)
                val banners = ExitCodeClassifier.classify(
                    exitCode = rc,
                    recentLogLines = snapshotSessionLogs(),
                    context = this@VagWineSessionService,
                    userStopped = userRequestedStop.get(),
                    primaryExeRequiresDotNet = launchedExeRequiresDotNet,
                    hasWineMono = hasWineMono,
                    hasJetMdac = hasJetMdac,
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
            isJobFinishing.set(true)
            withContext(NonCancellable) {
                try {
                    teardownMutex.withLock {
                        val isCurrent = sessionGen.get() == gen
                        cleanupStagedInstallerIfCached(installerHostPath, clearEntireCacheDir = isCurrent)
                        if (isCurrent) {
                            unregisterUsbHotplugReceiver()
                            stopUsbBridges()
                            publishUsbBanner(emptyList(), disconnected = false)
                        } else {
                            unregisterUsbHotplugReceiverIfSame(ownedReceiver)
                            ownedFtdi?.let { bridge ->
                                runCatching { bridge.stop() }
                                if (ftdiTransport === bridge) ftdiTransport = null
                            }
                            ownedD2xx?.let { bridge ->
                                runCatching { bridge.stop() }
                                if (ftdiD2xxBroker === bridge) ftdiD2xxBroker = null
                            }
                            ownedHid?.let { bridge ->
                                runCatching { bridge.stop() }
                                if (hidTransport === bridge) hidTransport = null
                            }
                            if (ownedDeviceIds.isNotEmpty()) {
                                synchronized(activeUsbDevices) {
                                    activeUsbDevices.removeAll { it.deviceId in ownedDeviceIds }
                                }
                            }
                            if (ftdiTransport == null && ftdiD2xxBroker == null && hidTransport == null) {
                                publishUsbBanner(emptyList(), disconnected = false)
                            }
                        }
                        val sessionToStop = if (isCurrent) (x11Session ?: activeX11Session) else x11Session
                        if (sessionToStop != null) {
                            if (activeX11Session === sessionToStop) {
                                activeX11Session = null
                            }
                            x11Host.stopDisplay(this@VagWineSessionService, sessionToStop)
                        }
                        if (isCurrent || activeX11Session == null) {
                            sendBroadcast(
                                Intent(EmbeddedX11Runtime.ACTION_SESSION_STOPPED).setPackage(packageName),
                            )
                        }
                        if (isCurrent) {
                            val latestSettings = SettingsStore(this@VagWineSessionService).load()
                            refreshStatusNow(this@VagWineSessionService, latestSettings)
                            activeJob = null
                            stopServiceIfCurrent(gen)
                        }
                    }
                } finally {
                    isJobFinishing.set(false)
                }
            }
        }
    }

    private fun cleanupStagedInstallerIfCached(
        installerHostPath: String?,
        clearEntireCacheDir: Boolean = true,
    ) {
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
            if (clearEntireCacheDir && installerCacheDir.isDirectory) {
                installerCacheDir.listFiles()?.forEach { child ->
                    if (child.isDirectory) child.deleteRecursively() else child.delete()
                }
            }
        }
    }

    private fun handleRunProbe() {
        startForegroundSession("Running system check...")
        val currentJob = activeJob
        if (currentJob?.isActive == true && !isJobFinishing.get()) {
            LogRepository.append("probe", "Cannot run probe while another session is active")
            return
        }
        val prevFinishing = if (currentJob?.isActive == true) currentJob else null
        userRequestedStop.set(false)
        val gen = sessionGen.incrementAndGet()
        val pendingKill = killJob
        val settings = SettingsStore(this).load()
        activeJob = serviceScope.launch {
            pendingKill?.join()
            prevFinishing?.join()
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
                isJobFinishing.set(true)
                withContext(NonCancellable) {
                    try {
                        if (sessionGen.get() == gen) {
                            val latestSettings = SettingsStore(this@VagWineSessionService).load()
                            refreshStatusNow(this@VagWineSessionService, latestSettings)
                            activeJob = null
                            stopServiceIfCurrent(gen)
                        }
                    } finally {
                        isJobFinishing.set(false)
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
            withTimeoutOrNull(8_000L) { prevKill?.join() }
            prevProcess?.destroyForcibly()
            io.github.trespssr.vagwine.core.NsisPackageExtractor.abortActiveExtraction()
            prevJob?.cancel()
            // Kill wineserver FIRST so any blocking waitWineserver(0L) inside prevJob exits immediately
            // and prevJob's finally block completes before teardown/relaunch proceeds.
            val killedCount = RuntimeEngineRegistry.forSettings(settings)
                .stopAllProcesses(this@VagWineSessionService, settings)
            withTimeoutOrNull(8_000L) { prevJob?.join() }
            teardownMutex.withLock {
                // Always execute full teardown even if a newer launch incremented sessionGen;
                // only guard the UI state reset & stopSelf below.
                unregisterUsbHotplugReceiver()
                stopUsbBridges()
                usbDisconnectedDuringSession = false
                publishUsbBanner(emptyList(), disconnected = false)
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
                            diagnosticBanners = emptyList(),
                            statusMessage = "Session stopped",
                        )
                    }
                    refreshStatusNow(this@VagWineSessionService, settings)
                    stopServiceIfCurrent(killGen)
                }
            }
        }
    }

    private suspend fun handleUsbDetachEvent(event: UsbDetachEvent) {
        if (serviceDestroyed || userRequestedStop.get() || sessionGen.get() != event.gen) {
            return
        }
        teardownMutex.withLock {
            if (serviceDestroyed || userRequestedStop.get() || sessionGen.get() != event.gen) return@withLock
            val presentIds = if (event.deviceId == null) {
                androidUsbTransport.findMatchingUsbDevices().map { it.deviceId }.toSet()
            } else {
                emptySet()
            }
            var anyActiveDetached = false

            val d2xxId = ftdiD2xxBroker?.currentDeviceId()
            if (d2xxId != null && (event.deviceId == d2xxId || (event.deviceId == null && d2xxId !in presentIds))) {
                ftdiD2xxBroker?.onDeviceDetached { LogRepository.append("usb", it) }
                synchronized(activeUsbDevices) { activeUsbDevices.removeAll { it.deviceId == d2xxId } }
                anyActiveDetached = true
            }
            val ptyId = ftdiTransport?.currentDeviceId()
            if (ptyId != null && (event.deviceId == ptyId || (event.deviceId == null && ptyId !in presentIds))) {
                ftdiTransport?.onDeviceDetached { LogRepository.append("usb", it) }
                synchronized(activeUsbDevices) { activeUsbDevices.removeAll { it.deviceId == ptyId } }
                anyActiveDetached = true
            }
            val hidId = hidTransport?.currentDeviceId()
            if (hidId != null && (event.deviceId == hidId || (event.deviceId == null && hidId !in presentIds))) {
                hidTransport?.onDeviceDetached { LogRepository.append("usb", it) }
                synchronized(activeUsbDevices) { activeUsbDevices.removeAll { it.deviceId == hidId } }
                anyActiveDetached = true
            }
            if (anyActiveDetached) {
                usbDisconnectedDuringSession = true
                val lostNotice = getString(R.string.display_usb_lost_notice)
                LogRepository.append("usb", "USB cable disconnected (${event.reason}); fail-closed until session restart")
                _sessionState.update { state ->
                    val banner = DiagnosticBanner(
                        code = "USB_DISCONNECTED",
                        title = getString(R.string.display_usb_lost_restart),
                        detail = lostNotice,
                        severity = BannerSeverity.ERROR,
                    )
                    val updatedBanners = state.diagnosticBanners.filterNot { it.code == "USB_DISCONNECTED" } + banner
                    state.copy(
                        statusMessage = lostNotice,
                        diagnosticBanners = updatedBanners,
                    )
                }
                publishActiveUsbBanner()
            }
        }
    }

    private fun publishActiveUsbBanner() {
        val snapshot = synchronized(activeUsbDevices) { activeUsbDevices.toList() }
        publishUsbBanner(snapshot, disconnected = usbDisconnectedDuringSession && snapshot.isEmpty())
    }

    private fun publishUsbBanner(usbDevices: List<UsbDevice>, disconnected: Boolean = false) {
        val first = usbDevices.firstOrNull()
        val state = when {
            first != null -> EmbeddedX11Runtime.USB_STATE_CONNECTED
            disconnected -> EmbeddedX11Runtime.USB_STATE_DISCONNECTED
            else -> EmbeddedX11Runtime.USB_STATE_NONE
        }
        val label = when {
            first != null -> "USB: %04x:%04x".format(first.vendorId, first.productId)
            disconnected -> getString(R.string.display_usb_lost_restart)
            else -> getString(R.string.display_usb_none)
        }
        EmbeddedX11Runtime.persistUsbBanner(this, label, state)
        sendBroadcast(
            Intent(EmbeddedX11Runtime.ACTION_USB_STATUS_CHANGED)
                .setPackage(packageName)
                .putExtra(EmbeddedX11Runtime.EXTRA_USB_LABEL, label)
                .putExtra(EmbeddedX11Runtime.EXTRA_USB_CONNECTED, state == EmbeddedX11Runtime.USB_STATE_CONNECTED)
                .putExtra(EmbeddedX11Runtime.EXTRA_USB_STATE, state),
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

    private fun registerUsbHotplugReceiver(gen: Long): BroadcastReceiver? {
        synchronized(receiverLock) {
            if (serviceDestroyed || sessionGen.get() != gen) return null
            unregisterUsbHotplugReceiverLocked()
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
                    val extraDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    detachChannel.trySend(UsbDetachEvent(gen, extraDevice?.deviceId, "ACTION_USB_DEVICE_DETACHED"))
                }
            }
            val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            usbHotplugReceiver = receiver
            return receiver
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

    private fun unregisterUsbHotplugReceiverIfSame(expected: BroadcastReceiver?) {
        if (expected == null) return
        synchronized(receiverLock) {
            if (usbHotplugReceiver === expected) {
                unregisterUsbHotplugReceiverLocked()
            }
        }
    }

    private fun logUsbMessage(line: String) {
        if (line.startsWith('[')) {
            LogRepository.appendRaw(line)
        } else {
            LogRepository.append("usb", line)
        }
    }

    private fun stopUsbBridges() {
        runCatching { ftdiTransport?.stop() }
        ftdiTransport = null
        runCatching { ftdiD2xxBroker?.stop() }
        ftdiD2xxBroker = null
        runCatching { hidTransport?.stop() }
        hidTransport = null
        synchronized(activeUsbDevices) { activeUsbDevices.clear() }
    }

    private fun recordDetectedTargetExe(exe: File) {
        val store = SettingsStore(this)
        store.save(store.load().copy(customTargetExePath = exe.absolutePath))
        _lastDetectedTargetExe.tryEmit(exe.absolutePath)
    }

    private fun updateStateError(msg: String) {
        _sessionState.update { it.copy(status = SessionStatus.ERROR, activeMode = null, statusMessage = msg) }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val killIntent = PendingIntent.getForegroundService(
            this,
            1,
            Intent(this, VagWineSessionService::class.java).apply { action = ACTION_KILL_SESSION },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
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
        detachChannel.close()
        serviceScope.cancel()
        val procToKill = activeProcess
        activeProcess = null
        val hadX11Session = activeX11Session != null
        activeX11Session = null
        val ftdiToStop = ftdiTransport
        ftdiTransport = null
        val d2xxToStop = ftdiD2xxBroker
        ftdiD2xxBroker = null
        val hidToStop = hidTransport
        hidTransport = null
        synchronized(activeUsbDevices) { activeUsbDevices.clear() }
        val appCtx = applicationContext
        val pkg = packageName
        Thread({
            runCatching { procToKill?.destroyForcibly() }
            if (hadX11Session) {
                runCatching {
                    appCtx.startService(
                        Intent(appCtx, io.github.trespssr.vagwine.x11.EmbeddedX11Service::class.java).apply {
                            action = io.github.trespssr.vagwine.x11.EmbeddedX11Service.ACTION_STOP
                        },
                    )
                }
            }
            runCatching {
                appCtx.sendBroadcast(Intent(EmbeddedX11Runtime.ACTION_SESSION_STOPPED).setPackage(pkg))
            }
            runCatching { ftdiToStop?.stop() }
            runCatching { d2xxToStop?.stop() }
            runCatching { hidToStop?.stop() }
        }, "vagwine-service-destroy").apply {
            isDaemon = true
            start()
        }
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        const val ACTION_LAUNCH = "io.github.trespssr.vagwine.action.LAUNCH"
        const val ACTION_LAUNCH_INSTALLER = "io.github.trespssr.vagwine.action.LAUNCH_INSTALLER"
        const val ACTION_KILL_SESSION = "io.github.trespssr.vagwine.action.KILL_SESSION"
        const val ACTION_RUN_PROBE = "io.github.trespssr.vagwine.action.RUN_PROBE"
        const val EXTRA_INSTALLER_PATH = "installer_path"
        const val EXTRA_SKIP_USB_PROMPT = "skip_usb_prompt"
        const val EXTRA_PRESERVE_PRIMARY = "preserve_primary"

        private const val CHANNEL_ID = "vcds_session"
        private const val NOTIFICATION_ID = 4201

        private val _sessionState = MutableStateFlow(SessionState())
        val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

        private val _lastDetectedTargetExe = MutableSharedFlow<String>(extraBufferCapacity = 1)
        val lastDetectedTargetExe: SharedFlow<String> = _lastDetectedTargetExe.asSharedFlow()

        fun startAction(
            context: Context,
            action: String,
            installerPath: String? = null,
            skipUsbPrompt: Boolean = false,
            preservePrimary: Boolean = false,
        ) {
            val intent = Intent(context, VagWineSessionService::class.java).apply {
                this.action = action
                if (installerPath != null) putExtra(EXTRA_INSTALLER_PATH, installerPath)
                if (skipUsbPrompt) putExtra(EXTRA_SKIP_USB_PROMPT, true)
                if (preservePrimary) putExtra(EXTRA_PRESERVE_PRIMARY, true)
            }
            runCatching {
                context.startForegroundService(intent)
            }.onFailure { err ->
                LogRepository.append("service", "Unable to start session service ($action): ${err.message}")
                updateStatusError("Unable to start session service — open the app and retry")
            }
        }

        fun clearErrorIfIdle() {
            _sessionState.update { state ->
                if (state.status == SessionStatus.ERROR) {
                    state.copy(status = SessionStatus.IDLE, statusMessage = "Ready", diagnosticBanners = emptyList())
                } else {
                    state
                }
            }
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
