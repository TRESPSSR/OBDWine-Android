package io.github.trespssr.vagwine.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import io.github.trespssr.vagwine.MainActivity
import io.github.trespssr.vagwine.R
import io.github.trespssr.vagwine.core.CableCatalog
import io.github.trespssr.vagwine.core.CableDetector
import io.github.trespssr.vagwine.core.ChrootScriptBuilder
import io.github.trespssr.vagwine.core.DirectGlibcRuntime
import io.github.trespssr.vagwine.core.ExitCodeClassifier
import io.github.trespssr.vagwine.core.LaunchScriptConfig
import io.github.trespssr.vagwine.core.LogRepository
import io.github.trespssr.vagwine.core.NonRootRuntimeBootstrapper
import io.github.trespssr.vagwine.core.NsisExtractOutcome
import io.github.trespssr.vagwine.core.NsisPackageExtractor
import io.github.trespssr.vagwine.core.PeHeaderParser
import io.github.trespssr.vagwine.core.RootShell
import io.github.trespssr.vagwine.core.SettingsStore
import io.github.trespssr.vagwine.core.SixStageProbeRunner
import io.github.trespssr.vagwine.model.AppInstallSummary
import io.github.trespssr.vagwine.model.AppSettings
import io.github.trespssr.vagwine.model.CableType
import io.github.trespssr.vagwine.model.DiagnosticPreset
import io.github.trespssr.vagwine.model.LaunchMode
import io.github.trespssr.vagwine.model.SessionState
import io.github.trespssr.vagwine.model.SessionStatus
import io.github.trespssr.vagwine.shizuku.ShizukuHelper
import io.github.trespssr.vagwine.usb.AndroidUsbManagerTransport
import io.github.trespssr.vagwine.usb.FtdiD2xxBroker
import io.github.trespssr.vagwine.usb.FtdiPtyUsbTransport
import io.github.trespssr.vagwine.usb.HidBrokerUsbTransport
import io.github.trespssr.vagwine.usb.RootSysfsUsbTransport
import io.github.trespssr.vagwine.x11.PrebuiltLorieX11Host
import io.github.trespssr.vagwine.x11.TermuxX11Host
import io.github.trespssr.vagwine.x11.X11HostResolver
import io.github.trespssr.vagwine.x11.X11Session
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class VagWineSessionService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rootShell = RootShell()
    private val rootUsbTransport by lazy { RootSysfsUsbTransport(rootShell) }
    private val androidUsbTransport by lazy { AndroidUsbManagerTransport(this) }

    private var wakeLock: PowerManager.WakeLock? = null
    private var activeJob: Job? = null
    private var activeProcess: Process? = null
    private var activeX11Session: X11Session? = null
    private var ftdiTransport: FtdiPtyUsbTransport? = null
    private var ftdiD2xxBroker: FtdiD2xxBroker? = null
    private var hidTransport: HidBrokerUsbTransport? = null

    override fun onCreate() {
        super.onCreate()
        LogRepository.init(this)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_KILL_SESSION -> handleKillSession()
            ACTION_RUN_PROBE -> handleRunProbe()
            ACTION_LAUNCH_INSTALLER -> handleLaunch(installerHostPath = intent.getStringExtra(EXTRA_INSTALLER_PATH))
            ACTION_LAUNCH -> handleLaunch(installerHostPath = null)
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
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vagwine:session").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun handleLaunch(installerHostPath: String?) {
        if (activeJob?.isActive == true) {
            LogRepository.append("service", "Session already active")
            return
        }
        startForegroundSession("Starting session...")
        val settings = SettingsStore(this).load()

        activeJob = serviceScope.launch {
            if (settings.useRootBackend) {
                runRootLaunch(settings, installerHostPath)
            } else {
                runNonRootLaunch(settings, installerHostPath)
            }
        }
    }

    private suspend fun runNonRootLaunch(settings: AppSettings, installerHostPath: String?) {
        var x11Host = X11HostResolver.resolve(this, rootShell, settings.x11Preference)
        var x11Session: X11Session? = null
        var ftdiActive = false
        var hidActive = false
        var appliedNoDynarec: String? = null
        var rc = 1

        try {
            if (!NonRootRuntimeBootstrapper.isRuntimeReady(this, settings)) {
                updateStateError("Runtime not installed yet. Tap Install Runtime Engine to continue.")
                return
            }

            _sessionState.update {
                it.copy(
                    status = SessionStatus.STARTING,
                    diagnosticBanners = emptyList(),
                    statusMessage = "Starting runtime...",
                )
            }

            val rootfs = File(settings.effectiveRootfsPath(this))
            if (!installerHostPath.isNullOrBlank()) {
                val installerFile = File(installerHostPath)
                if (installerFile.isFile) {
                    if (NsisPackageExtractor.isHelperExecutableName(installerFile.name)) {
                        val appDir = NonRootRuntimeBootstrapper.resolveVcdsDir(rootfs, settings).apply { mkdirs() }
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
            val winePrefixHost = File(rootfs, settings.winePrefix.trimStart('/'))
            val tmpDir = File(rootfs, "tmp").apply { mkdirs() }
            val hidSockPath = File(tmpDir, "vcds-hid.sock").absolutePath

            val cables = CableDetector(androidUsbTransport, rootUsbTransport).detectAll(includeRoot = false)
            val effectiveMode = if (installerHostPath != null) {
                LaunchMode.DIRECT_EXE
            } else {
                CableDetector.resolveEffectiveMode(settings.launchMode, cables)
            }

            val usbDevices = androidUsbTransport.findMatchingUsbDevices()
            var ftdiBrokerPort: Int? = null
            for (dev in usbDevices) {
                val spec = CableCatalog.lookup(dev.vendorId, dev.productId)
                val isFtdi = spec?.type == CableType.FTDI_SERIAL
                val isHid = spec?.type == CableType.STM32_HID || AndroidUsbManagerTransport.hasHidInterface(dev)
                if (isFtdi && !ftdiActive) {
                    if (CableCatalog.isDirectFtdiD2xx(dev.vendorId, dev.productId)) {
                        val broker = FtdiD2xxBroker()
                        val port = broker.start(this, dev, settings.diagnosticPreset) { LogRepository.append("usb", it) }
                        if (port != null) {
                            ftdiD2xxBroker = broker
                            ftdiBrokerPort = port
                            ftdiActive = true
                        }
                    } else {
                        val ftdi = FtdiPtyUsbTransport()
                        if (ftdi.start(this, dev, winePrefixHost.absolutePath, settings.diagnosticPreset) { LogRepository.append("usb", it) }) {
                            ftdiTransport = ftdi
                            ftdiActive = true
                        }
                    }
                } else if (isHid && !hidActive) {
                    val hid = HidBrokerUsbTransport()
                    if (hid.start(this, dev, hidSockPath, settings.diagnosticPreset) { LogRepository.append("usb", it) }) {
                        hidTransport = hid
                        hidActive = true
                    }
                }
            }

            x11Host = X11HostResolver.resolve(this, rootShell, settings.x11Preference)
            updateNotification("Starting ${x11Host.backendName}...")
            x11Session = x11Host.startDisplay(this, 0, useRoot = false) { msg ->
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
                    activeX11Backend = x11Session.backendName,
                    ftdiBridgeActive = ftdiActive,
                    hidBridgeActive = hidActive,
                    statusMessage = "Running ${effectiveMode.title}",
                )
            }
            updateNotification("${effectiveMode.title} active on :${x11Session.displayNumber}")
            x11Host.bringToForeground(this)

            val outcome = DirectGlibcRuntime.launchApp(
                context = this,
                settings = settings,
                effectiveMode = effectiveMode,
                displayNumber = x11Session.displayNumber,
                x11SocketDir = x11Session.socketDir,
                hidSocketPath = if (hidActive) hidSockPath else null,
                ftdiBrokerPort = ftdiBrokerPort,
                installerExeHostPath = installerHostPath,
                onProcessStarted = { activeProcess = it },
                onLog = { line -> LogRepository.appendRaw(line) },
            )
            activeProcess = null
            rc = outcome.exitCode
            appliedNoDynarec = outcome.appliedNoDynarec
            LogRepository.append("session", "Non-root session exited with code $rc")

            val banners = ExitCodeClassifier.classify(rc, LogRepository.recentLines(), appliedNoDynarec)
            _sessionState.update {
                it.copy(
                    status = if (rc == 0) SessionStatus.IDLE else SessionStatus.ERROR,
                    activeMode = null,
                    ftdiBridgeActive = false,
                    hidBridgeActive = false,
                    diagnosticBanners = banners,
                    statusMessage = if (rc == 0) "Ready" else "Session exited with code $rc",
                )
            }
        } catch (t: Throwable) {
            LogRepository.append("service", "Error: ${t.message}")
            val banners = ExitCodeClassifier.classify(rc, LogRepository.recentLines(), appliedNoDynarec)
            _sessionState.update {
                it.copy(
                    status = SessionStatus.ERROR,
                    activeMode = null,
                    diagnosticBanners = banners,
                    statusMessage = t.message ?: "Unexpected launch error",
                )
            }
        } finally {
            stopUsbBridges()
            val sessionToStop = x11Session ?: activeX11Session
            activeX11Session = null
            if (sessionToStop != null) {
                x11Host.stopDisplay(sessionToStop)
            }
            refreshStatusNow(this, rootShell, settings)
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private suspend fun runRootLaunch(settings: AppSettings, installerHostPath: String?) {
        var x11Host = X11HostResolver.resolve(this, rootShell, settings.x11Preference)
        var x11Session: X11Session? = null
        var preNoDynarec: String? = null
        try {
            _sessionState.update {
                it.copy(
                    status = SessionStatus.STARTING,
                    diagnosticBanners = emptyList(),
                    statusMessage = "Starting session (Root)...",
                )
            }
            if (!installerHostPath.isNullOrBlank()) {
                val installerFile = File(installerHostPath)
                if (installerFile.isFile && NsisPackageExtractor.isHelperExecutableName(installerFile.name)) {
                    val destDir = "${settings.normalizedRootfsPath.trimEnd('/')}${settings.winePrefix}/drive_c/Ross-Tech/VCDS"
                    val copyScript = """
                        SRC=${rootShell.shellQuote(installerFile.absolutePath)}
                        DST_DIR=${rootShell.shellQuote(destDir)}
                        FNAME=${rootShell.shellQuote(installerFile.name)}
                        mkdir -p "${'$'}DST_DIR"
                        cp -f "${'$'}SRC" "${'$'}DST_DIR/${'$'}FNAME"
                        chmod 755 "${'$'}DST_DIR/${'$'}FNAME"
                        chown 0:0 "${'$'}DST_DIR/${'$'}FNAME"
                    """.trimIndent()
                    val copyRes = rootShell.exec(copyScript, timeoutSeconds = 20L)
                    if (copyRes.exitCode != 0) {
                        updateStateError("Failed to copy ${installerFile.name} into rootfs: ${copyRes.stderr.trim()}")
                        return
                    }
                    LogRepository.append("installer", "Copied ${installerFile.name} into $destDir")
                    _sessionState.update {
                        it.copy(
                            status = SessionStatus.IDLE,
                            activeMode = null,
                            statusMessage = "Added ${installerFile.name} to app folder",
                        )
                    }
                    return
                }
            }
            val precleanRes = rootShell.exec(
                ChrootScriptBuilder.buildPrecleanScript(settings.normalizedRootfsPath, settings.wineDir),
                timeoutSeconds = 15L,
            )
            precleanRes.stdout.lineSequence().filter { it.isNotBlank() }.forEach { LogRepository.appendRaw(it) }
            if (precleanRes.exitCode != 0 || precleanRes.stderr.isNotBlank()) {
                precleanRes.stderr.lineSequence().filter { it.isNotBlank() }.forEach { LogRepository.append("preclean", it) }
                if (precleanRes.exitCode != 0) {
                    LogRepository.append("preclean", "Preclean exited with code ${precleanRes.exitCode}")
                }
            }

            val cables = CableDetector(androidUsbTransport, rootUsbTransport).detectAll(includeRoot = true)
            val effectiveMode = if (installerHostPath != null) {
                LaunchMode.DIRECT_EXE
            } else {
                CableDetector.resolveEffectiveMode(settings.launchMode, cables)
            }

            x11Host = X11HostResolver.resolve(this, rootShell, settings.x11Preference)
            updateNotification("Starting ${x11Host.backendName}...")
            x11Session = x11Host.startDisplay(this, 0, useRoot = true, rootfsPath = settings.normalizedRootfsPath) { msg ->
                LogRepository.append("x11", msg)
            }
            if (x11Session == null) {
                updateStateError("X11 display failed to start (${x11Host.backendName})")
                return
            }
            activeX11Session = x11Session

            preNoDynarec = if (!settings.interpreter && installerHostPath == null &&
                (effectiveMode == LaunchMode.SERIAL_HELPER || effectiveMode == LaunchMode.HID_HELPER)
            ) {
                computePreDynarecRange(settings)
            } else {
                null
            }
            if (preNoDynarec != null) {
                LogRepository.append("pe", "Computed BOX64_NODYNAREC=$preNoDynarec")
            }

            var rootFtdiBrokerPort: Int? = null
            var rootFtdiShimDir: File? = null
            val directFtdiDev = androidUsbTransport.findMatchingUsbDevices().firstOrNull {
                CableCatalog.isDirectFtdiD2xx(it.vendorId, it.productId)
            }
            if (directFtdiDev != null) {
                if (androidUsbTransport.hasPermission(directFtdiDev)) {
                    val broker = FtdiD2xxBroker()
                    val port = broker.start(this, directFtdiDev, settings.diagnosticPreset) { LogRepository.append("usb", it) }
                    if (port != null) {
                        ftdiD2xxBroker = broker
                        rootFtdiBrokerPort = port
                        rootFtdiShimDir = File(cacheDir, "root-ftdi-shims").apply {
                            deleteRecursively()
                            mkdirs()
                        }
                        NonRootRuntimeBootstrapper.extractShimsToDir(this, rootFtdiShimDir)
                        rootShell.exec("chmod -R a+rX ${rootShell.shellQuote(rootFtdiShimDir.absolutePath)}", timeoutSeconds = 5L)
                    }
                } else {
                    LogRepository.append(
                        "usb",
                        "USB cable %04x:%04x detected — tap Allow USB Access on Home for direct RT-USB mode (falling back to ftdi_sio)".format(
                            directFtdiDev.vendorId,
                            directFtdiDev.productId,
                        ),
                    )
                }
            }

            val usbSnippet = if (rootFtdiBrokerPort != null) {
                ":"
            } else {
                rootUsbTransport.buildChrootPrepareSnippet(
                    settings.normalizedRootfsPath,
                    settings.winePrefix,
                )
            }
            val config = LaunchScriptConfig(
                settings = settings,
                effectiveMode = effectiveMode,
                x11SocketDir = x11Session.socketDir,
                displayNumber = x11Session.displayNumber,
                precomputedNoDynarec = preNoDynarec,
                installerExeHostPath = installerHostPath,
                ftdiBrokerPort = rootFtdiBrokerPort,
                ftdiDebug = settings.diagnosticPreset == DiagnosticPreset.USB_HID_SERIAL,
                ftdiShimWin32HostPath = rootFtdiShimDir?.let { File(it, "win32/rt-usb.dll").absolutePath },
                ftdiShimWin64HostPath = rootFtdiShimDir?.let { File(it, "win64/rtus64.dll").absolutePath },
                usbPrepareSnippet = usbSnippet,
            )
            val script = ChrootScriptBuilder.buildLaunchScript(config)

            _sessionState.update {
                it.copy(
                    status = SessionStatus.RUNNING,
                    activeMode = effectiveMode,
                    activeX11Backend = x11Session.backendName,
                    ftdiBridgeActive = rootFtdiBrokerPort != null,
                    statusMessage = "Running ${effectiveMode.title}",
                )
            }
            updateNotification("${effectiveMode.title} active on :${x11Session.displayNumber}")
            x11Host.bringToForeground(this)

            val rc = rootShell.execStreaming(
                script = script,
                onProcessStarted = { activeProcess = it },
                onLine = { line -> LogRepository.appendRaw(line) },
            )
            activeProcess = null
            LogRepository.append("session", "Root session exited with code $rc")
            val banners = ExitCodeClassifier.classify(rc, LogRepository.recentLines(), preNoDynarec)
            _sessionState.update {
                it.copy(
                    status = if (rc == 0) SessionStatus.IDLE else SessionStatus.ERROR,
                    activeMode = null,
                    diagnosticBanners = banners,
                    statusMessage = if (rc == 0) "Ready" else "Session exited with code $rc",
                )
            }
        } catch (t: Throwable) {
            LogRepository.append("service", "Error: ${t.message}")
            updateStateError(t.message ?: "Unexpected launch error")
        } finally {
            stopUsbBridges()
            val sessionToStop = x11Session ?: activeX11Session
            activeX11Session = null
            if (sessionToStop != null) {
                x11Host.stopDisplay(sessionToStop)
            }
            refreshStatusNow(this, rootShell, settings)
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun handleRunProbe() {
        if (activeJob?.isActive == true) {
            LogRepository.append("probe", "Cannot run probe while another session is active")
            return
        }
        startForegroundSession("Running system check...")
        val settings = SettingsStore(this).load()
        activeJob = serviceScope.launch {
            try {
                _sessionState.update {
                    it.copy(
                        status = SessionStatus.STARTING,
                        probeStages = emptyList(),
                        statusMessage = "Running system check...",
                    )
                }
                val x11Host = X11HostResolver.resolve(this@VagWineSessionService, rootShell, settings.x11Preference)
                if (!settings.useRootBackend) {
                    val stages = SixStageProbeRunner.runNonRootProbe(
                        context = this@VagWineSessionService,
                        settings = settings,
                        x11Host = x11Host,
                        androidUsb = androidUsbTransport,
                        onLog = { line -> LogRepository.appendRaw(line) },
                    )
                    val allPassed = stages.isNotEmpty() && stages.all { it.passed }
                    val banners = ExitCodeClassifier.classify(if (allPassed) 0 else 1, LogRepository.recentLines(), null)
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
                } else {
                    val probeScript = ChrootScriptBuilder.buildProbeScript(
                        settings = settings,
                        x11SocketPath = x11Host.expectedSocketPath(this@VagWineSessionService, 0, useRoot = true),
                        usbPrepareSnippet = rootUsbTransport.buildChrootPrepareSnippet(
                            settings.normalizedRootfsPath,
                            settings.winePrefix,
                        ),
                    )
                    val rc = rootShell.execStreaming(
                        script = probeScript,
                        onProcessStarted = { activeProcess = it },
                        onLine = { line -> LogRepository.appendRaw(line) },
                    )
                    activeProcess = null
                    _sessionState.update {
                        it.copy(
                            status = if (rc == 0) SessionStatus.IDLE else SessionStatus.ERROR,
                            statusMessage = if (rc == 0) "System check passed" else "System check failed (code $rc)",
                        )
                    }
                }
            } finally {
                refreshStatusNow(this@VagWineSessionService, rootShell, settings)
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun handleKillSession() {
        startForegroundSession("Stopping session...")
        val settings = SettingsStore(this).load()
        _sessionState.update {
            it.copy(status = SessionStatus.STOPPING, statusMessage = "Stopping session...")
        }
        serviceScope.launch {
            activeProcess?.destroyForcibly()
            activeProcess = null
            activeJob?.cancel()
            activeJob = null
            stopUsbBridges()

            if (settings.useRootBackend) {
                val res = rootShell.exec(
                    ChrootScriptBuilder.buildKillScript(
                        settings.normalizedRootfsPath,
                        settings.wineDir,
                        settings.winePrefix,
                    ),
                    timeoutSeconds = 20L,
                )
                res.stdout.lineSequence().filter { it.isNotBlank() }.forEach { LogRepository.appendRaw(it) }
                res.stderr.lineSequence().filter { it.isNotBlank() }.forEach { LogRepository.appendRaw(it) }
            } else {
                DirectGlibcRuntime.killWineserver(this@VagWineSessionService, settings)
                LogRepository.append("session", "Stopped non-root Wine/Box64 processes and USB bridges")
            }

            activeX11Session?.let { sess ->
                X11HostResolver.resolve(this@VagWineSessionService, rootShell, settings.x11Preference).stopDisplay(sess)
            }
            activeX11Session = null
            _sessionState.update {
                it.copy(
                    status = SessionStatus.IDLE,
                    activeMode = null,
                    ftdiBridgeActive = false,
                    hidBridgeActive = false,
                    statusMessage = "Session stopped",
                )
            }
            refreshStatusNow(this@VagWineSessionService, rootShell, settings)
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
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

    private suspend fun computePreDynarecRange(settings: AppSettings): String? {
        val summary = queryInstallSummary(rootShell, settings)
        val dir = summary.appDir.ifEmpty { return null }
        val relFile = when {
            summary.hasPrimaryExe -> "$dir/VCDS.exe"
            summary.hasBackupExe -> "$dir/VCDS.exeL"
            else -> return null
        }
        val bytes = rootShell.readFileHead("${settings.normalizedRootfsPath}$relFile", 4096) ?: return null
        return PeHeaderParser.parseEntryPage(bytes)?.box64NoDynarecArg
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

        fun updateShizukuStatus(status: io.github.trespssr.vagwine.model.ShizukuStatus) {
            _sessionState.update { it.copy(shizukuStatus = status) }
        }

        suspend fun refreshStatusNow(context: Context, rootShell: RootShell, settings: AppSettings) {
            val lorieOk = PrebuiltLorieX11Host.findLorieLibrary(context) != null
            val termuxX11Ok = TermuxX11Host(rootShell).isAvailable(context)
            val shizukuStatus = ShizukuHelper(context).queryStatus()
            val nonRootReady = NonRootRuntimeBootstrapper.isRuntimeReady(context, settings)

            if (settings.useRootBackend) {
                val rootOk = rootShell.detectSuArgs() != null
                val summary = if (rootOk) queryInstallSummary(rootShell, settings) else AppInstallSummary()
                _sessionState.update {
                    it.copy(
                        rootGranted = rootOk,
                        nonRootRuntimeReady = nonRootReady,
                        lorieLibraryAvailable = lorieOk,
                        termuxX11Installed = termuxX11Ok,
                        installSummary = summary,
                        shizukuStatus = shizukuStatus,
                    )
                }
            } else {
                val summary = NonRootRuntimeBootstrapper.inspectNonRootInstall(context, settings)
                _sessionState.update {
                    it.copy(
                        rootGranted = null,
                        nonRootRuntimeReady = nonRootReady,
                        lorieLibraryAvailable = lorieOk,
                        termuxX11Installed = termuxX11Ok,
                        installSummary = summary,
                        shizukuStatus = shizukuStatus,
                    )
                }
            }
        }

        suspend fun queryInstallSummary(rootShell: RootShell, settings: AppSettings): AppInstallSummary {
            val script = ChrootScriptBuilder.buildDetectVcdsFilesScript(
                settings.normalizedRootfsPath,
                settings.winePrefix,
            )
            val res = rootShell.exec(script, timeoutSeconds = 10L)
            if (res.exitCode != 0) return AppInstallSummary()
            val map = res.stdout.lineSequence()
                .mapNotNull { line ->
                    val idx = line.indexOf('=')
                    if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1)
                }
                .toMap()
            return AppInstallSummary(
                rootfsPresent = map["ROOTFS"] == "1",
                appDir = map["VCDS_DIR"].orEmpty(),
                hasPrimaryExe = map["VCDS_EXE"] == "1",
                hasBackupExe = map["VCDS_EXEL"] == "1",
                hasSerialHelper = map["VCDS_LOADER"] == "1",
                hasHidHelper = map["VIIPLUS"] == "1",
            )
        }
    }
}
