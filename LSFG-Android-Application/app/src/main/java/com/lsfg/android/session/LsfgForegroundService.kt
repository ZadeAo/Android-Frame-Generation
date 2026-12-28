package com.lsfg.android.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import androidx.core.app.NotificationCompat
import com.lsfg.android.R
import com.lsfg.android.autotune.AutoTuneController
import com.lsfg.android.benchmark.BenchmarkController
import com.lsfg.android.benchmark.BenchmarkLogWriter
import com.lsfg.android.prefs.AppPresets
import com.lsfg.android.prefs.CaptureSource
import com.lsfg.android.prefs.FrameGenEngine
import com.lsfg.android.prefs.LsfgConfig
import com.lsfg.android.prefs.LsfgPreferences
import com.lsfg.android.prefs.PacingDefaults
import com.lsfg.android.prefs.VirtualDisplaySizes
import com.lsfg.android.ui.refreshConfigState
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Virtual-display LSFG session:
 *  1. binds the Shizuku/Root privileged helper (VirtualDisplayHost),
 *  2. creates an ImageReader and asks the helper to create a VirtualDisplay rendering into it,
 *  3. feeds captured HardwareBuffers to the native LSFG pipeline,
 *  4. shows the interpolated result on the in-app SurfaceView ([SessionActivity]),
 *  5. launches the target activity onto the virtual display and forwards touch input
 *     from the app SurfaceView back to that display.
 */
