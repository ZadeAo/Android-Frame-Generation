package com.lsfg.android.session

import android.content.Context
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface

/**
 * Receives the virtual display's composited frames through an [ImageReader] and feeds each
 * HardwareBuffer to the native LSFG render loop. Same wiring as the former MediaProjection
 * LSFG-mode capture, but the producer is the privileged VirtualDisplay instead of screen capture.
 */
class VirtualDisplayCapture(@Suppress("unused") private val ctx: Context) {

    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    private var nativeInputEnabled: Boolean = false

    @Volatile
    private var firstFrameDelivered: Boolean = false
    private var onFirstFrame: (() -> Unit)? = null
    private var frameLogCount = 0

    var width: Int = 0
        private set
    var height: Int = 0
        private set

    fun start(width: Int, height: Int, onFirstFrame: (() -> Unit)? = null): Surface {
        stop()
        this.width = width
        this.height = height
        this.onFirstFrame = onFirstFrame
        firstFrameDelivered = false
        frameLogCount = 0

        val t = HandlerThread("lsfg-vdisplay-capture", Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start() }
        val h = Handler(t.looper)
        thread = t
        handler = h

        val r = ImageReader.newInstance(
            width,
            height,
            android.graphics.PixelFormat.RGBA_8888,
            5,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
        )
        r.setOnImageAvailableListener({ source ->
            val image = runCatching { source.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if (frameLogCount < 8) {
                    frameLogCount++
                    LsfgLog.i(TAG, "virtual display frame #$frameLogCount ts=${image.timestamp} ${image.width}x${image.height}")
                }
                if (image.timestamp > 0L) {
                    com.lsfg.android.benchmark.CaptureStats.record(System.nanoTime() - image.timestamp)
                }
                val hb = image.hardwareBuffer
                if (hb != null) {
                    if (nativeInputEnabled) {
                        runCatching { NativeBridge.pushFrame(hb, image.timestamp) }
                            .onFailure { LsfgLog.w(TAG, "pushFrame failed", it) }
                        if (!firstFrameDelivered) {
                            firstFrameDelivered = true
                            onFirstFrame?.invoke()
                        }
                    }
                    hb.close()
                }
            } finally {
                image.close()
            }
        }, h)
        reader = r
        return r.surface
    }

    fun setNativeInputEnabled(enabled: Boolean) {
        nativeInputEnabled = enabled
    }

    fun surface(): Surface? = reader?.surface

    fun isAlive(): Boolean = reader != null

    fun stop() {
        nativeInputEnabled = false
        stopFpsCounter()
        stopFrameGraph()
        val r = reader
        reader = null
        runCatching { r?.close() }
        val t = thread
        thread = null
        handler = null
        runCatching { t?.quitSafely() }
    }

    // ---------------------------------------------------------------------------------------
    // FPS / frame graph pollers (native counters)
    // ---------------------------------------------------------------------------------------

    private var fpsThread: HandlerThread? = null
    private var fpsHandler: Handler? = null
    private var fpsPoller: Runnable? = null
    private var graphPoller: Runnable? = null

    @Volatile
    private var lastUniqueCaptureCount: Long = 0L
    @Volatile
    private var lastPostedCount: Long = 0L
    private var fpsWindowStartMs: Long = 0L

    @Volatile
    private var graphLastUniqueCaptureCount: Long = 0L
    @Volatile
    private var graphLastGeneratedCount: Long = 0L
    private var graphWindowStartMs: Long = 0L
    @Volatile
    private var graphRealEma: Float = 0f
    @Volatile
    private var graphGenEma: Float = 0f

    private fun ensureFpsThread(): Handler {
        val existing = fpsHandler
        if (existing != null) return existing
        val t = HandlerThread("lsfg-vdisplay-hud").also { it.start() }
        val h = Handler(t.looper)
        fpsThread = t
        fpsHandler = h
        return h
    }

    private fun maybeQuitFpsThread() {
        if (fpsPoller == null && graphPoller == null) {
            fpsThread?.quitSafely()
            fpsThread = null
            fpsHandler = null
        }
    }

