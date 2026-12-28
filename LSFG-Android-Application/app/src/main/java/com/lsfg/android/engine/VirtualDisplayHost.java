package com.lsfg.android.engine;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.Log;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Privileged virtual-display host. Runs inside the Shizuku user service process (shell uid)
 * or the root service process and:
 *  - creates a secondary VirtualDisplay whose content surface is owned by the app process,
 *  - launches the selected activity onto that display,
 *  - injects touch / key events scoped to that display (DD-Remote style display-scoped input),
 *  - tears everything down on release.
 */
public final class VirtualDisplayHost {
    private static final String TAG = "LsfgVDHost";
    private static final String DISPLAY_NAME = "LSFG Virtual Display";
    private static final int INJECT_ASYNC = 0;
    private static final int INJECT_WAIT = 2;
    private static final int INJECT_ATTEMPTS = 3;
    private static final long INJECT_RETRY_MS = 40L;

    // VirtualDisplay flag constants (mirrors the framework hidden bits used by DD-Remote).
    private static final int FLAG_OWN_CONTENT_ONLY = 1 << 3;
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int FLAG_TRUSTED = 1 << 10;
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int FLAG_OWN_FOCUS = 1 << 14;

    private final Context fallbackContext;
    private Context context;
    private DisplayManager displayManager;
    private HandlerThread callbackThread;
    private Handler callbackHandler;
    private VirtualDisplay virtualDisplay;
    private volatile int displayId = -1;
    private volatile int width;
    private volatile int height;
    private volatile int density;
    private volatile String allowedPackage;
    private volatile int allowedUid = -1;
    private volatile String lastError = "";

    private final Object inputLock = new Object();
    private Object inputManager;
    private Method injectWithUid;
    private Method injectPlain;
    private boolean inputInitialized;
    private long lastForegroundLookupAtMs;
    private volatile int lastInputUid = -1;

    public VirtualDisplayHost(Context fallbackContext) {
        this.fallbackContext = fallbackContext;
    }

    private synchronized Context ensureContext() {
        if (context == null) {
            context = PrivilegedContext.create(fallbackContext);
            if (context == null) throw new IllegalStateException("context unavailable");
        }
        return context;
    }

    private synchronized DisplayManager ensureDisplayManager() {
        if (displayManager == null) {
            displayManager = (DisplayManager) ensureContext().getSystemService(Context.DISPLAY_SERVICE);
            if (displayManager == null) throw new IllegalStateException("DisplayManager unavailable");
        }
        return displayManager;
    }

    private synchronized Handler ensureCallbackHandler() {
        if (callbackHandler == null) {
            callbackThread = new HandlerThread("lsfg-vd-callbacks");
            callbackThread.start();
            callbackHandler = new Handler(callbackThread.getLooper());
        }
        return callbackHandler;
    }

    public int createDisplay(int w, int h, int densityDpi, Surface surface, String packageName) {
        synchronized (this) {
            releaseDisplayLocked();
            width = w;
            height = h;
            density = densityDpi;
            allowedPackage = packageName;
            allowedUid = resolvePackageUid(packageName);
            lastError = "";
            try {
                DisplayManager dm = ensureDisplayManager();
                Handler handler = ensureCallbackHandler();
                VirtualDisplay.Callback callback = new VirtualDisplay.Callback() {
                    @Override public void onPaused() { Log.i(TAG, "VirtualDisplay paused"); }
                    @Override public void onResumed() { Log.i(TAG, "VirtualDisplay resumed"); }
                    @Override public void onStopped() { Log.i(TAG, "VirtualDisplay stopped"); }
                };
                VirtualDisplay created = null;
                try {
                    created = dm.createVirtualDisplay(DISPLAY_NAME, w, h, densityDpi, surface,
                            virtualDisplayFlags(), callback, handler);
                } catch (Throwable error) {
                    Log.w(TAG, "createVirtualDisplay with full flags failed, retrying basic flags", error);
                }
                if (created == null) {
                    int basic = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                            | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH | FLAG_DESTROY_CONTENT_ON_REMOVAL;
                    created = dm.createVirtualDisplay(DISPLAY_NAME, w, h, densityDpi, surface,
                            basic, callback, handler);
                }
                if (created == null || created.getDisplay() == null) {
                    lastError = "createVirtualDisplay returned null";
                    return -1;
                }
                virtualDisplay = created;
                displayId = created.getDisplay().getDisplayId();
                Log.i(TAG, "created display id=" + displayId + " " + w + "x" + h + " dpi=" + densityDpi
                        + " pkg=" + packageName + " uid=" + Process.myUid());
                return displayId;
            } catch (Throwable error) {
                lastError = safeMessage(error);
                Log.e(TAG, "createDisplay failed", error);
                releaseDisplayLocked();
                return -1;
            }
        }
    }

