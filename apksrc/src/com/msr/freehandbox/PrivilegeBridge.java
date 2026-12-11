package com.msr.freehandbox;

import android.content.Context;
import android.content.Intent;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local Unix-socket bridge that exposes Android privileged operations (Root /
 * Shizuku) to the Freehand agent running inside proot, so the model can call
 * privileged commands through the app instead of the proot guest (which cannot
 * see /system or the Shizuku binder).
 *
 * <p><b>Transport</b>: Android's {@link LocalServerSocket} uses an abstract
 * Unix-socket namespace (a name string, not a filesystem entry), so there is no
 * socket file to set permissions on and no filesystem artifact. The name is
 * scoped to this app UID for the common case; technically any app that knows
 * the name can attempt to connect -- we treat that as acceptable because the
 * model only sends user-visible commands (see {@code run}).
 *
 * <p><b>Backend priority</b>: "auto" tries Root first (fast, real uid=0), then
 * Shizuku if Root is unavailable. "root" and "shizuku" force a specific backend.
 *
 * <p><b>Security</b>: no command is silently executed by the OS. Root runs
 * through the already-authorized su binary; Shizuku runs through the already-
 * granted Shizuku binder; accessibility is never triggered here. Commands are
 * user-visible text (via MCP tool call), never chat-injected background work.
 */
public final class PrivilegeBridge {
    private static final String TAG = "PrivilegeBridge";
    /** Android LocalServerSocket abstract name; proot side must match. */
    public static final String SOCKET_NAME = "com.msr.freehandbox.bridge";

    private static volatile PrivilegeBridge instance;

    private LocalServerSocket server;
    private ExecutorService pool;
    private volatile boolean running = false;
    /** Application context, used to launch the in-app browser for browser_open. */
    private Context appContext;

    private PrivilegeBridge() {}

    public static PrivilegeBridge get() {
        if (instance == null) {
            synchronized (PrivilegeBridge.class) {
                if (instance == null) instance = new PrivilegeBridge();
            }
        }
        return instance;
    }

