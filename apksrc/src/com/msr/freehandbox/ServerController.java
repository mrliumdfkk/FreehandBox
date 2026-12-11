package com.msr.freehandbox;

import android.content.Context;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.GZIPInputStream;

/**
 * Process-wide owner of the proot+freehand server process.
 *
 * The server must outlive the Activity: returning to the launcher destroys the
 * Activity but must NOT boot a second proot+python while the first is still
 * listening. State lives here (statics) so it survives Activity recreation, and
 * a foreground Service (ServerService) keeps the whole process alive in the
 * background -- so after a long backgrounding the statics are still here and
 * relaunch reuses the live server instead of re-booting and flashing white.
 *
 * ensureServer() is synchronized: concurrent callers (the service and the
 * activity racing back in) wait for the first one instead of double-booting.
 */
public final class ServerController {

    private static final String TAG = "FreehandBox";

    /** Guest-side working folder for new Freehand sessions. A dedicated folder
     *  keeps model-written files out of the /root home directory. */
    private static final String GUEST_WORKSPACE = "/root/workspace";

    /** Stamp of the extracted rootfs; compared with assets/rootfs/version.txt. */
    private static final String VERSION_FILE = ".rootfs-version";

    /** Where Freehand's config is kept outside the rootfs, so a rootfs swap
     *  (an app upgrade) cannot cost the person their settings. */
    private static final String USER_CONFIG_DIR = "freehand";

    private static final long BOOT_TIMEOUT_MS = 90_000;  // cold first-run unpack is slow
    private static final int PROBE_TIMEOUT_MS = 1_500;

    private static volatile Process server;
    private static volatile String serverUrl;
    /** True while extraction or process start is in flight. */
    private static volatile boolean booting;

    private ServerController() {
    }

    /** True while a boot is in flight (someone is already starting the server). */
    public static boolean isBooting() {
        return booting;
    }

    /** True once a usable rootfs is unpacked under filesDir. */
    public static boolean isRootfsReady(Context context) {
        File root = new File(context.getFilesDir(), "rootfs");
        if (!new File(root, "usr/bin/python3").isFile()) return false;
        return new File(context.getFilesDir(), VERSION_FILE).isFile();
    }

    /** Whether the APK carries a bundled rootfs payload (assets/rootfs/). */
    public static boolean hasBundledRootfs(Context context) {
        return hasAsset(context, "rootfs/rootfs.tar.gz")
            && !readAsset(context, "rootfs/version.txt").trim().isEmpty();
    }

    /** The version of the bundled rootfs payload ("" when there is none). */
    public static String bundledRootfsVersion(Context context) {
        return readAsset(context, "rootfs/version.txt").trim();
    }

    /**
     * Install the rootfs payload shipped in the APK (assets/rootfs). Used by
     * the first-run wizard as the offline fallback when the release download
     * is unavailable, and by normal boots when no downloaded rootfs exists.
     */
    public static synchronized void installBundledRootfs(Context context) throws Exception {
        File gz = new File(context.getFilesDir(), "rootfs-bundled.tar.gz");
        extractAsset(context, "rootfs/rootfs.tar.gz", gz);
        installRootfsArchive(context, gz, bundledRootfsVersion(context));
        gz.delete();
    }

    /** The last known server URL, or null. Does NOT imply the server is alive. */
    public static String getServerUrl() {
        return serverUrl;
    }

    /**
     * Return the running server's URL, booting it if needed. Synchronized so
     * concurrent callers wait for the first one instead of double-booting.
     */
    public static synchronized String ensureServer(Context context) throws Exception {
        String url = serverUrl;
        if (url != null && isAlive() && probe(url)) {
            return url;
        }
        if (isAlive() && url != null) {
            // Process alive but not yet answering HTTP (mid-start); give it a moment.
            for (int i = 0; i < 8; i++) {
                if (probe(url)) return url;
                Thread.sleep(500);
            }
        }
        booting = true;
        try {
            url = boot(context.getApplicationContext());
            serverUrl = url;
            return url;
        } finally {
            booting = false;
        }
    }

    /** True if the recorded server process is still running. */
    public static boolean isAlive() {
        Process p = server;
        if (p == null) return false;
        try {
            p.exitValue();
            return false;       // exited -> not alive
        } catch (IllegalThreadStateException e) {
            return true;        // still running
        }
    }