    private static int virtualDisplayFlags() {
        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH | FLAG_DESTROY_CONTENT_ON_REMOVAL
                | FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) flags |= FLAG_OWN_FOCUS;
        return flags;
    }

    public synchronized boolean resizeDisplay(int w, int h, int densityDpi, Surface surface) {
        VirtualDisplay current = virtualDisplay;
        if (current == null || displayId <= Display.DEFAULT_DISPLAY) return false;
        try {
            // Resize first, then swap the consumer surface so producers see matching geometry.
            current.resize(w, h, densityDpi);
            if (surface != null && surface.isValid()) current.setSurface(surface);
            width = w;
            height = h;
            density = densityDpi;
            Log.i(TAG, "resized display id=" + displayId + " to " + w + "x" + h + " dpi=" + densityDpi);
            return true;
        } catch (Throwable error) {
            lastError = safeMessage(error);
            Log.w(TAG, "resizeDisplay failed", error);
            return false;
        }
    }

    public synchronized boolean setSurface(Surface surface) {
        VirtualDisplay current = virtualDisplay;
        if (current == null) return false;
        try {
            current.setSurface(surface);
            return true;
        } catch (Throwable error) {
            lastError = safeMessage(error);
            Log.w(TAG, "setSurface failed", error);
            return false;
        }
    }

    public synchronized void releaseDisplay() {
        releaseDisplayLocked();
    }

    private void releaseDisplayLocked() {
        VirtualDisplay current = virtualDisplay;
        virtualDisplay = null;
        displayId = -1;
        lastInputUid = -1;
        lastForegroundLookupAtMs = 0L;
        if (current != null) {
            try { current.setSurface(null); } catch (Throwable ignored) {}
            try { current.release(); } catch (Throwable ignored) {}
            Log.i(TAG, "released display");
        }
    }

    public void destroy() {
        synchronized (this) {
            releaseDisplayLocked();
            if (callbackThread != null) {
                callbackThread.quitSafely();
                callbackThread = null;
                callbackHandler = null;
            }
            displayManager = null;
            context = null;
        }
        synchronized (inputLock) {
            inputManager = null;
            injectWithUid = null;
            injectPlain = null;
            inputInitialized = false;
        }
    }

    public String getLastError() {
        return lastError;
    }

    public int getDisplayId() {
        return displayId;
    }

    public String describeBackend() {
        String identity;
        int uid = Process.myUid();
        if (uid == 2000) identity = "shell";
        else if (uid == 0) identity = "root";
        else identity = "uid=" + uid;
        return "uid=" + uid + " (" + identity + ") sdk=" + Build.VERSION.SDK_INT;
    }

    // ---------------------------------------------------------------------------------------
    // Activity launch
    // ---------------------------------------------------------------------------------------

    public boolean launchActivity(String componentString, String packageName) {
        int id = displayId;
        if (id <= Display.DEFAULT_DISPLAY) {
            lastError = "virtual display unavailable";
            return false;
        }
        ComponentName component = ComponentName.unflattenFromString(componentString);
        if (component == null) {
            lastError = "invalid component";
            return false;
        }
        if (packageName != null && !packageName.equals(component.getPackageName())) {
            lastError = "package mismatch";
            return false;
        }
        try {
            ProcessBuilder command = new ProcessBuilder("/system/bin/am", "start",
                    "--user", String.valueOf(currentUserId()),
                    "--display", String.valueOf(id),
                    "-n", component.flattenToString(),
                    "-a", Intent.ACTION_MAIN,
                    "-c", Intent.CATEGORY_LAUNCHER,
                    "-f", String.valueOf(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
            command.redirectErrorStream(true);
            java.lang.Process process = command.start();
            if (!process.waitFor(8, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                lastError = "activity launch timed out";
                return false;
            }
            String output;
            try (InputStream input = process.getInputStream()) {
                output = new String(input.readNBytes(8192), StandardCharsets.UTF_8);
            }
            if (process.exitValue() != 0 || output.contains("Error:")) {
                Log.w(TAG, "am start failed: " + output.trim());
                lastError = "Android could not start the selected activity";
                return false;
            }
            Log.i(TAG, "launched " + component.flattenToShortString() + " on display " + id);
            return true;
        } catch (Throwable error) {
            lastError = safeMessage(error);
            Log.w(TAG, "launchActivity failed", error);
            return false;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Input injection
    // ---------------------------------------------------------------------------------------

    public boolean injectTouch(int action, int actionIndex, int[] ids, int[] xs, int[] ys,
                               long downTimeMs, long eventTimeMs) {
        int id = displayId;
        if (id <= Display.DEFAULT_DISPLAY || ids == null || xs == null || ys == null) return false;
        int count = ids.length;
        if (count < 1 || xs.length != count || ys.length != count) return false;
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_MOVE
                && action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL
                && action != MotionEvent.ACTION_POINTER_DOWN && action != MotionEvent.ACTION_POINTER_UP) {
            return false;
        }
        if ((action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP)
                && (actionIndex < 0 || actionIndex >= count)) return false;

        long now = SystemClock.uptimeMillis();
        long downTime = downTimeMs > 0 ? Math.min(downTimeMs, now) : now;
        long eventTime = eventTimeMs > 0 ? Math.min(eventTimeMs, now) : now;
        if (eventTime < downTime) eventTime = downTime;
        int encoded = action;
        if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
            encoded = action | (actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        }
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        float pressure = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) ? 0f : 0.72f;
        for (int i = 0; i < count; i++) {
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = ids[i];
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = xs[i];
            coords[i].y = ys[i];
            coords[i].pressure = pressure;
            coords[i].size = 0.05f;
        }
        MotionEvent event = MotionEvent.obtain(downTime, eventTime, encoded, count, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            synchronized (inputLock) {
                setDisplayId(event, id);
                int mode = action == MotionEvent.ACTION_MOVE ? INJECT_ASYNC : INJECT_WAIT;
                return injectWithRetryLocked(event, mode);
            }
        } catch (Throwable error) {
            lastError = safeMessage(error);
            return false;
        } finally {
            event.recycle();
        }
    }

    public boolean injectKeyEvent(int keycode, boolean down, int metaState, int repeat) {
        int id = displayId;
        if (id <= Display.DEFAULT_DISPLAY) return false;
        long now = SystemClock.uptimeMillis();
        KeyEvent event = new KeyEvent(now, now, down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP,
                keycode, Math.max(0, repeat), metaState);
        event.setSource(InputDevice.SOURCE_KEYBOARD);
        try {
            synchronized (inputLock) {
                setDisplayId(event, id);
                return injectWithRetryLocked(event, INJECT_WAIT);
            }
        } catch (Throwable error) {
            lastError = safeMessage(error);
            return false;
        }
    }

    public boolean injectTap(int x, int y) {
        int id = displayId;
        if (id <= Display.DEFAULT_DISPLAY) return false;
        long now = SystemClock.uptimeMillis();
        boolean ok = injectTouch(MotionEvent.ACTION_DOWN, 0, new int[]{0}, new int[]{x}, new int[]{y}, now, now);
        if (!ok) return false;
        try { Thread.sleep(60); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        long up = SystemClock.uptimeMillis();
        return injectTouch(MotionEvent.ACTION_UP, 0, new int[]{0}, new int[]{x}, new int[]{y}, now, up);
    }

    public boolean injectSwipe(int x1, int y1, int x2, int y2, int durationMs) {
        int id = displayId;
        if (id <= Display.DEFAULT_DISPLAY) return false;
        int duration = Math.max(60, Math.min(durationMs, 3000));
        long down = SystemClock.uptimeMillis();
        if (!injectTouch(MotionEvent.ACTION_DOWN, 0, new int[]{0}, new int[]{x1}, new int[]{y1}, down, down)) {
            return false;
        }
        int steps = Math.max(4, Math.min(18, duration / 30));
        for (int i = 1; i < steps; i++) {
            float t = i / (float) steps;
            long eventTime = down + Math.round(duration * t);
            long wait = eventTime - SystemClock.uptimeMillis();
            if (wait > 0) {
                try { Thread.sleep(wait); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }
            int x = Math.round(x1 + (x2 - x1) * t);
            int y = Math.round(y1 + (y2 - y1) * t);
            injectTouch(MotionEvent.ACTION_MOVE, 0, new int[]{0}, new int[]{x}, new int[]{y}, down,
                    Math.max(eventTime, SystemClock.uptimeMillis()));
        }
        long upTime = down + duration;
        long wait = upTime - SystemClock.uptimeMillis();
        if (wait > 0) {
            try { Thread.sleep(wait); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        return injectTouch(MotionEvent.ACTION_UP, 0, new int[]{0}, new int[]{x2}, new int[]{y2}, down,
                Math.max(upTime, SystemClock.uptimeMillis()));
    }

    public boolean injectScroll(int x, int y, float dx, float dy) {
        int id = displayId;
        if (id <= Display.DEFAULT_DISPLAY) return false;
        if (dx == 0f && dy == 0f) return true;
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
        props.id = 0;
        props.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.setAxisValue(MotionEvent.AXIS_HSCROLL, dx);
        coords.setAxisValue(MotionEvent.AXIS_VSCROLL, dy);
        MotionEvent event = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1,
                new MotionEvent.PointerProperties[]{props}, new MotionEvent.PointerCoords[]{coords},
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        try {
            synchronized (inputLock) {
                setDisplayId(event, id);
                return injectWithRetryLocked(event, INJECT_ASYNC);
            }
        } catch (Throwable error) {
            lastError = safeMessage(error);
            return false;
        } finally {
            event.recycle();
        }
    }

    private void resolveInputManagerLocked() throws Exception {
        if (inputInitialized) return;
        Class<?> cls = Class.forName(Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                ? "android.hardware.input.InputManagerGlobal"
                : "android.hardware.input.InputManager");
        Object manager = cls.getDeclaredMethod("getInstance").invoke(null);
        if (manager == null) throw new IllegalStateException("InputManager unavailable");
        Method withUid = null;
        try {
            withUid = cls.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class, int.class);
            withUid.setAccessible(true);
        } catch (NoSuchMethodException ignored) {
        }
        Method plain = cls.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
        plain.setAccessible(true);
        inputManager = manager;
        injectWithUid = withUid;
        injectPlain = plain;
        inputInitialized = true;
        Log.i(TAG, "input injector ready uid=" + Process.myUid()
                + " withUid=" + (withUid != null));
    }

    private boolean injectWithRetryLocked(InputEvent event, int mode) throws Exception {
        resolveInputManagerLocked();
        int targetUid = resolveInputUid();
        Exception last = null;
        for (int i = 0; i < INJECT_ATTEMPTS; i++) {
            try {
                Object result;
                if (injectWithUid != null && targetUid >= 0) {
                    result = injectWithUid.invoke(inputManager, event, mode, targetUid);
                } else {
                    result = injectPlain.invoke(inputManager, event, mode);
                }
                if (!(result instanceof Boolean) || (Boolean) result) return true;
                last = new IllegalStateException("injectInputEvent returned false");
            } catch (InvocationTargetException failure) {
                Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
                if (cause instanceof SecurityException) {
                    lastError = "INPUT_INJECTION_DENIED: " + safeMessage(cause);
                    throw (SecurityException) cause;
                }
                last = failure;
            }
            if (i + 1 < INJECT_ATTEMPTS) SystemClock.sleep(INJECT_RETRY_MS);
        }
        if (last != null) throw last;
        return false;
    }

    // The helper runs as shell/root; hidden-API restrictions for apps do not apply there.
    @android.annotation.SuppressLint("BlockedPrivateApi")
    private void setDisplayId(InputEvent event, int targetDisplayId) throws Exception {
        Method method = InputEvent.class.getDeclaredMethod("setDisplayId", int.class);
        method.setAccessible(true);
        method.invoke(event, targetDisplayId);
    }

    /** UID the injected event is scoped to: the current foreground app on the virtual display. */
    private int resolveInputUid() {
        long now = SystemClock.uptimeMillis();
        int fallback = allowedUid;
        if (now - lastForegroundLookupAtMs < 120L && lastInputUid >= 0) return lastInputUid;
        lastForegroundLookupAtMs = now;
        int id = displayId;
        if (id <= Display.DEFAULT_DISPLAY) return fallback;
        try {
            Context ctx = ensureContext();
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return fallback;
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(128);
            if (tasks != null) {
                for (ActivityManager.RunningTaskInfo task : tasks) {
                    if (!task.isRunning) continue;
                    int taskDisplay = intField(task, "displayId", -1);
                    if (taskDisplay != id) continue;
                    ComponentName top = task.topActivity;
                    if (top == null) continue;
                    String pkg = top.getPackageName();
                    if (pkg.equals(allowedPackage) || isSystemDialogPackage(pkg)) {
                        int uid = resolvePackageUid(pkg);
                        if (uid >= 0) {
                            lastInputUid = uid;
                            return uid;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (fallback >= 0) lastInputUid = fallback;
        return fallback;
    }

    private boolean isSystemDialogPackage(String pkg) {
        if (pkg == null) return false;
        if ("com.android.permissioncontroller".equals(pkg) || "com.google.android.permissioncontroller".equals(pkg)) {
            return true;
        }
        try {
            Context ctx = ensureContext();
            Object pkgName = ctx.getPackageManager().getClass()
                    .getMethod("getPermissionControllerPackageName").invoke(ctx.getPackageManager());
            return pkgName instanceof String && pkg.equals(pkgName);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int intField(Object target, String name, int fallback) {
        try {
            Field field = target.getClass().getField(name);
            field.setAccessible(true);
            return field.getInt(target);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int currentUserId() {
        try {
            Object handle = Process.class.getMethod("myUserHandle").invoke(null);
            if (handle != null) {
                Object id = UserHandle.class.getMethod("getIdentifier").invoke(handle);
                if (id instanceof Integer) return (Integer) id;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private int resolvePackageUid(String pkg) {
        if (pkg == null) return -1;
        try {
            Context ctx = ensureContext();
            return ctx.getPackageManager().getPackageUid(pkg, 0);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.getClass().getSimpleName() : message;
    }
}
