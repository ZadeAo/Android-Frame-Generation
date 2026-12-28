package com.lsfg.android.session;

import android.view.Surface;

/**
 * JNI bridge to libfrayxelvideo.so (Frayxel realtime Vulkan frame generation).
 * Kept as a Java class with static native methods so the JNI symbol names stay stable
 * under R8; keep rules in proguard-rules.pro preserve this class.
 */
public final class FrayxelNative {
    static {
        System.loadLibrary("frayxelvideo");
    }

    private FrayxelNative() {}

    /** True when Vulkan + Frayxel requirements are available on this device. */
    public static native boolean nativeProbe();

    public static native long nativeCreate();

    public static native void nativeDestroy(long handle);

    /**
     * Configures the pipeline to present to [outputSurface] at [width]x[height] frame size.
     * Returns the input Surface the virtual display should render into, or null on failure.
     */
    public static native Surface nativeConfigure(
            long handle, Surface outputSurface, int width, int height, Runnable failureCallback);

    public static native void nativeReleaseSurface(long handle);

    /** Live settings: multiplier 2..6, mode 0 standard / 1 balanced / 2 performance. */
    public static native void nativeSetConfig(
            boolean enabled, int multiplier, int mode, float refreshHz);
}