class LsfgForegroundService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lsfg-vdisplay-session").apply { isDaemon = true }
    }
    private var client: VirtualDisplayClient? = null
    private var capture: VirtualDisplayCapture? = null
    private var drawer: SettingsDrawerOverlay? = null
    private val surfaceWaitLock = Object()

    @Volatile private var targetPackage: String? = null
    @Volatile private var captureSource: CaptureSource = CaptureSource.SHIZUKU
    @Volatile private var engine: FrameGenEngine = FrameGenEngine.LSFG
    @Volatile private var displayId: Int = -1
    @Volatile private var displayW: Int = 0
    @Volatile private var displayH: Int = 0
    @Volatile private var displayDpi: Int = 0
    @Volatile private var lsfgContextActive: Boolean = false
    @Volatile private var shuttingDown: Boolean = false
    @Volatile private var firstFrameSeen: Boolean = false
    @Volatile private var autoTuneRequested: Boolean = false
    @Volatile private var autoTunePkg: String? = null
    @Volatile private var autoTunePrompt: AutoTunePrompt? = null
    @Volatile private var autoTuneOffered: Boolean = false
    @Volatile private var benchmarkRequested: Boolean = false
    @Volatile private var benchmarkStarted: Boolean = false
    private var benchmarkProgressPoller: Runnable? = null

    // Frayxel pipeline state (only used when engine == FRAYXEL)
    private var frayxelHandle: Long = 0L
    @Volatile private var frayxelConfigured: Boolean = false
    @Volatile private var frayxelBypass: Boolean = false
    private var frayxelOutputSurface: Surface? = null
    private var frayxelOutputViewW: Int = 0
    private var frayxelOutputViewH: Int = 0

    private val fpsCounterEnabled = AtomicBoolean(false)
    private val frameGraphEnabled = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        VirtualSession.registerService(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                if (!sessionRunning) stopSelf()
            }
        }
        return START_STICKY
    }

    private fun handleStart(intent: Intent) {
        if (sessionRunning) {
            LsfgLog.i(TAG, "session already running, ignoring duplicate start")
            return
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        if (type != 0) startForeground(NOTIF_ID, buildNotification(), type)
        else startForeground(NOTIF_ID, buildNotification())

        val pkg = intent.getStringExtra(EXTRA_TARGET_PACKAGE)
        if (pkg.isNullOrEmpty()) {
            LsfgLog.e(TAG, "start without target package")
            stopSelf()
            return
        }
        targetPackage = pkg
        captureSource = CaptureSource.fromPref(intent.getStringExtra(EXTRA_CAPTURE_SOURCE))
        autoTuneRequested = intent.getBooleanExtra(EXTRA_AUTO_TUNE, false)
        autoTunePkg = pkg
        benchmarkRequested = intent.getBooleanExtra(EXTRA_BENCHMARK_REQUESTED, false)
        benchmarkStarted = false
        fpsCounterEnabled.set(intent.getBooleanExtra(EXTRA_FPS_COUNTER, false) || benchmarkRequested)
        LsfgPreferences.sessionOverride = null
        sessionRunning = true
        shuttingDown = false
        firstFrameSeen = false
        autoTuneOffered = false
        displayId = -1

        if (AppPresets(this).switchTo(pkg)) {
            refreshConfigState(LsfgPreferences(this))
        }
        AutoOverlayController.onSessionStarted(pkg)
        VirtualSession.update {
            it.copy(running = true, status = "Preparing virtual display…", targetPackage = pkg)
        }
        val initial = LsfgPreferences(this).load()
        engine = initial.frameGenEngine
        frameGraphEnabled.set(initial.frameGraphEnabled)

        mainHandler.post { showDrawer() }

        worker.execute {
            try {
                setupSession(pkg, initial)
            } catch (t: Throwable) {
                LsfgLog.w(TAG, "setupSession failed", t)
                reportFailure("Session failed: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun setupSession(pkg: String, initial: LsfgConfig) {
        engine = initial.frameGenEngine
        if (engine == FrameGenEngine.FRAYXEL) setupFrayxelSession(pkg, initial)
        else setupLsfgSession(pkg, initial)
    }

    private fun setupLsfgSession(pkg: String, initial: LsfgConfig) {
        if (shuttingDown) return
        updateStatus("Connecting ${captureSource.prefValue} helper…")
        val c = VirtualDisplayClient(applicationContext)
        client = c
        val connectError = c.connect(captureSource)
        if (connectError != null) {
            reportFailure(connectError)
            return
        }
        if (shuttingDown) return

        val size = VirtualDisplaySizes.resolve(this, LsfgPreferences(this).load())
        displayW = size.width
        displayH = size.height
        displayDpi = size.densityDpi
        VirtualSession.update {
            it.copy(displayWidth = size.width, displayHeight = size.height, targetPackage = pkg)
        }
        updateStatus("Creating ${size.width}×${size.height} virtual display…")

        val cap = VirtualDisplayCapture(this)
        capture = cap
        val readerSurface = cap.start(size.width, size.height) { onFirstFrame() }
        displayId = c.createDisplay(size.width, size.height, size.densityDpi, readerSurface, pkg)
        if (displayId <= 0) {
            reportFailure("Could not create virtual display")
            return
        }
        if (shuttingDown) return

        updateStatus("Starting frame generation…")
        configureNativeForSession(initial)
        val rc = initNativeContext(size.width, size.height)
        if (rc < 0) {
            reportFailure("Frame generation init failed (rc=$rc)")
            return
        }
        lsfgContextActive = true
        if (rc > 0) {
            // Render loop is up but framegen shaders are unavailable: pass raw frames through.
            runCatching { NativeBridge.setBypass(true) }
            updateStatus("Frame generation unavailable (rc=$rc) — raw passthrough")
        }
        attachOutputSurfaceIfAny()
        cap.setNativeInputEnabled(true)
        if (!initial.lsfgEnabled && !autoTuneRequested) {
            runCatching { NativeBridge.setBypass(true) }
        }
        if (fpsCounterEnabled.get()) cap.startFpsCounter()
        if (frameGraphEnabled.get()) cap.startFrameGraph()

        updateStatus("Launching $pkg…")
        val component = launchComponent(pkg)
        if (component == null) {
            reportFailure("No launch activity for $pkg")
            return
        }
        val launched = c.launchActivity(component, pkg)
        if (!launched) {
            LsfgLog.w(TAG, "launchActivity returned false; will show blank virtual display")
        }
        if (benchmarkRequested) maybeStartBenchmark()
    }

    // ---------------------------------------------------------------------------------------
    // Frayxel engine path
    // ---------------------------------------------------------------------------------------

    private fun setupFrayxelSession(pkg: String, initial: LsfgConfig) {
        if (shuttingDown) return
        updateStatus("Connecting ${captureSource.prefValue} helper…")
        val c = VirtualDisplayClient(applicationContext)
        client = c
        val connectError = c.connect(captureSource)
        if (connectError != null) {
            reportFailure(connectError)
            return
        }
        if (shuttingDown) return

        val size = VirtualDisplaySizes.resolve(this, LsfgPreferences(this).load())
        displayW = size.width
        displayH = size.height
        displayDpi = size.densityDpi
        VirtualSession.update {
            it.copy(displayWidth = size.width, displayHeight = size.height, targetPackage = pkg)
        }
        if (!runCatching { FrayxelNative.nativeProbe() }.getOrDefault(false)) {
            reportFailure("Frayxel frame generation is not supported on this device")
            return
        }
        frayxelBypass = !initial.lsfgEnabled && !autoTuneRequested
        updateStatus("Waiting for display surface…")
        val (surface, viewW, viewH) = awaitOutputSurface(8000L)
            ?: run {
                reportFailure("Display surface unavailable")
                return
            }
        val input = startFrayxelPipeline(surface, viewW, viewH, displayW, displayH)
        if (input == null) {
            reportFailure("Could not start Frayxel frame generation")
            return
        }
        displayId = c.createDisplay(displayW, displayH, displayDpi, input, pkg)
        if (displayId <= 0) {
            reportFailure("Could not create virtual display")
            return
        }
        launchFrayxelTarget(c, pkg)
        if (benchmarkRequested) maybeStartBenchmark()
    }

    private fun awaitOutputSurface(timeoutMs: Long): Triple<Surface, Int, Int>? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        synchronized(surfaceWaitLock) {
            while (true) {
                if (shuttingDown) return null
                val s = VirtualSession.outputSurface
                if (s != null && s.isValid) return Triple(s, VirtualSession.outputWidth, VirtualSession.outputHeight)
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) return null
                runCatching { surfaceWaitLock.wait(minOf(remaining, 200L)) }
            }
        }
    }

    /** Creates/configures the Frayxel pipeline and returns the Surface the virtual display renders into. */
    private fun startFrayxelPipeline(surface: Surface, viewW: Int, viewH: Int, w: Int, h: Int): Surface? {
        if (frayxelHandle == 0L) {
            frayxelHandle = FrayxelNative.nativeCreate()
            if (frayxelHandle == 0L) return null
        }
        applyFrayxelConfig()
        val failure = Runnable {
            mainHandler.post {
                if (!shuttingDown) reportFailure("Frayxel rendering stopped unexpectedly")
            }
        }
        val input = runCatching {
            FrayxelNative.nativeConfigure(frayxelHandle, surface, w, h, failure)
        }.getOrNull() ?: return null
        frayxelOutputSurface = surface
        frayxelOutputViewW = viewW
        frayxelOutputViewH = viewH
        frayxelConfigured = true
        LsfgLog.i(TAG, "Frayxel pipeline configured ${w}x${h}, view ${viewW}x${viewH}")
        return input
    }

    private fun launchFrayxelTarget(c: VirtualDisplayClient, pkg: String) {
        if (shuttingDown) return
        updateStatus("Launching $pkg…")
        val component = launchComponent(pkg)
        if (component == null) {
            reportFailure("No launch activity for $pkg")
            return
        }
        val launched = c.launchActivity(component, pkg)
        if (!launched) LsfgLog.w(TAG, "launchActivity returned false; will show blank virtual display")
        updateStatus("")
        if (autoTuneRequested && !autoTuneOffered) {
            autoTuneOffered = true
            mainHandler.postDelayed({ if (!shuttingDown) offerAutoTune() }, 800L)
        }
    }

    private fun reconfigureFrayxelPipeline(
        c: VirtualDisplayClient,
        surface: Surface,
        viewW: Int,
        viewH: Int,
        relaunchIfRecreated: Boolean,
    ) {
        val w = displayW
        val h = displayH
        if (w <= 0 || h <= 0) return
        val input = startFrayxelPipeline(surface, viewW, viewH, w, h)
        if (input == null) {
            reportFailure("Could not restart Frayxel frame generation")
            return
        }
        var ok = if (displayId > 0) c.resizeDisplay(w, h, displayDpi, input) else false
        if (!ok) {
            LsfgLog.w(TAG, "resizeDisplay failed after Frayxel restart; recreating display")
            c.releaseDisplay()
            displayId = c.createDisplay(w, h, displayDpi, input, targetPackage.orEmpty())
            ok = displayId > 0
            if (ok && relaunchIfRecreated) {
                targetPackage?.let { launchFrayxelTarget(c, it) }
            }
        }
        if (!ok) reportFailure("Could not restore virtual display")
    }

    private fun refreshHzForFrayxel(cfg: LsfgConfig): Float {
        @Suppress("DEPRECATION")
        val display = (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
        val raw = if (!cfg.vsyncAlignmentEnabled) 0f
            else if (cfg.vsyncRefreshOverride.hz > 0) cfg.vsyncRefreshOverride.hz.toFloat()
            else runCatching { display.supportedModes.maxOfOrNull { it.refreshRate } ?: display.refreshRate }
                .getOrDefault(60f)
        return if (raw > 1f) raw else 60f
    }

    private fun applyFrayxelConfig() {
        if (engine != FrameGenEngine.FRAYXEL || frayxelHandle == 0L) return
        val cfg = LsfgPreferences(this).loadForSession()
        val enabled = !frayxelBypass && cfg.lsfgEnabled
        runCatching {
            FrayxelNative.nativeSetConfig(
                enabled,
                cfg.multiplier.coerceIn(2, 6),
                cfg.frayxelMode.nativeValue,
                refreshHzForFrayxel(cfg),
            )
        }.onFailure { LsfgLog.w(TAG, "Frayxel nativeSetConfig failed", it) }
    }

    private fun applyBypass(bypass: Boolean) {
        frayxelBypass = bypass
        if (engine == FrameGenEngine.FRAYXEL) {
            applyFrayxelConfig()
        } else {
            runCatching { NativeBridge.setBypass(bypass) }
        }
    }

    private fun configureNativeForSession(cfg: com.lsfg.android.prefs.LsfgConfig) {
        runCatching { NativeBridge.setShizukuTimingEnabled(false) }
        runCatching { NativeBridge.setOptimizationFlags(LsfgPreferences(this).optimizationFlags()) }
        runCatching { NativeBridge.setDirectOutput(LsfgPreferences(this).directDisplay) }
        @Suppress("DEPRECATION")
        val display = (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
        val refreshHz = if (!cfg.vsyncAlignmentEnabled) 0f
            else if (cfg.vsyncRefreshOverride.hz > 0) cfg.vsyncRefreshOverride.hz.toFloat()
            else runCatching { display.supportedModes.maxOfOrNull { it.refreshRate } ?: display.refreshRate }
                .getOrDefault(60f)
        val periodNs = if (refreshHz > 0f) (1_000_000_000.0 / refreshHz).toLong() else 0L
        runCatching { NativeBridge.setVsyncPeriodNs(periodNs) }
    }

    private fun initNativeContext(width: Int, height: Int): Int {
        val cfg = LsfgPreferences(this).loadForSession()
        val cacheDir = File(filesDir, "spirv").absolutePath
        val pacing = PacingDefaults.forPreset(
            cfg.pacingPreset,
            PacingDefaults.Params(cfg.emaAlpha, cfg.outlierRatio, cfg.vsyncSlackMs, cfg.queueDepth),
        )
        return runCatching {
            NativeBridge.initContext(
                cacheDir = cacheDir,
                width = width,
                height = height,
                multiplier = cfg.multiplier,
                flowScale = cfg.flowScale,
                performance = cfg.performanceMode,
                hdr = cfg.hdrMode,
                antiArtifacts = cfg.antiArtifacts,
                framegenFp16 = cfg.framegenFp16,
                npuPostProcessing = cfg.npuPostProcessingEnabled,
                npuPreset = cfg.npuPostProcessingPreset.nativeValue,
                npuUpscaleFactor = cfg.npuUpscaleFactor,
                npuAmount = cfg.npuAmount,
                npuRadius = cfg.npuRadius,
                npuThreshold = cfg.npuThreshold,
                npuFp16 = cfg.npuFp16,
                cpuPostProcessing = cfg.cpuPostProcessingEnabled,
                cpuPreset = cfg.cpuPostProcessingPreset.nativeValue,
                cpuStrength = cfg.cpuStrength,
                cpuSaturation = cfg.cpuSaturation,
                cpuVibrance = cfg.cpuVibrance,
                cpuVignette = cfg.cpuVignette,
                gpuPostProcessing = cfg.gpuPostProcessingEnabled,
                gpuStage = cfg.gpuPostProcessingStage.nativeValue,
                gpuMethod = cfg.gpuPostProcessingMethod.nativeValue,
                gpuUpscaleFactor = cfg.gpuUpscaleFactor,
                gpuSharpness = cfg.gpuSharpness,
                gpuStrength = cfg.gpuStrength,
                targetFpsCap = cfg.targetFpsCap,
                emaAlpha = pacing.emaAlpha,
                outlierRatio = pacing.outlierRatio,
                vsyncSlackMs = pacing.vsyncSlackMs,
                queueDepth = pacing.queueDepth,
            )
        }.getOrElse { error ->
            LsfgLog.w(TAG, "initContext threw", error)
            -1
        }
    }

    private fun attachOutputSurfaceIfAny() {
        val surface = VirtualSession.outputSurface ?: return
        val w = VirtualSession.outputWidth
        val h = VirtualSession.outputHeight
        if (surface.isValid) {
            runCatching { NativeBridge.setOutputSurface(surface, w, h) }
                .onFailure { LsfgLog.w(TAG, "setOutputSurface failed", it) }
        }
    }

    private fun launchComponent(pkg: String): String? {
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return null
        val component = intent.component ?: return null
        return component.flattenToString()
    }

    private fun onFirstFrame() {
        if (firstFrameSeen) return
        firstFrameSeen = true
        mainHandler.post {
            updateStatus("")
            if (autoTuneRequested) offerAutoTune()
        }
    }

    fun onOutputSurfaceAvailable(surface: Surface, width: Int, height: Int) {
        synchronized(surfaceWaitLock) { surfaceWaitLock.notifyAll() }
        worker.execute {
            if (shuttingDown) return@execute
            if (engine == FrameGenEngine.FRAYXEL) {
                val c = client ?: return@execute
                if (!frayxelConfigured) {
                    val pkg = targetPackage ?: return@execute
                    if (displayW <= 0 || displayH <= 0) return@execute
                    val input = startFrayxelPipeline(surface, width, height, displayW, displayH)
                    if (input == null) {
                        reportFailure("Could not restart Frayxel frame generation")
                        return@execute
                    }
                    displayId = c.createDisplay(displayW, displayH, displayDpi, input, pkg)
                    if (displayId <= 0) {
                        reportFailure("Could not recreate virtual display")
                        return@execute
                    }
                    launchFrayxelTarget(c, pkg)
                    return@execute
                }
                val sameSurface = surface === frayxelOutputSurface
                if (sameSurface && width == frayxelOutputViewW && height == frayxelOutputViewH) return@execute
                reconfigureFrayxelPipeline(c, surface, width, height, relaunchIfRecreated = !sameSurface)
                return@execute
            }
            if (!lsfgContextActive) {
                // init path attaches the current VirtualSession.outputSurface itself.
                return@execute
            }
            runCatching { NativeBridge.setOutputSurface(surface, width, height) }
                .onFailure { LsfgLog.w(TAG, "setOutputSurface(available) failed", it) }
        }
    }

    fun onOutputSurfaceLost() {
        worker.execute {
            if (shuttingDown) return@execute
            if (engine == FrameGenEngine.FRAYXEL) {
                if (frayxelHandle != 0L) {
                    runCatching { FrayxelNative.nativeReleaseSurface(frayxelHandle) }
                }
                frayxelConfigured = false
                frayxelOutputSurface = null
                frayxelOutputViewW = 0
                frayxelOutputViewH = 0
                runCatching { client?.releaseDisplay() }
                displayId = -1
                return@execute
            }
            runCatching { NativeBridge.setOutputSurface(null, 0, 0) }
                .onFailure { LsfgLog.w(TAG, "setOutputSurface(lost) failed", it) }
        }
    }

    fun injectTouch(action: Int, actionIndex: Int, ids: IntArray, xs: IntArray, ys: IntArray,
                    downTimeMs: Long, eventTimeMs: Long) {
        client?.submitTouch(action, actionIndex, ids, xs, ys, downTimeMs, eventTimeMs)
    }

    fun injectScroll(x: Int, y: Int, dx: Float, dy: Float) {
        client?.submitScroll(x, y, dx, dy)
    }

    fun requestStop() {
        mainHandler.post { stopSelf() }
    }

    // ---------------------------------------------------------------------------------------
    // Live settings
    // ---------------------------------------------------------------------------------------

    private fun reinitLiveParams() {
        worker.execute {
            if (shuttingDown || !sessionRunning) return@execute
            if (engine == FrameGenEngine.FRAYXEL) {
                applyFrayxelConfig()
                return@execute
            }
            val w = displayW
            val h = displayH
            if (w <= 0 || h <= 0 || capture?.isAlive() != true) return@execute
            LsfgLog.i(TAG, "reinit native context ${w}x${h}")
            capture?.setNativeInputEnabled(false)
            if (lsfgContextActive) {
                runCatching { NativeBridge.destroyContext() }
                lsfgContextActive = false
            }
            configureNativeForSession(LsfgPreferences(this).load())
            val rc = initNativeContext(w, h)
            if (rc >= 0) {
                lsfgContextActive = true
                attachOutputSurfaceIfAny()
                capture?.setNativeInputEnabled(true)
            } else {
                reportFailure("Frame generation init failed (rc=$rc)")
            }
        }
    }

    private fun applyDisplayResolutionChange() {
        worker.execute {
            if (shuttingDown || !sessionRunning) return@execute
            val c = client ?: return@execute
            val newSize = VirtualDisplaySizes.resolve(this, LsfgPreferences(this).load())
            if (newSize.width == displayW && newSize.height == displayH && newSize.densityDpi == displayDpi) return@execute
            LsfgLog.i(TAG, "resolution change ${displayW}x${displayH} -> ${newSize.width}x${newSize.height}")
            if (engine == FrameGenEngine.FRAYXEL) {
                val out = VirtualSession.outputSurface
                val viewW = VirtualSession.outputWidth
                val viewH = VirtualSession.outputHeight
                if (out == null || !out.isValid) {
                    reportFailure("Display surface unavailable")
                    return@execute
                }
                displayW = newSize.width
                displayH = newSize.height
                displayDpi = newSize.densityDpi
                VirtualSession.update { it.copy(displayWidth = newSize.width, displayHeight = newSize.height) }
                val input = startFrayxelPipeline(out, viewW, viewH, displayW, displayH)
                if (input == null) {
                    reportFailure("Could not restart Frayxel at the new resolution")
                    return@execute
                }
                var ok = c.resizeDisplay(displayW, displayH, displayDpi, input)
                if (!ok) {
                    c.releaseDisplay()
                    displayId = c.createDisplay(displayW, displayH, displayDpi, input, targetPackage.orEmpty())
                    ok = displayId > 0
                    if (ok) targetPackage?.let { launchFrayxelTarget(c, it) }
                }
                if (!ok) reportFailure("Could not resize virtual display")
                return@execute
            }
            val oldCapture = capture
            oldCapture?.setNativeInputEnabled(false)
            if (lsfgContextActive) {
                runCatching { NativeBridge.destroyContext() }
                lsfgContextActive = false
            }
            val newCapture = VirtualDisplayCapture(this)
            val newSurface = newCapture.start(newSize.width, newSize.height) { onFirstFrame() }
            var ok = c.resizeDisplay(newSize.width, newSize.height, newSize.densityDpi, newSurface)
            if (!ok) {
                LsfgLog.w(TAG, "resizeDisplay failed; recreating display")
                c.releaseDisplay()
                displayId = c.createDisplay(newSize.width, newSize.height, newSize.densityDpi, newSurface, targetPackage.orEmpty())
                ok = displayId > 0
                if (ok) {
                    targetPackage?.let { pkg ->
                        launchComponent(pkg)?.let { comp ->
                            mainHandler.post {
                                c.launchActivity(comp, pkg)
                            }
                        }
                    }
                }
            }
            if (!ok) {
                newCapture.stop()
                reportFailure("Could not resize virtual display")
                return@execute
            }
            oldCapture?.stop()
            capture = newCapture
            displayW = newSize.width
            displayH = newSize.height
            displayDpi = newSize.densityDpi
            VirtualSession.update { it.copy(displayWidth = newSize.width, displayHeight = newSize.height) }
            configureNativeForSession(LsfgPreferences(this).load())
            val rc = initNativeContext(newSize.width, newSize.height)
            if (rc < 0) {
                reportFailure("Frame generation init failed (rc=$rc)")
                return@execute
            }
            lsfgContextActive = true
            attachOutputSurfaceIfAny()
            newCapture.setNativeInputEnabled(true)
            if (fpsCounterEnabled.get()) newCapture.startFpsCounter()
            if (frameGraphEnabled.get()) newCapture.startFrameGraph()
        }
    }

    // ---------------------------------------------------------------------------------------
    // Floating settings button (drawer overlay) + HUD wiring
    // ---------------------------------------------------------------------------------------

    private fun showDrawer() {
        if (drawer != null || shuttingDown) return
        val prefs = LsfgPreferences(this)
        val initial = prefs.load()
        val dr = SettingsDrawerOverlay(this, initial.overlayMode)
        dr.setBypassListener { bypass ->
            applyBypass(bypass)
            updateStatus("")
        }
        dr.setStopOverlayListener { stopSelf() }
        dr.setFpsCounterListener { enabled ->
            fpsCounterEnabled.set(enabled)
            if (enabled) {
                capture?.startFpsCounter()
                if (capture == null && prefs.load().fpsCounterEnabled) {
                    // Capture not ready yet; initial preference handles it on setup.
                }
            } else capture?.stopFpsCounter()
            VirtualSession.setFpsText("")
        }
        dr.setFrameGraphListener { enabled ->
            frameGraphEnabled.set(enabled)
            if (enabled) capture?.startFrameGraph() else capture?.stopFrameGraph()
        }
        dr.setLiveParamsListener { reinitLiveParams() }
        dr.setResolutionChangeListener { applyDisplayResolutionChange() }
        dr.setInitialFpsCounterState(initial.fpsCounterEnabled || benchmarkRequested)
        dr.setInitialFrameGraphState(initial.frameGraphEnabled)
        dr.show()
        drawer = dr
    }

    private fun updateStatus(text: String) {
        VirtualSession.update { it.copy(status = text) }
    }

    private fun reportFailure(message: String) {
        LsfgLog.w(TAG, message)
        updateStatus(message)
        sessionRunning = false
        mainHandler.postDelayed({ if (!shuttingDown) stopSelf() }, 1200L)
    }

    // ---------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------

    override fun onDestroy() {
        LsfgLog.i(TAG, "onDestroy — tearing down virtual display session")
        shuttingDown = true
        stopBenchmarkProgressPoller()
        autoTunePrompt?.hide()
        autoTunePrompt = null
        mainHandler.removeCallbacks(autoTuneProgress)
        AutoTuneController.cancel()

        val dr = drawer
        drawer = null
        mainHandler.post { runCatching { dr?.hide() } }

        runCatching {
            worker.submit {
                capture?.stop()
                capture = null
                if (frayxelHandle != 0L) {
                    runCatching { FrayxelNative.nativeReleaseSurface(frayxelHandle) }
                    runCatching { FrayxelNative.nativeDestroy(frayxelHandle) }
                    frayxelHandle = 0L
                }
                frayxelConfigured = false
                frayxelOutputSurface = null
                runCatching { NativeBridge.setOutputSurface(null, 0, 0) }
                if (lsfgContextActive) {
                    runCatching { NativeBridge.destroyContext() }
                    lsfgContextActive = false
                }
                runCatching { NativeBridge.setVsyncPeriodNs(0L) }
                client?.shutdown()
                client = null
            }.get(2500, TimeUnit.MILLISECONDS)
        }
        worker.shutdownNow()

        VirtualSession.unregisterService(this)
        VirtualSession.update { it.copy(running = false) }
        if (VirtualSession.state.value.status.isEmpty() || !sessionRunning) {
            // Keep error/status text so SessionActivity can show why a failed session ended.
        }
        AutoOverlayController.onSessionStopped(applicationContext)
        sessionRunning = false
        val p = LsfgPreferences(this)
        AppPresets(this).switchTo(p.load().targetPackage)
        refreshConfigState(p)
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------
    // Auto setup / benchmark (existing feature hooks, adapted to in-app display)
    // ---------------------------------------------------------------------------------------

    private fun maybeStartBenchmark() {
        if (!benchmarkRequested || benchmarkStarted || shuttingDown) return
        benchmarkStarted = true
        startBenchmarkProgressPoller()
        BenchmarkController.start(applicationContext, object : BenchmarkController.Hooks {
            override fun requestReinit() {
                val latch = CountDownLatch(1)
                worker.execute {
                    reinitLiveParamsSync()
                    latch.countDown()
                }
                latch.await(15, TimeUnit.SECONDS)
            }

            override fun activeRenderWidth(): Int = displayW
            override fun activeRenderHeight(): Int = displayH
            override fun setDirectDisplay(direct: Boolean): Boolean {
                // The in-app SurfaceView is always the direct output path now.
                return true
            }

            override fun targetPackage(): String? = LsfgPreferences(this@LsfgForegroundService).load().targetPackage

            override fun vsyncPeriodNs(): Long {
                val hz = runCatching {
                    @Suppress("DEPRECATION")
                    (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager)
                        .defaultDisplay.refreshRate
                }.getOrNull() ?: return 0L
                if (hz <= 0f) return 0L
                return (1_000_000_000.0 / hz).toLong()
            }

            override fun onCompleted(state: BenchmarkController.State.Completed) {
                LsfgLog.i(TAG, "benchmark completed — report=${state.reportFile.absolutePath}")
                lastBenchmarkReport = state.reportFile
                mainHandler.post {
                    stopBenchmarkProgressPoller()
                    runCatching {
                        val intent = BenchmarkLogWriter.buildShareIntent(
                            this@LsfgForegroundService, state.reportFile,
                        )
                        val chooser = Intent.createChooser(intent, "Share LSFG benchmark report")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(chooser)
                    }.onFailure { LsfgLog.w(TAG, "failed to launch share chooser", it) }
                    stopSelf()
                }
            }

            override fun onFailed(state: BenchmarkController.State.Failed) {
                LsfgLog.w(TAG, "benchmark failed: ${state.message}")
                mainHandler.post {
                    stopBenchmarkProgressPoller()
                    stopSelf()
                }
            }
        })
    }

    private fun reinitLiveParamsSync() {
        if (engine == FrameGenEngine.FRAYXEL) {
            applyFrayxelConfig()
            return
        }
        val w = displayW
        val h = displayH
        if (w <= 0 || h <= 0) return
        capture?.setNativeInputEnabled(false)
        if (lsfgContextActive) {
            runCatching { NativeBridge.destroyContext() }
            lsfgContextActive = false
        }
        configureNativeForSession(LsfgPreferences(this).load())
        val rc = initNativeContext(w, h)
        if (rc >= 0) {
            lsfgContextActive = true
            attachOutputSurfaceIfAny()
            capture?.setNativeInputEnabled(true)
        }
    }

    private fun startBenchmarkProgressPoller() {
        if (benchmarkProgressPoller != null) return
        val poll = object : Runnable {
            override fun run() {
                val st = BenchmarkController.currentState()
                when (st) {
                    is BenchmarkController.State.Running -> {
                        val elapsed = (System.currentTimeMillis() - st.phaseStartedAtMs).coerceAtLeast(0L)
                        val phase = when (st.phase) {
                            BenchmarkController.Phase.WARMUP -> "warming up"
                            BenchmarkController.Phase.SAMPLING -> "sampling"
                        }
                        val label = "Run ${st.runIndex + 1}/${st.totalRuns} · ${st.precision.label} ×${st.multiplier} — $phase"
                        VirtualSession.update { it.copy(status = "$label (${elapsed / 1000}s)") }
                        mainHandler.postDelayed(this, 200L)
                    }
                    is BenchmarkController.State.Completed,
                    is BenchmarkController.State.Failed -> benchmarkProgressPoller = null
                    BenchmarkController.State.Idle -> mainHandler.postDelayed(this, 200L)
                }
            }
        }
        benchmarkProgressPoller = poll
        mainHandler.post(poll)
    }

    private fun stopBenchmarkProgressPoller() {
        benchmarkProgressPoller?.let { mainHandler.removeCallbacks(it) }
        benchmarkProgressPoller = null
    }

    private fun offerAutoTune() {
        if (shuttingDown || autoTunePrompt != null) return
        val pkg = autoTunePkg ?: return
        AutoTuneController.waitForUser()
        autoTunePrompt = AutoTunePrompt(this, onStart = {
            AutoTuneController.start(pkg, autoTuneHooks)
            mainHandler.post(autoTuneProgress)
        }, onCancel = { stopSelf() }).also { it.show() }
    }

    private val autoTuneProgress = object : Runnable {
        override fun run() {
            val st = AutoTuneController.state as? AutoTuneController.State.Running ?: return
            val what = if (st.settings == null) "measuring the app" else "testing settings"
            VirtualSession.update { it.copy(status = "Auto setup · step ${st.step} · $what") }
            mainHandler.postDelayed(this, 250L)
        }
    }

    private val autoTuneHooks = object : AutoTuneController.Hooks {
        override fun reinitAndWait(): Boolean {
            val done = CountDownLatch(1)
            worker.execute {
                reinitLiveParamsSync()
                done.countDown()
            }
            if (!done.await(12, TimeUnit.SECONDS)) return false
            return if (engine == FrameGenEngine.FRAYXEL) displayW > 0 && frayxelConfigured
            else lsfgContextActive && displayW > 0
        }

        override fun setPaused(paused: Boolean) {
            applyBypass(paused)
        }

        @Suppress("DEPRECATION")
        private fun display() = (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
        override fun displayHz(): Double = display().refreshRate.toDouble()
        override fun panelHz(): Double {
            val d = display()
            val now = d.mode
            return d.supportedModes
                .filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }
                .maxOfOrNull { it.refreshRate.toDouble() } ?: d.refreshRate.toDouble()
        }
        override fun canScaleCapture(): Boolean = false
        override fun onFinished() {
            mainHandler.post {
                packageManager.getLaunchIntentForPackage(packageName)?.let {
                    runCatching { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
                stopSelf()
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Notification
    // ---------------------------------------------------------------------------------------

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel_session),
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, LsfgForegroundService::class.java).setAction(ACTION_STOP)
        val stopPending = android.app.PendingIntent.getService(
            this, 0, stopIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_session_title))
            .setContentText(getString(R.string.notif_session_text))
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setContentIntent(stopPending)
            .build()
    }

    companion object {
        private const val TAG = "LsfgFGS"
        private const val CHANNEL_ID = "lsfg_session"
        private const val NOTIF_ID = 1001

        @Volatile
        var lastBenchmarkReport: File? = null

        const val ACTION_START = "com.lsfg.android.action.START_SESSION"
        const val ACTION_STOP = "com.lsfg.android.action.STOP_SESSION"
        const val EXTRA_TARGET_PACKAGE = "target_package"
        const val EXTRA_FPS_COUNTER = "fps_counter"
        const val EXTRA_CAPTURE_SOURCE = "capture_source"
        const val EXTRA_AUTO_TUNE = "auto_tune"
        const val EXTRA_BENCHMARK_REQUESTED = "benchmark_requested"

        @Volatile
        var sessionRunning: Boolean = false
            private set

        fun buildStartIntent(
            ctx: Context,
            targetPackage: String?,
            fpsCounter: Boolean = false,
            captureSource: CaptureSource = CaptureSource.SHIZUKU,
            autoTune: Boolean = false,
            benchmark: Boolean = false,
        ): Intent = Intent(ctx, LsfgForegroundService::class.java)
            .setAction(ACTION_START)
            .putExtra(EXTRA_TARGET_PACKAGE, targetPackage)
            .putExtra(EXTRA_FPS_COUNTER, fpsCounter)
            .putExtra(EXTRA_CAPTURE_SOURCE, captureSource.prefValue)
            .putExtra(EXTRA_AUTO_TUNE, autoTune)
            .putExtra(EXTRA_BENCHMARK_REQUESTED, benchmark)

        fun buildShizukuStartIntent(ctx: Context, targetPackage: String?, fpsCounter: Boolean): Intent =
            buildStartIntent(ctx, targetPackage, fpsCounter, CaptureSource.SHIZUKU)

        fun buildRootStartIntent(ctx: Context, targetPackage: String?, fpsCounter: Boolean): Intent =
            buildStartIntent(ctx, targetPackage, fpsCounter, CaptureSource.ROOT)

        fun buildShizukuBenchmarkStartIntent(ctx: Context, targetPackage: String?): Intent =
            buildStartIntent(ctx, targetPackage, false, CaptureSource.SHIZUKU, benchmark = true)

        fun buildRootBenchmarkStartIntent(ctx: Context, targetPackage: String?): Intent =
            buildStartIntent(ctx, targetPackage, false, CaptureSource.ROOT, benchmark = true)

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, LsfgForegroundService::class.java).setAction(ACTION_STOP))
        }
    }
}
