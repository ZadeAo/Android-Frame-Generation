package com.lsfg.android.session

import android.content.Intent
import android.os.IBinder
import android.view.Surface
import com.lsfg.android.engine.VirtualDisplayHost
import com.lsfg.android.shizuku.IVirtualDisplayControl
import com.topjohnwu.superuser.ipc.RootService
import kotlin.system.exitProcess

/** Root helper service (libsu RootService). Same virtual-display host, running as uid 0. */
class RootVirtualDisplayService : RootService() {

    override fun onBind(intent: Intent): IBinder = impl

    private val host by lazy { VirtualDisplayHost(applicationContext) }

    private val impl = object : IVirtualDisplayControl.Stub() {
        override fun createDisplay(width: Int, height: Int, densityDpi: Int, surface: Surface?, allowedPackage: String?): Int =
            runCatching { host.createDisplay(width, height, densityDpi, surface, allowedPackage) }.getOrDefault(-1)

        override fun resizeDisplay(width: Int, height: Int, densityDpi: Int, surface: Surface?): Boolean =
            runCatching { host.resizeDisplay(width, height, densityDpi, surface) }.getOrDefault(false)

        override fun releaseDisplay() {
            runCatching { host.releaseDisplay() }
        }

        override fun launchActivity(component: String?, allowedPackage: String?): Boolean =
            runCatching { host.launchActivity(component, allowedPackage) }.getOrDefault(false)

        override fun injectTouch(
            action: Int,
            actionIndex: Int,
            ids: IntArray?,
            xs: IntArray?,
            ys: IntArray?,
            downTimeMs: Long,
            eventTimeMs: Long,
        ): Boolean = runCatching {
            host.injectTouch(action, actionIndex, ids, xs, ys, downTimeMs, eventTimeMs)
        }.getOrDefault(false)

        override fun injectKeyEvent(keycode: Int, down: Boolean, metaState: Int, repeat: Int): Boolean =
            runCatching { host.injectKeyEvent(keycode, down, metaState, repeat) }.getOrDefault(false)

        override fun injectTap(x: Int, y: Int): Boolean =
            runCatching { host.injectTap(x, y) }.getOrDefault(false)

        override fun injectSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean =
            runCatching { host.injectSwipe(x1, y1, x2, y2, durationMs) }.getOrDefault(false)

        override fun injectScroll(x: Int, y: Int, dx: Float, dy: Float): Boolean =
            runCatching { host.injectScroll(x, y, dx, dy) }.getOrDefault(false)

        override fun describeBackend(): String = runCatching { host.describeBackend() }.getOrDefault("root")

        override fun destroy() {
            runCatching { host.destroy() }
            exitProcess(0)
        }
    }
}
