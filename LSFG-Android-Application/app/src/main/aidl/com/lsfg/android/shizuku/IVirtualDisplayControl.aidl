package com.lsfg.android.shizuku;

import android.view.Surface;

/**
 * Runs in a privileged helper process (Shizuku user service or root service, uid 2000/0).
 * Creates and owns the virtual display that the target app runs on, launches the target
 * activity onto that display, and injects input events scoped to that display.
 */
interface IVirtualDisplayControl {
    int createDisplay(int width, int height, int densityDpi, in Surface surface, String allowedPackage) = 1;
    boolean resizeDisplay(int width, int height, int densityDpi, in Surface surface) = 2;
    void releaseDisplay() = 3;
    boolean launchActivity(String component, String allowedPackage) = 4;
    boolean injectTouch(int action, int actionIndex, in int[] ids, in int[] xs, in int[] ys, long downTimeMs, long eventTimeMs) = 5;
    boolean injectKeyEvent(int keycode, boolean down, int metaState, int repeat) = 6;
    boolean injectTap(int x, int y) = 7;
    boolean injectSwipe(int x1, int y1, int x2, int y2, int durationMs) = 8;
    boolean injectScroll(int x, int y, float dx, float dy) = 9;
    String describeBackend() = 10;
    void destroy() = 16777114;
}
