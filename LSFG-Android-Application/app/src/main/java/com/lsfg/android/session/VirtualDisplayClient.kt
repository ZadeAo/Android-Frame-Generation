package com.lsfg.android.session

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.view.Surface
import com.lsfg.android.BuildConfig
import com.lsfg.android.prefs.CaptureSource
import com.lsfg.android.shizuku.IVirtualDisplayControl
import com.topjohnwu.superuser.ipc.RootService
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * App-side client for the privileged virtual display helper (Shizuku user service or libsu root
 * service). All binder calls are synchronous; call setup methods from a background thread and
 * use [submitTouch]/[submitScroll]/[submitKey] for low-latency input so the UI thread never blocks.
 */
class VirtualDisplayClient(private val ctx: Context) {

    @Volatile
    private var service: IVirtualDisplayControl? = null
    @Volatile
    private var mode: CaptureSource = CaptureSource.SHIZUKU
    private val mainHandler = Handler(Looper.getMainLooper())
    private val inputExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lsfg-vd-input").apply { isDaemon = true }
    }

    private var shizukuConnection: ServiceConnection? = null
    private var rootConnection: ServiceConnection? = null

    private fun userServiceArgs() = Shizuku.UserServiceArgs(
        ComponentName(BuildConfig.APPLICATION_ID, ShizukuVirtualDisplayService::class.java.name),
    )
        .daemon(false)
        .processNameSuffix("vdisplay")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)
        .tag("lsfg_vdisplay")

    /** Binds the helper service and waits until its binder is alive. Returns null on success. */
    fun connect(source: CaptureSource, timeoutMs: Long = 12_000L): String? {
        disconnect()
        mode = source
        val latch = CountDownLatch(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = binder?.takeIf { it.pingBinder() }?.let { IVirtualDisplayControl.Stub.asInterface(it) }
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
            }
        }
        val bound = when (source) {
            CaptureSource.SHIZUKU -> {
                val ready = runCatching {
                    Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
                if (!ready) return "Shizuku is not running or permission is missing"
                shizukuConnection = connection
                runCatching {
                    Shizuku.bindUserService(userServiceArgs(), connection)
                }.fold(onSuccess = { true }, onFailure = { e ->
                    LsfgLog.w(TAG, "Shizuku bind failed", e)
                    false
                })
            }
            CaptureSource.ROOT -> {
                if (com.topjohnwu.superuser.Shell.isAppGrantedRoot() != true) {
                    return "Root access is not granted"
                }
                rootConnection = connection
                // libsu enforces main-thread bind.
                val posted = CountDownLatch(1)
                mainHandler.post {
                    runCatching {
                        RootService.bind(Intent(ctx, RootVirtualDisplayService::class.java), connection)
                    }.onFailure { LsfgLog.w(TAG, "RootService.bind failed", it) }
                    posted.countDown()
                }
                posted.await(3, TimeUnit.SECONDS)
                true
            }
        }
        if (!bound) return "Could not bind ${source.prefValue} helper service"
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS) || service == null || !service!!.asBinder().pingBinder()) {
            disconnect()
            return "${source.prefValue} helper service did not connect"
        }
        LsfgLog.i(TAG, "connected: ${runCatching { service?.describeBackend() }.getOrDefault("?")}")
        return null
    }

    fun isConnected(): Boolean = service?.asBinder()?.isBinderAlive == true

    fun createDisplay(width: Int, height: Int, densityDpi: Int, surface: Surface?, allowedPackage: String): Int {
        val svc = service ?: return -1
        return try {
            svc.createDisplay(width, height, densityDpi, surface, allowedPackage)
        } catch (error: RemoteException) {
            LsfgLog.w(TAG, "createDisplay failed", error)
            service = null
            -1
        } catch (error: Throwable) {
            LsfgLog.w(TAG, "createDisplay threw", error)
            -1
        }
    }

    fun resizeDisplay(width: Int, height: Int, densityDpi: Int, surface: Surface?): Boolean {
        val svc = service ?: return false
        return try {
            svc.resizeDisplay(width, height, densityDpi, surface)
        } catch (error: Throwable) {
            LsfgLog.w(TAG, "resizeDisplay failed", error)
            false
        }
    }

    fun releaseDisplay() {
        runCatching { service?.releaseDisplay() }
    }

    fun launchActivity(component: String, allowedPackage: String): Boolean {
        val svc = service ?: return false
        return try {
            svc.launchActivity(component, allowedPackage)
        } catch (error: Throwable) {
            LsfgLog.w(TAG, "launchActivity failed", error)
            false
        }
    }

    fun submitTouch(action: Int, actionIndex: Int, ids: IntArray, xs: IntArray, ys: IntArray,
                    downTimeMs: Long, eventTimeMs: Long) {
        inputExecutor.execute {
            val svc = service ?: return@execute
            runCatching {
                svc.injectTouch(action, actionIndex, ids, xs, ys, downTimeMs, eventTimeMs)
            }.onFailure { LsfgLog.w(TAG, "injectTouch failed", it) }
        }
    }

    fun submitScroll(x: Int, y: Int, dx: Float, dy: Float) {
        inputExecutor.execute {
            val svc = service ?: return@execute
            runCatching { svc.injectScroll(x, y, dx, dy) }
                .onFailure { LsfgLog.w(TAG, "injectScroll failed", it) }
        }
    }

    fun submitKey(keycode: Int, down: Boolean, metaState: Int = 0, repeat: Int = 0) {
        inputExecutor.execute {
            val svc = service ?: return@execute
            runCatching { svc.injectKeyEvent(keycode, down, metaState, repeat) }
                .onFailure { LsfgLog.w(TAG, "injectKeyEvent failed", it) }
        }
    }

    fun disconnect() {
        inputExecutor.execute { runCatching { service?.releaseDisplay() } }
        runCatching { service?.destroy() }
        val shizuku = shizukuConnection
        shizukuConnection = null
        if (shizuku != null) {
            runCatching { Shizuku.unbindUserService(userServiceArgs(), shizuku, true) }
        }
        val root = rootConnection
        rootConnection = null
        if (root != null) {
            runCatching { RootService.unbind(root) }
        }
        service = null
    }

    fun shutdown() {
        disconnect()
        inputExecutor.shutdownNow()
    }

    companion object {
        private const val TAG = "LsfgVDClient"

        fun requestShizukuPermission(requestCode: Int) {
            if (Shizuku.isPreV11()) throw RemoteException("Shizuku pre-v11 is not supported")
            Shizuku.requestPermission(requestCode)
        }

        fun isShizukuReady(): Boolean = runCatching {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }
}
