package com.msr.freehandbox;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Privilege status page, modeled on the reference Root/Shizuku permission
 * screens. It shows the live state of the three optional Android privileges
 * (Root, Shizuku, accessibility), lets the user refresh everything with one
 * wide button, and -- for Root -- runs a real command-test area plus preset
 * quick actions so the user can verify root actually works, not just read a
 * label.
 *
 * <p>Nothing here grants, escalates, or bypasses any authorization. Root is
 * probed only after an explicit user tap (refresh / quick action / command
 * run), each executing a short su command; Shizuku is opened, not authorized
 * from here (this build has no Shizuku API on the classpath, so we only show
 * package status); accessibility is switched on by the user in Android's own
 * settings and we merely read the state back.
 *
 * <p>Priority is spelled out in the about-card: Root &gt; Shizuku &gt; proot.
 * proot's uid=0 inside the Alpine guest is user-space simulation and is never
 * shown as real root.
 *
 * <p>Plain android.app.Activity, no androidx. Every inner class is a named
 * static class (this build's D8 crashes desugaring anonymous inner classes).
 */
public class PrivilegeActivity extends Activity {

    /** Request code for Shizuku's permission dialog. */
    private static final int SHIZUKU_PERMISSION_REQUEST = 4001;
    /** Request code for the legacy WRITE_EXTERNAL_STORAGE grant (Android 10-). */
    private static final int ALLFILES_LEGACY_REQUEST = 4002;

    private final Handler handler = new Handler(Looper.getMainLooper());

    /** True once a root probe has succeeded; used to pick the command backend. */
    private volatile boolean rootObtained = false;

    // Status card views
    private TextView rootStatus;
    private TextView rootSuPath;
    private TextView rootUidLine;
    private TextView shizukuStatus;
    private TextView accessibilityStatus;
    private View accessibilityCard;
    /** All-files-access card */
    private TextView allfilesStatus;
    private View allfilesCard;
    private Button allfilesOpenBtn;

    // Command test views
    private EditText cmdInput;
    private Button btnCmdRun;
    private LinearLayout cmdResultBox;
    private TextView cmdResultExit;
    private TextView cmdResultOut;

    // Quick action buttons (each runs a preset diagnostic through su)
    private Button btnQuickId;
    private Button btnQuickWhoami;
    private Button btnQuickMounts;
    private Button btnQuickClear;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_privilege);

        rootStatus = findViewById(R.id.root_status);
        rootSuPath = findViewById(R.id.root_su_path);
        rootUidLine = findViewById(R.id.root_uid_line);
        shizukuStatus = findViewById(R.id.shizuku_status);
        accessibilityStatus = findViewById(R.id.accessibility_status);
        accessibilityCard = findViewById(R.id.accessibility_card);
        /** All-files-access card views */
        allfilesStatus = findViewById(R.id.allfiles_status);
        allfilesCard = findViewById(R.id.allfiles_card);
        allfilesOpenBtn = findViewById(R.id.allfiles_open_btn);

        cmdInput = findViewById(R.id.cmd_input);
        btnCmdRun = findViewById(R.id.btn_cmd_run);
        cmdResultBox = findViewById(R.id.cmd_result_box);
        cmdResultExit = findViewById(R.id.cmd_result_exit);
        cmdResultOut = findViewById(R.id.cmd_result_out);

        btnQuickId = findViewById(R.id.btn_quick_id);
        btnQuickWhoami = findViewById(R.id.btn_quick_whoami);
        btnQuickMounts = findViewById(R.id.btn_quick_mounts);
        btnQuickClear = findViewById(R.id.btn_quick_clear);

        ImageButton back = findViewById(R.id.btn_back);
        back.setOnClickListener(new BackClick(this));
        findViewById(R.id.btn_refresh).setOnClickListener(new RefreshClick(this));
        btnCmdRun.setOnClickListener(new CmdRunClick(this));
        btnQuickId.setOnClickListener(new QuickClick(this, "id"));
        btnQuickWhoami.setOnClickListener(new QuickClick(this, "whoami"));
        btnQuickMounts.setOnClickListener(new QuickClick(this, "mount | head -20"));
        btnQuickClear.setOnClickListener(new ClearClick(this));

        // Tapping the Shizuku card requests Shizuku permission (which is what
        // makes FreehandBox appear in Shizuku's authorization list) when the
        // binder is up, or opens the Shizuku app when it is not.
        shizukuStatus.setOnClickListener(new ShizukuClick(this));

        // Tapping the accessibility card opens Android's own accessibility
        // settings, where the user switches our declared service on. We never
        // enable it ourselves -- the system requires an explicit human toggle.
        accessibilityCard.setOnClickListener(new AccessibilityClick(this));

        // Tapping the all-files-access card opens Android's "All files access"
        // settings, where the user grants MANAGE_EXTERNAL_STORAGE.
        allfilesCard.setOnClickListener(new AllfilesClick(this));
        if (allfilesOpenBtn != null) {
            allfilesOpenBtn.setOnClickListener(new AllfilesClick(this));
        }

        // Register the Shizuku client listeners once for this process.
        ShizukuManager.get().init(this);

        // Passive reads now; root is left unknown until the user asks for it.
        setRootStatus(getString(R.string.privilege_status_unknown), null);
        refreshPassive();

        // Opening this page is itself an explicit user action, so probe root
        // once on entry instead of showing "unknown" until a manual refresh.
        // The probe runs on a background thread and only executes `su -c id`.
        startRootProbe();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Returning from Shizuku Manager or accessibility settings: re-read what
        // we can see passively. Root is still only probed on explicit action.
        refreshPassive();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == ALLFILES_LEGACY_REQUEST) {
            refreshPassive();
        }
    }

    /** Re-read the passive privileges (Shizuku, accessibility). Root untouched. */
    private void refreshPassive() {
        int sz = ShizukuManager.get().status();
        switch (sz) {
            case ShizukuManager.AUTHORIZED:
                String v = ShizukuManager.get().version();
                String granted = getString(R.string.privilege_status_granted);
                setShizukuStatus(v != null ? granted + " · v" + v : granted, true);
                break;
            case ShizukuManager.NOT_AUTHORIZED:
                setShizukuStatus(getString(R.string.privilege_status_not_authorized), false);
                break;
            case ShizukuManager.NOT_RUNNING:
                setShizukuStatus(getString(R.string.privilege_status_not_running), false);
                break;
            case ShizukuManager.NOT_INSTALLED:
                setShizukuStatus(getString(R.string.privilege_status_not_installed), false);
                break;
            default:
                setShizukuStatus(getString(R.string.privilege_status_unknown), false);
                break;
        }

        boolean acc = PrivilegeStatus.checkAccessibility(this);
        setAccessibilityStatus(acc
                ? getString(R.string.privilege_status_enabled)
                : getString(R.string.privilege_status_disabled), acc);

        boolean all = StorageAccess.hasAllFilesAccess(this);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            setAllfilesStatus(all
                    ? getString(R.string.privilege_allfiles_status_granted)
                    : getString(R.string.privilege_allfiles_status_denied), all);
        } else {
            setAllfilesStatus(all
                    ? getString(R.string.privilege_allfiles_status_granted)
                    : getString(R.string.privilege_allfiles_status_legacy), all);
        }
    }

    // ---- card rendering --------------------------------------------------------------------------------------------

    private void setRootStatus(String text, Boolean granted) {
        rootStatus.setText(text);
        // granted==null means "unknown": muted. true: accent. false: also muted.
        rootStatus.setTextColor(granted != null && granted
                ? getColor(R.color.fh_accent) : getColor(R.color.fh_muted));
    }

    private void setShizukuStatus(String text, boolean granted) {
        shizukuStatus.setText(text);
        shizukuStatus.setTextColor(granted ? getColor(R.color.fh_accent) : getColor(R.color.fh_muted));
    }

    private void setAccessibilityStatus(String text, boolean enabled) {
        accessibilityStatus.setText(text);
        accessibilityStatus.setTextColor(enabled ? getColor(R.color.fh_accent) : getColor(R.color.fh_muted));
    }

    private void setAllfilesStatus(String text, boolean granted) {
        if (allfilesStatus == null) return;
        allfilesStatus.setText(text);
        allfilesStatus.setTextColor(granted ? getColor(R.color.fh_accent) : getColor(R.color.fh_muted));
    }

    // ---- background root probe -------------------------------------------------------------------------------------

    private void startRootProbe() {
        setRootStatus("…", null);
        rootSuPath.setVisibility(View.GONE);
        rootUidLine.setVisibility(View.GONE);
        new Thread(new RootProbeTask(this)).start();
    }

    private static final class RootProbeTask implements Runnable {
        private final PrivilegeActivity activity;
        RootProbeTask(PrivilegeActivity activity) { this.activity = activity; }
        @Override public void run() {
            final PrivilegeStatus.RootProbe probe = PrivilegeStatus.probeRootBlocking();
            activity.handler.post(new RootProbeResult(activity, probe));
        }
    }

    private static final class RootProbeResult implements Runnable {
        private final PrivilegeActivity activity;
        private final PrivilegeStatus.RootProbe probe;
        RootProbeResult(PrivilegeActivity activity, PrivilegeStatus.RootProbe probe) {
            this.activity = activity;
            this.probe = probe;
        }
        @Override public void run() {
            // Cache the outcome so command-test picks the right backend.
            activity.rootObtained = probe.obtained;
            if (probe.obtained) {
                activity.setRootStatus(activity.getString(R.string.privilege_root_obtained), true);
                if (probe.suPath != null) {
                    activity.rootSuPath.setText(
                            activity.getString(R.string.privilege_root_su_path, probe.suPath));
                    activity.rootSuPath.setVisibility(View.VISIBLE);
                }
                // Prefer the real id line; fall back to the generic uid note.
                String uid = probe.idLine != null && !probe.idLine.isEmpty()
                        ? probe.idLine : activity.getString(R.string.privilege_root_uid_line);
                activity.rootUidLine.setText(uid);
                activity.rootUidLine.setVisibility(View.VISIBLE);
            } else {
                activity.setRootStatus(activity.getString(R.string.privilege_root_not_obtained), false);
                if (probe.suPath != null) {
                    activity.rootSuPath.setText(
                            activity.getString(R.string.privilege_root_su_path, probe.suPath));
                    activity.rootSuPath.setVisibility(View.VISIBLE);
                } else {
                    activity.rootSuPath.setVisibility(View.GONE);
                }
                activity.rootUidLine.setText(activity.getString(R.string.privilege_root_uid_fail));
                activity.rootUidLine.setVisibility(View.VISIBLE);
            }
        }
    }

    // ---- command test ----------------------------------------------------------------------------------------------

    private void runCommand(String command) {
        btnCmdRun.setEnabled(false);
        cmdResultBox.setVisibility(View.VISIBLE);
        cmdResultExit.setText("…");
        cmdResultOut.setText("");
        new Thread(new CmdTask(this, command)).start();
    }

    /**
     * Runs the command on whichever privileged backend is available, in priority
     * order Root &gt; Shizuku. If neither is available we report that plainly
     * (the previous status-detection bug where Shizuku "jumped to browser" is
     * gone: here we never leave the page).
     */
    private static final class CmdTask implements Runnable {
        private final PrivilegeActivity activity;
        private final String command;
        CmdTask(PrivilegeActivity activity, String command) {
            this.activity = activity;
            this.command = command;
        }
        @Override public void run() {
            final PrivilegeStatus.CmdResult r;
            if (activity.rootObtained) {
                r = PrivilegeStatus.runRootCommand(command);
            } else if (ShizukuManager.get().canExec()) {
                r = ShizukuManager.get().exec(command);
            } else {
                r = new PrivilegeStatus.CmdResult();
                r.error = "no_backend";
            }
            activity.handler.post(new CmdResultTask(activity, r));
        }
    }

    private static final class CmdResultTask implements Runnable {
        private final PrivilegeActivity activity;
        private final PrivilegeStatus.CmdResult r;
        CmdResultTask(PrivilegeActivity activity, PrivilegeStatus.CmdResult r) {
            this.activity = activity;
            this.r = r;
        }
        @Override public void run() {
            activity.btnCmdRun.setEnabled(true);
            activity.cmdResultBox.setVisibility(View.VISIBLE);
            if (!r.ran) {
                activity.cmdResultExit.setText(activity.getString(R.string.privilege_cmd_root_required));
                activity.cmdResultOut.setText(r.error == null ? "" : r.error);
                return;
            }
            activity.cmdResultExit.setText(activity.getString(R.string.privilege_cmd_exit, r.exitCode));
            StringBuilder sb = new StringBuilder();
            sb.append(activity.getString(R.string.privilege_cmd_stdout)).append('\n');
            sb.append(r.stdout.isEmpty() ? activity.getString(R.string.privilege_cmd_empty) : r.stdout);
            if (!r.stderr.isEmpty()) {
                sb.append('\n').append(activity.getString(R.string.privilege_cmd_stderr)).append('\n');
                sb.append(r.stderr);
            }
            activity.cmdResultOut.setText(sb.toString());
        }
    }

    // ---- listeners -------------------------------------------------------------------------------------------------

    private static final class BackClick implements View.OnClickListener {
        private final PrivilegeActivity activity;
        BackClick(PrivilegeActivity activity) { this.activity = activity; }
        @Override public void onClick(View v) { activity.finish(); }
    }

    /** Refresh: re-run the root probe and the passive reads. */
    private static final class RefreshClick implements View.OnClickListener {
        private final PrivilegeActivity activity;
        RefreshClick(PrivilegeActivity activity) { this.activity = activity; }
        @Override public void onClick(View v) {
            activity.refreshPassive();
            activity.startRootProbe();
        }
    }

    /** Run whatever the user typed, through su. */
    private static final class CmdRunClick implements View.OnClickListener {
        private final PrivilegeActivity activity;
        CmdRunClick(PrivilegeActivity activity) { this.activity = activity; }
        @Override public void onClick(View v) {
            String cmd = activity.cmdInput.getText().toString().trim();
            if (!cmd.isEmpty()) activity.runCommand(cmd);
        }
    }

    /** Run a preset quick-action command through su. */
    private static final class QuickClick implements View.OnClickListener {
        private final PrivilegeActivity activity;
        private final String command;
        QuickClick(PrivilegeActivity activity, String command) {
            this.activity = activity;
            this.command = command;
        }
        @Override public void onClick(View v) {
            activity.cmdInput.setText(command);
            activity.runCommand(command);
        }
    }

    /** Hide the result box. */
    private static final class ClearClick implements View.OnClickListener {
        private final PrivilegeActivity activity;
        ClearClick(PrivilegeActivity activity) { this.activity = activity; }
        @Override public void onClick(View v) {
            activity.cmdResultBox.setVisibility(View.GONE);
            activity.cmdResultOut.setText("");
            activity.cmdResultExit.setText("");
        }
    }

    /**
     * Accessibility card tap: open Android's own accessibility settings, where
     * the user switches FreehandAccessibilityService on. Android requires a
     * human toggle, so we only navigate there; onResume re-reads the state when
     * the user comes back.
     */
    private static final class AccessibilityClick implements View.OnClickListener {
        private final PrivilegeActivity activity;
        AccessibilityClick(PrivilegeActivity activity) { this.activity = activity; }
        @Override public void onClick(View v) {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            try {
                activity.startActivity(i);
            } catch (Exception e) {
                // OEM build without the standard settings screen: stay put.
            }
        }
    }

    /**
     * Shizuku card tap. Priority:
     *   1. binder up but not authorized -> ask Shizuku to show its permission
     *      dialog (this is what puts FreehandBox in Shizuku's authorization list);
     *   2. authorized -> nothing to do here (status already shows it);
     *   3. not running / not installed -> open the Shizuku app so the user can
     *      start it. If it is not installed we stay on this page -- no browser.
     */
    private static final class ShizukuClick implements View.OnClickListener {
        private final PrivilegeActivity activity;
        ShizukuClick(PrivilegeActivity activity) { this.activity = activity; }
        @Override public void onClick(View v) {
            int st = ShizukuManager.get().status();
            if (st == ShizukuManager.NOT_AUTHORIZED) {
                if (!ShizukuManager.get().requestPermission(SHIZUKU_PERMISSION_REQUEST)) {
                    // Binder dropped between status() and here; fall through to launch.
                    launchShizuku(activity);
                }
                return;
            }
            if (st == ShizukuManager.AUTHORIZED) return;
            launchShizuku(activity);
        }

        private static void launchShizuku(PrivilegeActivity activity) {
            Intent i = activity.getPackageManager()
                    .getLaunchIntentForPackage(PrivilegeStatus.SHIZUKU_PKG);
            if (i == null) return;   // not installed: stay on this page, no browser
            try {
                activity.startActivity(i);
            } catch (Exception e) {
                // present but not launchable; leave the status line as is.
            }
        }
    }

    /**
     * All-files-access card tap. Opens Android's "All files access"
     * (MANAGE_EXTERNAL_STORAGE) settings so the user can grant the permission.
     * On return, refreshPassive() re-reads the new state.
     */
    private static final class AllfilesClick implements View.OnClickListener {
        private final PrivilegeActivity activity;
        AllfilesClick(PrivilegeActivity activity) { this.activity = activity; }
        @Override public void onClick(View v) {
            // Android 10 and below have no "All files access" toggle; ask for the
            // legacy WRITE_EXTERNAL_STORAGE runtime grant instead.
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
                if (!StorageAccess.hasAllFilesAccess(activity)) {
                    activity.requestPermissions(
                            new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},
                            ALLFILES_LEGACY_REQUEST);
                }
                return;
            }
            // Android 11+: open this app's "All files access" settings page.
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            i.setData(Uri.parse("package:" + activity.getPackageName()));
            try {
                activity.startActivity(i);
                return;
            } catch (Exception e) {
                // fall through to the list / details page
            }
            Intent list = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
            try {
                activity.startActivity(list);
                return;
            } catch (Exception e2) {
                // fall through to app details
            }
            Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            details.setData(Uri.parse("package:" + activity.getPackageName()));
            try {
                activity.startActivity(details);
            } catch (Exception ignored) {
                // stay put; the user can still navigate manually.
            }
        }
    }
}
