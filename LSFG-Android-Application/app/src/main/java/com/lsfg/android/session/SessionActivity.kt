package com.lsfg.android.session

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.lsfg.android.prefs.CaptureSource
import com.lsfg.android.prefs.LsfgPreferences
import com.lsfg.android.prefs.VirtualDisplaySizes

/**
 * In-app full-screen player: shows the interpolated virtual display output on a SurfaceView,
 * forwards touch / scroll input to the virtual display and keeps the floating settings button
 * (SettingsDrawerOverlay) available for live tuning.
 */
class SessionActivity : Activity() {

    private lateinit var surfaceView: AspectSurfaceView
    private lateinit var statusView: TextView
    private lateinit var fpsView: TextView
    private lateinit var graphView: FrameGraphView
    private val mainHandler = Handler(Looper.getMainLooper())

    private var attachedSurface: Surface? = null
    private var attachedW = 0
    private var attachedH = 0
    private var displayAspect = 16f / 9f
    private var everStarted = false
    private var ending = false
    private var lastGraphSerial = 0L
    private var runningMain = false
    private var vsyncCallback: Choreographer.FrameCallback? = null
    private var targetRefreshHz: Float = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        configureHighRefreshRate()
        enterImmersive()

        val prefs = LsfgPreferences(this)
        val cfg = prefs.load()
        val initialSize = VirtualDisplaySizes.resolve(this, cfg)
        displayAspect = initialSize.width.toFloat() / initialSize.height.toFloat()

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = AspectSurfaceView(this).apply {
            aspect = displayAspect
            holder.setFormat(PixelFormat.OPAQUE)
            setZOrderMediaOverlay(false)
        }
        root.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        fpsView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x80000000.toInt())
            textSize = 12f
            setPadding(24, 12, 24, 12)
            visibility = View.GONE
        }
        root.addView(
            fpsView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ).apply { topMargin = 48; leftMargin = 24 },
        )

        graphView = FrameGraphView(this).apply { visibility = View.GONE }
        val density = resources.displayMetrics.density
        root.addView(
            graphView,
            FrameLayout.LayoutParams(
                (density * 220f).toInt(),
                (density * 80f).toInt(),
                Gravity.TOP or Gravity.START,
            ).apply { topMargin = 112; leftMargin = 24 },
        )

        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(36, 24, 36, 24)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(
            statusView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        setContentView(root)

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                attachSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                attachSurface(holder.surface)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                attachedSurface = null
                attachedW = 0
                attachedH = 0
                VirtualSession.detachOutputSurface(holder.surface)
            }
        })

        surfaceView.setOnTouchListener { _, event -> forwardTouch(event) }
        surfaceView.setOnGenericMotionListener { _, event -> forwardScroll(event) }

        val target = intent.getStringExtra(EXTRA_TARGET_PACKAGE)
        val autoTune = intent.getBooleanExtra(EXTRA_AUTO_TUNE, false)
        val benchmark = intent.getBooleanExtra(EXTRA_BENCHMARK, false)
        val source = CaptureSource.fromPref(intent.getStringExtra(EXTRA_CAPTURE_SOURCE))
        if (target.isNullOrEmpty()) {
            finish()
            return
        }
        if (!LsfgForegroundService.sessionRunning) {
            val start = LsfgForegroundService.buildStartIntent(
                ctx = this,
                targetPackage = target,
                fpsCounter = cfg.fpsCounterEnabled,
                captureSource = source,
                autoTune = autoTune,
                benchmark = benchmark,
            )
            ContextCompat.startForegroundService(this, start)
        }
    }

    private fun configureHighRefreshRate() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        val display = wm.defaultDisplay
        val hz = runCatching {
            display.supportedModes.maxOfOrNull { it.refreshRate } ?: display.refreshRate
        }.getOrDefault(60f)
        if (!(hz > 1f)) return
        targetRefreshHz = hz
        runCatching {
            window.attributes = window.attributes.apply { preferredRefreshRate = hz }
        }
        if (Build.VERSION.SDK_INT >= 35) {
            runCatching {
                window.decorView.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_HIGH)
            }
        }
    }

    private fun applySurfaceFrameRate(surface: Surface) {
        if (!(targetRefreshHz > 1f) || !surface.isValid) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                surface.setFrameRate(
                    targetRefreshHz,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS,
                )
            }
        }
    }

    private fun attachSurface(surface: Surface) {
        val state = VirtualSession.state.value
        val sw = surfaceView.width
        val sh = surfaceView.height
        if (sw <= 0 || sh <= 0 || !surface.isValid) return
        if (attachedSurface === surface && attachedW == sw && attachedH == sh) return
        attachedSurface = surface
        attachedW = sw
        attachedH = sh
        applySurfaceFrameRate(surface)
        VirtualSession.attachOutputSurface(surface, sw, sh)
    }

    private fun reattachIfGeometryChanged() {
        val surface = attachedSurface ?: return
        if (!surface.isValid) return
        val sw = surfaceView.width
        val sh = surfaceView.height
        if (sw > 0 && sh > 0 && (sw != attachedW || sh != attachedH)) {
            attachedW = sw
            attachedH = sh
            applySurfaceFrameRate(surface)
            VirtualSession.attachOutputSurface(surface, sw, sh)
        }
    }

    private fun forwardTouch(event: MotionEvent): Boolean {
        val state = VirtualSession.state.value
        val dw = state.displayWidth
        val dh = state.displayHeight
        val vw = surfaceView.width
        val vh = surfaceView.height
        if (dw <= 0 || dh <= 0 || vw <= 0 || vh <= 0) return true
        val sx = dw.toFloat() / vw.toFloat()
        val sy = dh.toFloat() / vh.toFloat()
        val count = event.pointerCount
        if (count < 1) return true
        val ids = IntArray(count)
        val xs = IntArray(count)
        val ys = IntArray(count)
        for (i in 0 until count) {
            ids[i] = event.getPointerId(i)
            xs[i] = (event.getX(i) * sx).toInt().coerceIn(0, dw - 1)
            ys[i] = (event.getY(i) * sy).toInt().coerceIn(0, dh - 1)
        }
        VirtualSession.submitTouch(
            event.actionMasked,
            event.actionIndex,
            ids, xs, ys,
            event.downTime,
            event.eventTime,
        )
        return true
    }

    private fun forwardScroll(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return false
        val state = VirtualSession.state.value
        val dw = state.displayWidth
        val dh = state.displayHeight
        val vw = surfaceView.width
        val vh = surfaceView.height
        if (dw <= 0 || dh <= 0 || vw <= 0 || vh <= 0) return true
        val x = (event.x * dw / vw).toInt().coerceIn(0, dw - 1)
        val y = (event.y * dh / vh).toInt().coerceIn(0, dh - 1)
        val dx = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        val dy = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        VirtualSession.submitScroll(x, y, dx, dy)
        return true
    }

    override fun onResume() {
        super.onResume()
        runningMain = true
        startVsyncLoop()
        mainHandler.post(pollRunnable)
    }

    override fun onPause() {
        runningMain = false
        stopVsyncLoop()
        mainHandler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        VirtualSession.stop()
        finish()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(pollRunnable)
        stopVsyncLoop()
        VirtualSession.detachOutputSurface(attachedSurface)
        super.onDestroy()
    }

    private fun startVsyncLoop() {
        stopVsyncLoop()
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!runningMain || vsyncCallback !== this) return
                runCatching { NativeBridge.reportVsync(frameTimeNanos) }
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        vsyncCallback = cb
        Choreographer.getInstance().postFrameCallback(cb)
    }

    private fun stopVsyncLoop() {
        vsyncCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        vsyncCallback = null
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!runningMain) return
            val state = VirtualSession.state.value
            if (state.running) everStarted = true
            if (state.displayWidth > 0 && state.displayHeight > 0) {
                val aspect = state.displayWidth.toFloat() / state.displayHeight.toFloat()
                if (kotlin.math.abs(aspect - displayAspect) > 0.001f) {
                    displayAspect = aspect
                    surfaceView.aspect = aspect
                    surfaceView.requestLayout()
                }
            }
            val status = state.status
            statusView.text = status
            statusView.visibility = if (status.isNotEmpty()) View.VISIBLE else View.GONE

            val fpsText = VirtualSession.fpsText
            if (fpsText.isNotEmpty()) {
                fpsView.text = fpsText
                fpsView.visibility = View.VISIBLE
            } else {
                // Hide when the user turned the FPS counter off; keep off preference in drawer.
                val prefs = LsfgPreferences(this@SessionActivity).load()
                fpsView.visibility = if (prefs.fpsCounterEnabled) View.VISIBLE else View.GONE
            }

            val prefs = LsfgPreferences(this@SessionActivity).load()
            graphView.visibility = if (prefs.frameGraphEnabled) View.VISIBLE else View.GONE
            val serial = VirtualSession.graphSerial
            if (serial != lastGraphSerial) {
                lastGraphSerial = serial
                graphView.pushSample(
                    VirtualSession.graphRealFps,
                    VirtualSession.graphGenFps,
                    VirtualSession.graphRealFps + VirtualSession.graphGenFps,
                )
            }

            if (everStarted && !state.running && !ending) {
                ending = true
                if (status.isNotEmpty()) {
                    // Failure message: leave it on screen briefly so the user can read it.
                    mainHandler.postDelayed({ if (!isFinishing) finish() }, 2500L)
                } else {
                    finish()
                    return
                }
            }
            reattachIfGeometryChanged()
            mainHandler.postDelayed(this, 120L)
        }
    }

    private fun enterImmersive() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    /** SurfaceView that keeps the virtual display's aspect ratio (letterboxed, no distortion). */
    private class AspectSurfaceView(context: Context) : SurfaceView(context) {
        var aspect: Float = 16f / 9f
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val availW = MeasureSpec.getSize(widthMeasureSpec)
            val availH = MeasureSpec.getSize(heightMeasureSpec)
            var w = availW
            var h = if (aspect > 0f) (w / aspect).toInt() else availH
            if (h > availH) {
                h = availH
                w = if (aspect > 0f) (h * aspect).toInt() else availW
            }
            setMeasuredDimension(w.coerceAtLeast(1), h.coerceAtLeast(1))
        }
    }

    companion object {
        private const val EXTRA_TARGET_PACKAGE = "target_package"
        private const val EXTRA_AUTO_TUNE = "auto_tune"
        private const val EXTRA_BENCHMARK = "benchmark"
        private const val EXTRA_CAPTURE_SOURCE = "capture_source"

        fun start(
            ctx: Context,
            targetPackage: String,
            autoTune: Boolean = false,
            benchmark: Boolean = false,
            captureSource: CaptureSource = CaptureSource.SHIZUKU,
        ) {
            val intent = Intent(ctx, SessionActivity::class.java)
                .putExtra(EXTRA_TARGET_PACKAGE, targetPackage)
                .putExtra(EXTRA_AUTO_TUNE, autoTune)
                .putExtra(EXTRA_BENCHMARK, benchmark)
                .putExtra(EXTRA_CAPTURE_SOURCE, captureSource.prefValue)
            if (ctx !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        }
    }
}
