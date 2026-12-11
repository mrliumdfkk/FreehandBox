package com.msr.freehandbox;

import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.text.TextUtils;

/**
 * Read-only state checks for the three Android privileges FreehandBox surfaces
 * on the privilege status page. No method here grants, escalates, or bypasses
 * any Android authorization.
 *
 * <p><b>Root</b>: only checks after explicit user tap. A successful proot
 * --root inside the Alpine guest is NOT Android root and is never treated as
 * such here. Root means a real su binary executed with uid=0 on the host.
 *
 * <p><b>Shizuku</b>: without bundling the Shizuku API jar, we can only detect
 * whether the Shizuku Manager package is installed. We never display
 * "authorized" for Shizuku unless a real API call confirms it.
 *
 * <p><b>Accessibility</b>: reads the system's ENABLED_ACCESSIBILITY_SERVICES
 * setting to see whether our own declared service is switched on.
 */
public final class PrivilegeStatus {
    private PrivilegeStatus() {}

    /**
     * The Shizuku app's real package name. This is the package that actually
     * hosts the Shizuku server (confirmed on-device: `moe.shizuku.privileged.api`,
     * not the older "moe.shizuku.manager"). Detecting it lets the status page
     * distinguish "not installed" from "installed but we cannot confirm
     * authorization without the Shizuku API". Public so PrivilegeActivity can
     * launch this package directly.
     */
    public static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";

    /**
     * Detailed result of a blocking root probe, run on a background thread.
     * Captures everything the status page shows: whether we got uid=0, the
     * path to the su binary that answered, and the first line of `id` output
     * (which includes the SELinux context like u:r:ksu:s0). Null fields mean
     * the probe never reached that stage; booleans are definitive.
     */
    public static final class RootProbe {
        public boolean obtained = false;
        public String suPath = null;
        public String idLine = null;
        public int exitCode = -1;
    }

    /**
     * Blocking root probe. Runs `which su` first to record the path, then
     * `su -c id` to confirm uid=0. Must be called on a background thread; a su
     * authorization dialog held open by the user is fine because we run there
     * and the caller posts back to the UI on completion.
     */
    public static RootProbe probeRootBlocking() {
        RootProbe r = new RootProbe();
        // Record which su answered, so the page can show its path.
        try {
            Process w = Runtime.getRuntime().exec(new String[]{"which", "su"});
            java.io.InputStream is = w.getInputStream();
            byte[] buf = new byte[256];
            int n;
            StringBuilder sb = new StringBuilder();
            while ((n = is.read(buf)) > 0) sb.append(new String(buf, 0, n));
            w.waitFor();
            String path = sb.toString().trim();
            if (!path.isEmpty()) r.suPath = path;
        } catch (Exception e) { /* su not found; obtained stays false */ }

        // Now actually try to run id as root.
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "id"});
            java.io.InputStream is = p.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[256];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            r.exitCode = p.waitFor();
            r.idLine = bos.toString("UTF-8").trim();
            // uid=0 in the output is the real test; exit code alone isn't enough.
            r.obtained = r.exitCode == 0 && r.idLine.contains("uid=0");
        } catch (Exception e) {
            r.obtained = false;
        }
        return r;
    }

    /**
     * Convenience boolean form of probeRootBlocking for callers that only care
     * whether root is available (not the details).
     */
    public static boolean checkRootBlocking() {
        return probeRootBlocking().obtained;
    }

    /**
     * Run an arbitrary shell command through su (if root is available) and
     * capture its stdout, stderr, and exit code. This is the "command test"
     * area of the status page. Runs on the caller's thread (must be background).
     *
     * <p><b>Security</b>: the command comes from the user typing it on the
     * status page -- it is never constructed from chat text or any other input.
     * We deliberately do NOT wire this into the Freehand agent; it is a manual,
     * user-driven diagnostic only. Output is shown on screen and never persisted.
     */
    public static final class CmdResult {
        public int exitCode = -1;
        public String stdout = "";
        public String stderr = "";
        public boolean ran = false;   // did a process actually launch?
        public String error = null;   // if launch itself failed (no su, etc.)
    }

    /** Runs `su -c <command>` and captures stdout/stderr/exit. Background thread only. */
    public static CmdResult runRootCommand(String command) {
        CmdResult r = new CmdResult();
        if (command == null || command.trim().isEmpty()) {
            r.error = "empty";
            return r;
        }
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", command});
            r.stdout = readStream(p.getInputStream());
            r.stderr = readStream(p.getErrorStream());
            r.exitCode = p.waitFor();
            r.ran = true;
        } catch (Exception e) {
            r.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
        return r;
    }

    /** Reads an InputStream fully into a String. Shared with ShizukuManager. */
    public static String readStream(java.io.InputStream is) {
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Non-blocking Shizuku status. Returns one of:
     *   "not_installed" – Shizuku Manager package is not on the device;
     *   "not_running"   – package present but we cannot confirm runtime
     *                      authorization without the Shizuku API jar.
     * We never return "authorized" from this build, because that claim cannot
     * be substantiated without a real binder call.
     */
    public static String checkShizuku(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo(SHIZUKU_PKG, 0);
            return "not_running";
        } catch (PackageManager.NameNotFoundException e) {
            return "not_installed";
        } catch (Exception e) {
            return "not_installed";
        }
    }

    /**
     * Returns true only if FreehandAccessibilityService is listed in the
     * system's currently-enabled accessibility services. Merely declaring the
     * service in the manifest does NOT make this return true; the user must
     * have explicitly switched it on in system settings.
     */
    public static boolean checkAccessibility(Context ctx) {
        String enabled = Settings.Secure.getString(
                ctx.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        // The setting is a colon-separated list of flattened ComponentNames. The
        // system may store either the short form (pkg/.Class) or the full form
        // (pkg/pkg.Class), and OEMs sometimes normalize one to the other, so a
        // plain substring match is unreliable. Parse each entry and compare the
        // package and class explicitly. The class may also be written with a
        // leading dot; ComponentName.unflattenFromString expands that.
        String pkg = ctx.getPackageName();
        String cls = FreehandAccessibilityService.class.getName();
        for (String entry : enabled.split(":")) {
            if (TextUtils.isEmpty(entry)) continue;
            android.content.ComponentName cn =
                    android.content.ComponentName.unflattenFromString(entry);
            if (cn != null
                    && pkg.equals(cn.getPackageName())
                    && cls.equals(cn.getClassName())) {
                return true;
            }
            // Fallback for entries the platform left unparsed: compare the
            // normalized "pkg/class" forms directly.
            String normalized = entry.replace("/.", "/" + pkg + ".");
            if (normalized.equals(pkg + "/" + cls)) return true;
        }
        return false;
    }
}
