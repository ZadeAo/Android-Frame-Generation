package com.lsfg.android.prefs

import android.content.Context
import android.util.DisplayMetrics
import android.view.WindowManager

data class VirtualDisplaySize(val width: Int, val height: Int, val densityDpi: Int) {
    val aspectRatio: Float get() = width.toFloat() / height.toFloat()
}

/**
 * Resolves the configured virtual display resolution into concrete pixels + density.
 * Fixed presets are exact (2560x1440 / 1920x1080 / 1280x720). Screen-relative presets
 * scale the physical display's current real metrics. Custom sizes are clamped and
 * rounded to even dimensions (VirtualDisplay / H.264 require even width/height).
 */
object VirtualDisplaySizes {
    private const val MAX_PIXELS = 4_700_000L
    private const val MIN_SIDE = LsfgPreferences.MIN_DISPLAY_SIDE
    private const val MAX_SIDE = LsfgPreferences.MAX_DISPLAY_SIDE

    fun physicalSize(ctx: Context): Triple<Int, Int, Int> {
        return try {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            val w = if (metrics.widthPixels > 0) metrics.widthPixels else 1080
            val h = if (metrics.heightPixels > 0) metrics.heightPixels else 1920
            val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else 320
            Triple(w, h, dpi)
        } catch (_: Throwable) {
            Triple(1080, 1920, 320)
        }
    }

    fun resolve(ctx: Context, cfg: LsfgConfig): VirtualDisplaySize {
        val (physW, physH, physDpi) = physicalSize(ctx)
        return when (cfg.virtualDisplayResolution) {
            VirtualDisplayResolution.R2560X1440 -> fixed(2560, 1440)
            VirtualDisplayResolution.R1920X1080 -> fixed(1920, 1080)
            VirtualDisplayResolution.R1280X720 -> fixed(1280, 720)
            VirtualDisplayResolution.SCREEN_100 -> scaled(physW, physH, physDpi, 100)
            VirtualDisplayResolution.SCREEN_75 -> scaled(physW, physH, physDpi, 75)
            VirtualDisplayResolution.SCREEN_50 -> scaled(physW, physH, physDpi, 50)
            VirtualDisplayResolution.SCREEN_25 -> scaled(physW, physH, physDpi, 25)
            VirtualDisplayResolution.CUSTOM -> {
                val (w, h) = sanitize(cfg.customDisplayWidth, cfg.customDisplayHeight)
                VirtualDisplaySize(w, h, densityForShortSide(w, h))
            }
        }
    }

    fun label(resolution: VirtualDisplayResolution): String = when (resolution) {
        VirtualDisplayResolution.R2560X1440 -> "2560×1440"
        VirtualDisplayResolution.R1920X1080 -> "1920×1080"
        VirtualDisplayResolution.R1280X720 -> "1280×720"
        VirtualDisplayResolution.SCREEN_100 -> "Screen 100%"
        VirtualDisplayResolution.SCREEN_75 -> "Screen 75%"
        VirtualDisplayResolution.SCREEN_50 -> "Screen 50%"
        VirtualDisplayResolution.SCREEN_25 -> "Screen 25%"
        VirtualDisplayResolution.CUSTOM -> "Custom"
    }

    /** Validates custom width/height: even, within side limits and the total pixel cap. */
    fun sanitize(width: Int, height: Int): Pair<Int, Int> {
        var w = width.coerceIn(MIN_SIDE, MAX_SIDE) and 1.inv()
        var h = height.coerceIn(MIN_SIDE, MAX_SIDE) and 1.inv()
        if (w < MIN_SIDE) w = MIN_SIDE
        if (h < MIN_SIDE) h = MIN_SIDE
        if (w.toLong() * h > MAX_PIXELS) {
            val scale = kotlin.math.sqrt(MAX_PIXELS.toDouble() / (w.toLong() * h.toDouble()))
            w = ((w * scale).toInt() and 1.inv()).coerceAtLeast(MIN_SIDE)
            h = ((h * scale).toInt() and 1.inv()).coerceAtLeast(MIN_SIDE)
        }
        return w to h
    }

    private fun fixed(width: Int, height: Int): VirtualDisplaySize =
        VirtualDisplaySize(width, height, densityForShortSide(width, height))

    private fun scaled(physW: Int, physH: Int, physDpi: Int, percent: Int): VirtualDisplaySize {
        var w = physW * percent / 100.0
        var h = physH * percent / 100.0
        if (w < MIN_SIDE || h < MIN_SIDE) {
            // Keep the physical aspect ratio when a small percentage would fall below the minimum side.
            val boost = maxOf(MIN_SIDE / w, MIN_SIDE / h)
            w *= boost
            h *= boost
        }
        val (safeW, safeH) = sanitize(w.toInt() and 1.inv(), h.toInt() and 1.inv())
        val dpi = (physDpi * percent / 100.0).toInt().coerceIn(120, 640)
        return VirtualDisplaySize(safeW, safeH, dpi)
    }

    /** 320 dpi at 720 short side, scaled with the short side like DD-Remote's densityFor. */
    private fun densityForShortSide(w: Int, h: Int): Int {
        val short = minOf(w, h)
        return (320.0 * short / 720.0).toInt().coerceIn(120, 640)
    }
}