    /** Best-effort HTTP check that the server is really accepting connections. */
    private static boolean probe(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(PROBE_TIMEOUT_MS);
            c.setReadTimeout(PROBE_TIMEOUT_MS);
            c.setRequestMethod("GET");
            int code = c.getResponseCode();  // any response means the server is up
            c.disconnect();
            return code > 0;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Merge one MCP server entry into the rootfs Freehand config so the model
     * discovers the device bridge without manual setup. The rootfs ships stock
     * (no ~/.freehand/config.json), and pack-rootfs.sh deliberately refuses to
     * ship one, so this runs at boot. Only mcp_servers.freehandbox is touched:
     * other servers and all other settings the user made are preserved.
     *
     * <p>The command is the guest path of the stdio MCP server we ship in the
     * rootfs; it speaks MCP to Freehand and forwards each call to the app's
     * abstract socket, where su / Shizuku actually run.
     */
    private static void ensureMcpConfig(File root) {
        final String cmdPath = "/usr/local/bin/freehandbox-mcp";
        try {
            File dir = new File(root, "root/.freehand");
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            File cfgFile = new File(dir, "config.json");

            org.json.JSONObject cfg = null;
            if (cfgFile.isFile() && cfgFile.length() > 0) {
                StringBuilder sb = new StringBuilder();
                BufferedReader r = new BufferedReader(
                        new InputStreamReader(new FileInputStream(cfgFile), "UTF-8"));
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
                r.close();
                try {
                    cfg = new org.json.JSONObject(sb.toString());
                } catch (Exception ignored) {
                    // Corrupt/partial user config: leave it untouched rather than
                    // replacing something we do not understand.
                    return;
                }
            }
            boolean existed = cfg != null;
            if (cfg == null) cfg = new org.json.JSONObject();

            org.json.JSONObject servers = cfg.optJSONObject("mcp_servers");
            if (servers == null) {
                servers = new org.json.JSONObject();
                cfg.put("mcp_servers", servers);
            }
            org.json.JSONObject spec = servers.optJSONObject("freehandbox");
            boolean changed = spec == null || !cmdPath.equals(spec.optString("command"));
            if (!changed && existed) return;   // nothing to do; keep the file mtime

            if (spec == null) {
                spec = new org.json.JSONObject();
                servers.put("freehandbox", spec);
            }
            spec.put("command", cmdPath);

            FileOutputStream out = new FileOutputStream(cfgFile);
            out.write(cfg.toString(2).getBytes("UTF-8"));
            out.close();
            cfgFile.setReadable(true, true);
            cfgFile.setWritable(true, true);
        } catch (Exception ignored) {
            // A config write failure must never stop the app from booting.
        }
    }

    /** Unpack assets, start proot+freehand, return the local URL to open. */
    private static String boot(Context context) throws Exception {
        File filesDir = context.getFilesDir();
        File root = new File(filesDir, "rootfs");
        File bin = new File(filesDir, "bin");
        bin.mkdirs();

        // Extract once; a marker file skips it on later launches. These are the
        // proot binaries -- they change rarely, so a plain marker is enough.
        File marker = new File(filesDir, ".unpacked");
        if (!marker.exists()) {
            // proot and its loader are Termux-built binaries: they link against
            // Android's own bionic, but need their private .so files (libtalloc
            // and friends) which we ship next to them and find via
            // LD_LIBRARY_PATH.
            extractAsset(context, "proot/proot", new File(bin, "proot"));
            extractAsset(context, "proot/loader", new File(bin, "loader"));
            // proot's private shared objects ride in assets/proot/lib/ and get
            // unpacked next to the binary; LD_LIBRARY_PATH below points here.
            for (String so : new String[]{"libtalloc.so.2", "libandroid-shmem.so"}) {
                if (hasAsset(context, "proot/lib/" + so)) {
                    extractAsset(context, "proot/lib/" + so, new File(bin, so));
                }
            }
            new File(bin, "proot").setExecutable(true);
            new File(bin, "loader").setExecutable(true);
            marker.createNewFile();
        }

        // The rootfs changes with every release, so it is versioned: a new
        // bundled rootfs is swapped in place (no uninstall needed) and the
        // person's Freehand config is carried across.
        prepareRootfs(context, filesDir, root);

        // Give Freehand its own project folder. The server uses Path.cwd() as
        // the default session folder, so without this every generated file
        // lands directly in /root next to the app's config and caches.
        File workspace = new File(root, "root/workspace");
        if (!workspace.isDirectory() && !workspace.mkdirs()) {
            Log.w(TAG, "could not create guest workspace: " + workspace);
        }

        // Launch: proot maps our userspace onto /, then runs the freehand web
        // server inside it. The server prints its address as JSON on stdout.
        //
        // env -i is essential: without it the guest inherits Android's PATH
        // (/system/bin, no /usr/bin), so even though the inner shell exports
        // PATH=/usr/bin:/bin, that shell itself was already resolved -- and
        // every "python3" lookup inside it failed. A clean environment sidesteps
        // the whole class of "found on my machine" bugs.
        String cmd = "LD_LIBRARY_PATH=" + bin
            + " PROOT_LOADER=" + bin + "/loader"
            + " " + bin + "/proot"
            + " -r " + root
            + " -0"
            + " -b /dev"
            + " -b /proc"
            + " -w " + GUEST_WORKSPACE
            + " /usr/bin/env -i"
            + " HOME=/root PATH=/usr/bin:/bin SHELL=/bin/bash"
            + " /bin/sh -c '"
            + "python3 -m freehand web --no-open --json 2>/dev/null"
            + "'";
        // A stale server from a previous Activity instance may still hold the
        // proot/python children; kill it so we don't accumulate processes.
        Process old = server;
        if (old != null) {
            old.destroy();
            try {
                old.waitFor();
            } catch (InterruptedException ignored) {
            }
            serverUrl = null;
        }
        // Bring up the MCP bridge before the guest can call it. The bridge is an
        // Android abstract-namespace Unix socket (a kernel-global name, no
        // filesystem entry), so the proot child can connect by name without any
        // -b mount: we deliberately do NOT bind a socket file into the guest.
        // start() is idempotent, so repeated boots reuse the same listener.
        PrivilegeBridge.get().start(context);

        // Register the bridge as a Freehand MCP server. The rootfs ships stock
        // (no ~/.freehand/config.json: pack-rootfs treats it as user data), so
        // we merge one entry at boot. Only mcp_servers.freehandbox is touched;
        // any config the user made is preserved.
        syncUserConfig(filesDir, root);
        ensureMcpConfig(root);
        // The merged config is the one to keep outside the rootfs.
        try {
            File guest = new File(root, "root/.freehand/config.json");
            if (guest.isFile()) {
                copyFile(guest, new File(filesDir, USER_CONFIG_DIR + "/config.json"));
            }
        } catch (Exception ignored) {}
        Log.i(TAG, "rootfs ready at " + root.getAbsolutePath());

        Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
        server = p;

        // Drain stderr on a separate thread so a chatty child never blocks on a
        // full pipe; kept running for the life of the process.
        Thread drain = new StderrDrain(p);
        drain.setDaemon(true);
        drain.start();

        // Read the address JSON line from stdout, bounded by a deadline so a
        // hung boot surfaces as an error instead of an eternal white screen.
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
        long deadline = System.currentTimeMillis() + BOOT_TIMEOUT_MS;
        String line;
        while (System.currentTimeMillis() < deadline) {
            if (!r.ready()) {
                if (isAlive()) {
                    Thread.sleep(100);
                    continue;
                }
                break;  // process died before printing an address
            }
            line = r.readLine();
            if (line == null) break;
            line = line.trim();
            if (line.startsWith("{") && line.contains("url")) {
                // freehand web --json prints one JSON object with a "url" field
                return parseUrl(line);
            }
        }
        p.destroy();
        throw new RuntimeException("freehand server did not report an address within "
            + BOOT_TIMEOUT_MS / 1000 + "s");
    }

    private static String parseUrl(String json) {
        // Minimal parse; avoids pulling a JSON lib into the shell layer.
        int i = json.indexOf("\"url\"");
        if (i < 0) return null;
        int q1 = json.indexOf('"', i + 5);
        int q2 = json.indexOf('"', q1 + 1);
        return json.substring(q1 + 1, q2);
    }

    /**
     * Unpack the bundled Alpine userspace.
     *
     * The archive ships gzipped because Android's toybox has no xz applet, and
     * gzip we can do in Java ourselves -- so the device only ever has to run
     * plain "tar -xf", which toybox supports everywhere.
     */
    /**
     * Swap in the bundled rootfs when it is missing or changed, without an
     * uninstall. The person's Freehand config (models, connections) lives
     * inside the guest at root/.freehand/config.json, so it is copied out
     * before the swap and copied back after -- an upgrade must not cost them
     * their settings.
     *
     * <p>The bundled rootfs carries its own version stamp (assets/rootfs/
     * version.txt, written by pack-rootfs.sh). Comparing it with the stamp of
     * the extracted copy tells us whether a re-extract is needed.
     */
    private static void prepareRootfs(Context context, File filesDir, File root) throws Exception {
        String assetVersion = readAsset(context, "rootfs/version.txt").trim();
        File versionFile = new File(filesDir, VERSION_FILE);
        String currentVersion = versionFile.isFile() ? readFile(versionFile).trim() : "";
        if (root.isDirectory() && assetVersion.equals(currentVersion)) {
            return;                                   // already up to date
        }
        Log.i(TAG, "rootfs swap: " + currentVersion + " -> " + assetVersion);

        File gz = new File(filesDir, "rootfs.tar.gz");
        extractAsset(context, "rootfs/rootfs.tar.gz", gz);
        installRootfsArchive(context, gz, assetVersion);
    }

    /**
     * Swap in a rootfs archive (bundled asset or a downloaded release) without
     * an uninstall. The person's Freehand config (models, connections) lives
     * inside the guest at root/.freehand/config.json, so it is copied out
     * before the swap and copied back after -- an upgrade must not cost them
     * their settings.
     *
     * <p>{@code version} becomes the {@code .rootfs-version} stamp compared on
     * the next boot; the downloaded case uses the version from the release
     * manifest, the bundled case the version.txt asset.
     */
    public static synchronized void installRootfsArchive(Context context, File gz, String version)
            throws Exception {
        File filesDir = context.getFilesDir();
        File root = new File(filesDir, "rootfs");
        File versionFile = new File(filesDir, VERSION_FILE);

        // Preserve the config across the swap.
        File canonical = new File(filesDir, USER_CONFIG_DIR + "/config.json");
        File guestConfig = new File(root, "root/.freehand/config.json");
        if (guestConfig.isFile()) {
            try {
                copyFile(guestConfig, canonical);
            } catch (Exception ignored) {}
        }

        File staged = freeDir(new File(filesDir, "rootfs.new"));
        deleteTree(staged);
        unpackRootfs(context, gz, staged);
        if (canonical.isFile()) {
            try {
                copyFile(canonical, new File(staged, "root/.freehand/config.json"));
            } catch (Exception ignored) {}
        }

        // Swap by rename, not by delete-then-rename: renaming a directory is
        // instant even when it holds 11k files, and it is atomic, so the app
        // never runs with a half-deleted rootfs. The old tree is reaped in the
        // background -- by the app's own uid, over its own files. The target
        // names are guaranteed free: a rename only needs write access to the
        // parent, so files the app cannot delete can never block the swap.
        File retired = freeDir(new File(filesDir, "rootfs.old"));
        if (root.exists()) {
            if (!root.renameTo(retired)) {
                throw new RuntimeException("could not retire the old rootfs");
            }
        }
        if (!staged.renameTo(root)) {
            // Put the old tree back rather than leaving the app with nothing.
            retired.renameTo(root);
            throw new RuntimeException("could not swap the rootfs in");
        }
        writeFile(versionFile, version);
        Log.i(TAG, "rootfs swapped in; reaping the old tree in the background");
        reapInBackground(retired);
    }

    /**
     * A path that certainly does not exist yet. If the natural name is taken,
     * suffix it with the clock; a rename onto a free name can always succeed.
     */
    private static File freeDir(File dir) {
        if (!dir.exists()) return dir;
        return new File(dir.getParentFile(),
                dir.getName() + "." + System.currentTimeMillis());
    }

    /**
     * Delete the retired rootfs off the boot path. Removing ~11k files takes a
     * while on a phone's flash, and it must not delay the server coming up.
     */
    private static void reapInBackground(final File dir) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                deleteTree(dir);
                // Sweep any retired trees left by earlier upgrades (the app
                // deletes what it can; anything it cannot is harmless here).
                File[] peers = dir.getParentFile() == null ? null : dir.getParentFile().listFiles();
                if (peers != null) {
                    for (File f : peers) {
                        if (f.getName().startsWith("rootfs.old")) deleteTree(f);
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /**
     * Keep Freehand's config in step between the guest (where Freehand reads
     * and writes it) and a copy outside the rootfs (which survives a rootfs
     * swap). When both exist, the newer one wins: the person may have edited
     * the settings inside the app since the last boot.
     */
    private static void syncUserConfig(File filesDir, File root) {
        try {
            File canonical = new File(filesDir, USER_CONFIG_DIR + "/config.json");
            File guest = new File(root, "root/.freehand/config.json");
            if (canonical.isFile() && guest.isFile()) {
                if (guest.lastModified() > canonical.lastModified()) {
                    copyFile(guest, canonical);
                } else if (canonical.lastModified() > guest.lastModified()) {
                    copyFile(canonical, guest);
                }
            } else if (guest.isFile()) {
                copyFile(guest, canonical);
            } else if (canonical.isFile()) {
                copyFile(canonical, guest);
            }
        } catch (Exception ignored) {
            // A config sync failure must never stop the app from booting.
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        try (InputStream in = new FileInputStream(src);
             OutputStream os = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        // toybox's rm -rf removes ~11k files in a second or two; File.delete()
        // one by one takes minutes on a phone's flash (which is what a cold
        // first-run unpack costs anyway). Fall back to the Java walk if the
        // shell is unavailable.
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"rm", "-rf", f.getAbsolutePath()});
            p.waitFor();
            if (!f.exists()) return;
        } catch (Exception ignored) {
        }
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    private static String readFile(File f) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static void writeFile(File f, String text) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(text.getBytes("UTF-8"));
        }
    }

    /** Read a bundled asset as text ("" when it is missing). */
    private static String readAsset(Context context, String name) {
        try (InputStream in = context.getAssets().open(name)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static void unpackRootfs(Context context, File gz, File dest) throws Exception {
        long started = System.currentTimeMillis();
        File tar = new File(context.getFilesDir(), "rootfs.tar");
        try (InputStream in = new GZIPInputStream(new FileInputStream(gz));
             OutputStream os = new FileOutputStream(tar)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }

        dest.mkdirs();
        // toybox tar is always present on API 24+; extract as the app user.
        // Argument order matters: toybox requires "tar -xf FILE -C DIR"
        // (BSD-style); the GNU habit "tar -xf -C DIR FILE" fails with
        // "-C: No such file or directory".
        Process p = Runtime.getRuntime().exec(new String[]{
            "tar", "-xf", tar.getAbsolutePath(), "-C", dest.getAbsolutePath()
        });
        int code = p.waitFor();
        tar.delete();
        if (code != 0) throw new RuntimeException("tar extraction failed (exit " + code + ")");
        Log.i(TAG, "unpacked rootfs in " + (System.currentTimeMillis() - started) + "ms");
    }

    private static boolean hasAsset(Context context, String name) {
        try (InputStream in = context.getAssets().open(name)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void extractAsset(Context context, String name, File out) throws Exception {
        try (InputStream in = context.getAssets().open(name);
             OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    /**
     * Named (not anonymous) stderr drainer: this build's D8 crashes with an
     * internal NullPointerException desugaring anonymous inner classes (javac
     * 21's NestHost attribute). Keeps the child's stderr pipe from filling.
     */
    private static final class StderrDrain extends Thread {
        private final Process p;

        StderrDrain(Process p) {
            this.p = p;
        }

        @Override
        public void run() {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream()))) {
                while (r.readLine() != null) {
                    // deliberately discarded: the JSON on stdout is the contract
                }
            } catch (IOException ignored) {
            }
        }
    }
}