    @Synchronized
    fun startFpsCounter() {
        if (fpsPoller != null) return
        val h = ensureFpsThread()
        fpsWindowStartMs = SystemClock.elapsedRealtime()
        lastUniqueCaptureCount = runCatching { NativeBridge.getUniqueCaptureCount() }.getOrDefault(0L)
        lastPostedCount = runCatching { NativeBridge.getPostedFrameCount() }.getOrDefault(0L)
        val poll = object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                val elapsed = (now - fpsWindowStartMs).coerceAtLeast(1L)
                fpsWindowStartMs = now
                val uniqNow = runCatching { NativeBridge.getUniqueCaptureCount() }.getOrDefault(0L)
                val uniqDelta = (uniqNow - lastUniqueCaptureCount).coerceAtLeast(0L)
                lastUniqueCaptureCount = uniqNow
                val realFps = uniqDelta * 1000f / elapsed
                val postedNow = runCatching { NativeBridge.getPostedFrameCount() }.getOrDefault(0L)
                val postedDelta = (postedNow - lastPostedCount).coerceAtLeast(0L)
                lastPostedCount = postedNow
                val totalFps = postedDelta * 1000f / elapsed
                val latency = runCatching { NativeBridge.getAverageLatencyMs() }.getOrDefault(0.0)
                val queue = runCatching { NativeBridge.getAverageQueueMs() }.getOrDefault(0.0)
                VirtualSession.setFpsText(
                    "real ${"%.1f".format(realFps)} fps · total ${"%.1f".format(totalFps)} fps " +
                        "(latency: ${"%.1f".format(latency)} ms · queue: ${"%.1f".format(queue)} ms)",
                )
                fpsHandler?.postDelayed(this, 1000L)
            }
        }
        fpsPoller = poll
        h.postDelayed(poll, 1000L)
    }

    @Synchronized
    fun stopFpsCounter() {
        fpsPoller?.let { fpsHandler?.removeCallbacks(it) }
        fpsPoller = null
        VirtualSession.setFpsText("")
        maybeQuitFpsThread()
    }

    @Synchronized
    fun startFrameGraph() {
        if (graphPoller != null) return
        val h = ensureFpsThread()
        graphWindowStartMs = SystemClock.elapsedRealtime()
        graphLastUniqueCaptureCount = runCatching { NativeBridge.getUniqueCaptureCount() }.getOrDefault(0L)
        graphLastGeneratedCount = runCatching { NativeBridge.getGeneratedFrameCount() }.getOrDefault(0L)
        graphRealEma = 0f
        graphGenEma = 0f
        val poll = object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                val elapsed = (now - graphWindowStartMs).coerceAtLeast(1L)
                graphWindowStartMs = now
                val uniqNow = runCatching { NativeBridge.getUniqueCaptureCount() }.getOrDefault(0L)
                val uniqDelta = (uniqNow - graphLastUniqueCaptureCount).coerceAtLeast(0L)
                graphLastUniqueCaptureCount = uniqNow
                val realRaw = uniqDelta * 1000f / elapsed
                val genNow = runCatching { NativeBridge.getGeneratedFrameCount() }.getOrDefault(0L)
                val genDelta = (genNow - graphLastGeneratedCount).coerceAtLeast(0L)
                graphLastGeneratedCount = genNow
                val genRaw = genDelta * 1000f / elapsed
                val alpha = 0.35f
                graphRealEma = if (graphRealEma <= 0.01f) realRaw else alpha * realRaw + (1f - alpha) * graphRealEma
                graphGenEma = if (graphGenEma <= 0.01f) genRaw else alpha * genRaw + (1f - alpha) * graphGenEma
                VirtualSession.pushFrameGraphSample(graphRealEma, graphGenEma)
                fpsHandler?.postDelayed(this, 200L)
            }
        }
        graphPoller = poll
        h.postDelayed(poll, 200L)
    }

    @Synchronized
    fun stopFrameGraph() {
        graphPoller?.let { fpsHandler?.removeCallbacks(it) }
        graphPoller = null
        maybeQuitFpsThread()
    }

    companion object {
        private const val TAG = "VDisplayCapture"
    }
}
