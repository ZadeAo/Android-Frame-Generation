package com.lsfg.android.session

import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Process-wide state shared between [SessionActivity] (in-app SurfaceView + touch input) and
 * [LsfgForegroundService] (virtual display session orchestration).
 */
object VirtualSession {

    data class UiState(
        val running: Boolean = false,
        val status: String = "",
        val displayWidth: Int = 1280,
        val displayHeight: Int = 720,
        val targetPackage: String? = null,
    )

    val state = MutableStateFlow(UiState())

    @Volatile
    var service: LsfgForegroundService? = null
        private set

    @Volatile
    var outputSurface: Surface? = null
        private set

    @Volatile
    var outputWidth: Int = 0
        private set

    @Volatile
    var outputHeight: Int = 0
        private set

    @Volatile
    var fpsText: String = ""
        private set

    @Volatile
    var graphRealFps: Float = 0f
        private set

    @Volatile
    var graphGenFps: Float = 0f
        private set

    @Volatile
    var graphSerial: Long = 0L
        private set

    fun registerService(svc: LsfgForegroundService) {
        service = svc
    }

    fun unregisterService(svc: LsfgForegroundService) {
        if (service === svc) service = null
    }

    fun update(stateTransform: (UiState) -> UiState) {
        state.value = stateTransform(state.value)
    }

    fun attachOutputSurface(surface: Surface, width: Int, height: Int) {
        outputSurface = surface
        outputWidth = width
        outputHeight = height
        service?.onOutputSurfaceAvailable(surface, width, height)
    }

    fun detachOutputSurface(surface: Surface? = null) {
        val current = outputSurface ?: return
        if (surface != null && current !== surface) return
        outputSurface = null
        outputWidth = 0
        outputHeight = 0
        service?.onOutputSurfaceLost()
    }

    fun submitTouch(
        action: Int,
        actionIndex: Int,
        ids: IntArray,
        xs: IntArray,
        ys: IntArray,
        downTimeMs: Long,
        eventTimeMs: Long,
    ) {
        service?.injectTouch(action, actionIndex, ids, xs, ys, downTimeMs, eventTimeMs)
    }

    fun submitScroll(x: Int, y: Int, dx: Float, dy: Float) {
        service?.injectScroll(x, y, dx, dy)
    }

    fun setFpsText(text: String) {
        fpsText = text
    }

    fun pushFrameGraphSample(realFps: Float, genFps: Float) {
        graphRealFps = realFps
        graphGenFps = genFps
        graphSerial++
    }

    fun stop() {
        service?.requestStop()
    }

    fun clearSession() {
        state.value = UiState()
        fpsText = ""
        graphRealFps = 0f
        graphGenFps = 0f
    }
}