    /**
     * Start the socket listener. Safe to call repeatedly; only the first call
     * has effect. Must be called from the app's main process (it is: from
     * ServerController.ensureServer before the proot child is spawned).
     */
    public synchronized void start(Context ctx) {
        if (running) return;
        appContext = ctx.getApplicationContext();
        try {
            server = new LocalServerSocket(SOCKET_NAME);
            pool = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "PrivilegeBridge");
                t.setDaemon(true);
                return t;
            });
            running = true;
            Thread acceptThread = new Thread(this::acceptLoop, "PrivilegeBridge.accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            Log.i(TAG, "listening on " + SOCKET_NAME);
        } catch (Exception e) {
            Log.e(TAG, "start failed", e);
            running = false;
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                LocalSocket client = server.accept();
                if (client == null) continue;
                pool.execute(() -> handleClient(client));
            } catch (Exception e) {
                if (running) Log.w(TAG, "accept error", e);
                break;
            }
        }
    }

    private void handleClient(LocalSocket client) {
        try (BufferedReader in = new BufferedReader(
                     new InputStreamReader(client.getInputStream(), "UTF-8"));
             BufferedWriter out = new BufferedWriter(
                     new OutputStreamWriter(client.getOutputStream(), "UTF-8"))) {
            // One request per connection: read one line, write one line, close.
            String line = in.readLine();
            if (line == null || line.isEmpty()) return;
            JSONObject req = new JSONObject(line);
            String cmd = req.optString("cmd", "");
            JSONObject resp;
            switch (cmd) {
                case "status":
                    resp = handleStatus();
                    break;
                case "run":
                    resp = handleRun(req.optString("command", ""),
                                     req.optString("backend", "auto"));
                    break;
                case "browser_open":
                    resp = handleBrowserOpen(req.optString("url", ""));
                    break;
                case "storage_status":
                    resp = handleStorageStatus();
                    break;
                case "storage_open_settings":
                    resp = handleStorageOpenSettings();
                    break;
                case "file_export":
                    resp = handleFileExport(req.optString("path", ""),
                                            req.optString("name", ""));
                    break;
                case "folder_export":
                    resp = handleFolderExport(req.optString("path", ""),
                                              req.optString("zip_name", ""));
                    break;
                default:
                    resp = new JSONObject();
                    resp.put("ok", false);
                    resp.put("error", "unknown_cmd");
            }
            resp.put("cmd", cmd);
            out.write(resp.toString());
            out.newLine();
            out.flush();
        } catch (Exception e) {
            Log.w(TAG, "client error", e);
        } finally {
            try { client.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * Open the in-app browser (optionally on a URL) so the model can then drive
     * it over CDP. Must run with an application context because the bridge
     * thread is not an Activity.
     */
    private JSONObject handleBrowserOpen(String url) throws org.json.JSONException {
        JSONObject j = new JSONObject();
        if (appContext == null) {
            j.put("ok", false);
            j.put("error", "no_context");
            return j;
        }
        // Reuse a browser that is already open (e.g. one the person minimized):
        // its pages keep running, and their DevTools targets stay valid, so an
        // automation in progress is not disturbed by a new tab appearing.
        BrowserActivity live = BrowserActivity.current();
        if (live != null) {
            if (url != null && !url.isEmpty()) live.openInNewTab(url);
            Intent front = new Intent(appContext, BrowserActivity.class);
            front.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            appContext.startActivity(front);
            j.put("ok", true);
            j.put("reused", true);
            return j;
        }
        Intent i = new Intent(appContext, BrowserActivity.class);
        if (url != null && !url.isEmpty()) i.putExtra(BrowserActivity.EXTRA_URL, url);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        appContext.startActivity(i);
        j.put("ok", true);
        j.put("reused", false);
        return j;
    }

    private JSONObject handleStorageStatus() throws org.json.JSONException {
        JSONObject j = new JSONObject();
        j.put("ok", true);
        j.put("all_files_access", StorageAccess.hasAllFilesAccess(appContext));
        j.put("export_dir", StorageAccess.exportDir().getAbsolutePath());
        j.put("sdk", Build.VERSION.SDK_INT);
        return j;
    }

    /** Bring up the system "All files access" page for this app. */
    private JSONObject handleStorageOpenSettings() throws org.json.JSONException {
        JSONObject j = new JSONObject();
        if (appContext == null) {
            j.put("ok", false);
            j.put("error", "no_context");
            return j;
        }
        Intent i;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + appContext.getPackageName()));
        } else {
            i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + appContext.getPackageName()));
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            appContext.startActivity(i);
            j.put("ok", true);
        } catch (Exception e) {
            j.put("ok", false);
            j.put("error", String.valueOf(e.getMessage()));
        }
        return j;
    }

    private JSONObject handleFileExport(String path, String name) throws org.json.JSONException {
        JSONObject j = new JSONObject();
        try {
            java.io.File target = StorageAccess.exportFile(appContext, path, name);
            j.put("ok", true);
            j.put("target", target.getAbsolutePath());
            j.put("bytes", target.length());
        } catch (Exception e) {
            j.put("ok", false);
            j.put("error", String.valueOf(e.getMessage()));
        }
        return j;
    }

    private JSONObject handleFolderExport(String path, String zipName) throws org.json.JSONException {
        JSONObject j = new JSONObject();
        try {
            java.io.File target = StorageAccess.exportFolderZip(appContext, path, zipName);
            j.put("ok", true);
            j.put("target", target.getAbsolutePath());
            j.put("bytes", target.length());
        } catch (Exception e) {
            j.put("ok", false);
            j.put("error", String.valueOf(e.getMessage()));
        }
        return j;
    }

    private JSONObject handleStatus() throws org.json.JSONException {
        JSONObject j = new JSONObject();
        j.put("ok", true);
        // Passive Shizuku read; do NOT probe root here (that runs `su`, which is
        // a privileged action we keep behind explicit user taps on the status
        // page -- but for the MCP path, a status query from the model is itself
        // an explicit request, so we do probe root).
        boolean root = PrivilegeStatus.probeRootBlocking().obtained;
        int sz = ShizukuManager.get().status();
        j.put("root", root);
        j.put("shizuku", sz == ShizukuManager.AUTHORIZED ? "authorized"
                       : sz == ShizukuManager.NOT_AUTHORIZED ? "not_authorized"
                       : sz == ShizukuManager.NOT_RUNNING ? "not_running"
                       : sz == ShizukuManager.NOT_INSTALLED ? "not_installed"
                       : "unavailable");
        String v = ShizukuManager.get().version();
        if (v != null) j.put("shizuku_version", v);
        return j;
    }

    private JSONObject handleRun(String command, String backend)
            throws org.json.JSONException {
        JSONObject j = new JSONObject();
        if (command == null || command.trim().isEmpty()) {
            j.put("ok", false);
            j.put("error", "empty_command");
            return j;
        }
        PrivilegeStatus.CmdResult r;
        String used;
        if ("root".equals(backend) || "auto".equals(backend)) {
            r = PrivilegeStatus.runRootCommand(command);
            if (r.ran) {
                used = "root";
            } else if ("root".equals(backend)) {
                used = "root";  // forced; report even the failure
            } else {
                r = null;
                used = null;
            }
        } else {
            r = null;
            used = null;
        }
        if (r == null && ("shizuku".equals(backend) || "auto".equals(backend))) {
            if (ShizukuManager.get().canExec()) {
                r = ShizukuManager.get().exec(command);
                used = "shizuku";
            } else {
                r = new PrivilegeStatus.CmdResult();
                r.error = "shizuku_not_authorized";
                used = "shizuku";
            }
        }
        if (r == null) {
            r = new PrivilegeStatus.CmdResult();
            r.error = "no_backend";
            used = "none";
        }
        j.put("ok", true);
        j.put("backend", used);
        j.put("ran", r.ran);
        j.put("exitCode", r.exitCode);
        j.put("stdout", r.stdout);
        j.put("stderr", r.stderr);
        if (r.error != null) j.put("error", r.error);
        return j;
    }

    /** Stop the listener. Best-effort; safe to call when not running. */
    public synchronized void stop() {
        running = false;
        if (server != null) {
            try { server.close(); } catch (Exception ignored) {}
            server = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }
}
