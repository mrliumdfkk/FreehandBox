package com.msr.freehandbox;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;

import rikka.shizuku.Shizuku;

/**
 * Thin wrapper over the Shizuku client API. It does one job: let FreehandBox
 * appear in Shizuku's authorization list, request the user's permission, and
 * (once granted) run a command through Shizuku's shell so devices without root
 * can still get privileged execution.
 *
 * <p>All of the privileged work goes through Shizuku, which the user installed
 * and runs; FreehandBox never bypasses it. We never run anything the user did
 * not type on the privilege page -- this is not wired into the chat agent.
 *
 * <p>Lifecycle: a process-wide singleton. Binder / permission listeners are
 * registered once from {@link #init(Context)} (called from MainActivity), and
 * stay registered so state survives Activity recreation. Every listener is a
 * named static class (this build's D8 crashes desugaring anonymous classes).
 */
public final class ShizukuManager {

    /** Status values the UI renders. */
    public static final int NOT_INSTALLED = 0;   // Shizuku app not on the device
    public static final int NOT_RUNNING = 1;     // installed, binder not received
    public static final int NOT_AUTHORIZED = 2;  // binder up, permission not granted
    public static final int AUTHORIZED = 3;      // binder up, permission granted
    public static final int UNAVAILABLE = 4;     // API call failed unexpectedly

    private static ShizukuManager instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private Context appContext;
    private boolean listenersReady = false;

    /** Last-known status, updated by the listeners so onResume can read it back. */
    private volatile int lastStatus = NOT_RUNNING;

    private ShizukuManager() {}

    public static synchronized ShizukuManager get() {
        if (instance == null) instance = new ShizukuManager();
        return instance;
    }

    /** Register the Shizuku listeners once. Safe to call repeatedly. */
    public synchronized void init(Context ctx) {
        if (listenersReady) return;
        appContext = ctx.getApplicationContext();
        try {
            Shizuku.addBinderReceivedListenerSticky(new BinderListener(this));
            Shizuku.addBinderDeadListener(new DeadListener(this));
            Shizuku.addRequestPermissionResultListener(new PermissionListener(this));
            listenersReady = true;
        } catch (Throwable t) {
            // Shizuku API entirely absent at runtime: treat as not installed.
            lastStatus = NOT_INSTALLED;
        }
    }

    /** Current status, recomputed from the live binder + permission. */
    public int status() {
        if (!isPackageInstalled()) return NOT_INSTALLED;
        try {
            if (!Shizuku.pingBinder()) return NOT_RUNNING;
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                lastStatus = AUTHORIZED;
                return AUTHORIZED;
            }
            lastStatus = NOT_AUTHORIZED;
            return NOT_AUTHORIZED;
        } catch (Throwable t) {
            return lastStatus = UNAVAILABLE;
        }
    }

    private boolean isPackageInstalled() {
        if (appContext == null) return false;
        try {
            appContext.getPackageManager().getPackageInfo(PrivilegeStatus.SHIZUKU_PKG, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Ask Shizuku to show its authorization dialog. Only valid when the binder
     * is up; if Shizuku isn't running we return false and the caller guides the
     * user to start Shizuku instead.
     */
    public boolean requestPermission(int requestCode) {
        try {
            if (!Shizuku.pingBinder()) return false;
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true;
            Shizuku.requestPermission(requestCode);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Shizuku server version string, or null if unavailable. */
    public String version() {
        try {
            if (!Shizuku.pingBinder()) return null;
            return Shizuku.getVersion() + "." + Shizuku.getServerPatchVersion();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Run one command through Shizuku's shell. Returns null if Shizuku is not
     * authorized/unavailable (caller then falls back to su or reports the need
     * to authorize). Blocking: call on a background thread.
     *
     * <p>Uses reflection on Shizuku.newProcess, which is private in the API jar
     * but is our own bundled class (not an android.* framework class), so the
     * platform's hidden-API restrictions do not apply and D8 does not shrink it.
     */
    public PrivilegeStatus.CmdResult exec(String command) {
        PrivilegeStatus.CmdResult r = new PrivilegeStatus.CmdResult();
        try {
            if (!Shizuku.pingBinder()
                    || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                r.error = "not_authorized";
                return r;
            }
            java.lang.reflect.Method m = Shizuku.class.getDeclaredMethod(
                    "newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            String[] cmd = new String[]{"sh", "-c", command};
            Process p = (Process) m.invoke(null, cmd, null, null);
            if (p == null) { r.error = "newProcess_null"; return r; }
            r.stdout = PrivilegeStatus.readStream(p.getInputStream());
            r.stderr = PrivilegeStatus.readStream(p.getErrorStream());
            r.exitCode = p.waitFor();
            r.ran = true;
            return r;
        } catch (Throwable t) {
            r.error = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
            return r;
        }
    }

    /** True if Shizuku can currently execute commands for us. */
    public boolean canExec() {
        try {
            return Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---- listeners (named static: D8-safe) --------------------------------------------------------------------------

    private static final class BinderListener implements Shizuku.OnBinderReceivedListener {
        private final ShizukuManager mgr;
        BinderListener(ShizukuManager mgr) { this.mgr = mgr; }
        @Override public void onBinderReceived() {
            // Recomputed lazily by status(); just refresh the cached value.
            mgr.lastStatus = mgr.status();
        }
    }

    private static final class DeadListener implements Shizuku.OnBinderDeadListener {
        private final ShizukuManager mgr;
        DeadListener(ShizukuManager mgr) { this.mgr = mgr; }
        @Override public void onBinderDead() {
            mgr.lastStatus = NOT_RUNNING;
        }
    }

    private static final class PermissionListener implements Shizuku.OnRequestPermissionResultListener {
        private final ShizukuManager mgr;
        PermissionListener(ShizukuManager mgr) { this.mgr = mgr; }
        @Override public void onRequestPermissionResult(int requestCode, int grantResult) {
            mgr.lastStatus = (grantResult == PackageManager.PERMISSION_GRANTED)
                    ? AUTHORIZED : NOT_AUTHORIZED;
        }
    }
}
