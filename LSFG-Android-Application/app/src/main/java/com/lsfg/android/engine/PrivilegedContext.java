package com.lsfg.android.engine;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import java.lang.reflect.Field;

/**
 * System context attributed to the privileged identity the helper service runs as:
 * {@code com.android.shell} (uid 2000) for Shizuku-style helpers, or the plain system
 * context for root helpers.
 */
final class PrivilegedContext extends ContextWrapper {
    private static final String TAG = "LsfgPrivilegedCtx";
    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final int SHELL_UID = 2000;
    private static final int ROOT_UID = 0;
    private static final String ATTRIBUTION_TAG = "lsfg-virtual-display";

    private final String packageName;

    private PrivilegedContext(Context base, String packageName) {
        super(base);
        this.packageName = packageName;
    }

    static Context create(Context fallback) {
        Context system = systemContext();
        if (system == null) return fallback;
        int uid = Process.myUid();
        if (uid == SHELL_UID) {
            try {
                Context shell = system.createPackageContext(SHELL_PACKAGE, Context.CONTEXT_IGNORE_SECURITY);
                return new PrivilegedContext(shell, SHELL_PACKAGE);
            } catch (Throwable ignored) {
                return new PrivilegedContext(system, SHELL_PACKAGE);
            }
        }
        // Root helper: uid 0 already passes platform permission checks. Keep the system
        // context so service attribution matches the process identity.
        if (uid == ROOT_UID) return system;
        Log.w(TAG, "unexpected helper uid=" + uid + ", using service context");
        return fallback != null ? fallback : system;
    }

    private static Context systemContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = null;
            try {
                thread = activityThread.getDeclaredMethod("currentActivityThread").invoke(null);
            } catch (Throwable ignored) {
            }
            if (thread == null) {
                thread = activityThread.getDeclaredMethod("systemMain").invoke(null);
            }
            return (Context) activityThread.getDeclaredMethod("getSystemContext").invoke(thread);
        } catch (Throwable error) {
            Log.w(TAG, "system context unavailable", error);
            return null;
        }
    }

    @Override
    public String getPackageName() {
        return packageName;
    }

    @Override
    public String getOpPackageName() {
        return packageName;
    }

    public String getBasePackageName() {
        return packageName;
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    @Override
    public Context createPackageContext(String pkg, int flags) throws PackageManager.NameNotFoundException {
        if (packageName.equals(pkg)) return this;
        return super.createPackageContext(pkg, flags);
    }

    @Override
    public AttributionSource getAttributionSource() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new AttributionSource.Builder(SHELL_UID)
                    .setPackageName(packageName)
                    .setAttributionTag(ATTRIBUTION_TAG)
                    .build();
        }
        return super.getAttributionSource();
    }

    @Override
    public Object getSystemService(String name) {
        Object service = super.getSystemService(name);
        if (service == null) return null;
        Class<?> cls = service.getClass();
        while (cls != null) {
            try {
                Field contextField = cls.getDeclaredField("mContext");
                contextField.setAccessible(true);
                contextField.set(service, this);
                return service;
            } catch (NoSuchFieldException e) {
                cls = cls.getSuperclass();
            } catch (Throwable error) {
                Log.w(TAG, "getSystemService(" + name + ") context patch failed", error);
                return service;
            }
        }
        return service;
    }
}
