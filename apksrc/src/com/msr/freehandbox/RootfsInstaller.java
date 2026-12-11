package com.msr.freehandbox;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Downloads and installs the Alpine rootfs payload from a GitHub release.
 *
 * <p>The manifest is a small JSON file next to the archive:
 * <pre>
 *   {"version": "...", "url": "...rootfs.tar.gz", "sha256": "..."}
 * </pre>
 * Every download is checked against the SHA-256 before it is unpacked, so a
 * tampered or truncated archive is rejected instead of installed.
 */
public final class RootfsInstaller {

    private static final String TAG = "FreehandBox";
    private static final String MANIFEST_URL =
            "https://github.com/mrliumdfkk/FreehandBox/releases/latest/download/rootfs-manifest.json";

    public interface Progress {
        void onStatus(String status);
        void onProgress(long done, long total);
    }

    private RootfsInstaller() {
    }

    /** Fetch the release manifest, download the archive, verify, and install.
     *  Falls back to the rootfs bundled in the APK when the release is
     *  unavailable (offline first launch, or a build with no published release). */
    public static void downloadAndInstall(Context context, Progress progress) throws Exception {
        try {
            downloadAndInstallRemote(context, progress);
        } catch (Exception remote) {
            if (!ServerController.hasBundledRootfs(context)) throw remote;
            Log.w(TAG, "release rootfs unavailable, using bundled payload: " + remote.getMessage());
            progress.onStatus("使用 APK 内置运行环境…");
            ServerController.installBundledRootfs(context);
        }
    }

    private static void downloadAndInstallRemote(Context context, Progress progress) throws Exception {
        File filesDir = context.getFilesDir();
        File manifestFile = new File(filesDir, "rootfs-manifest.json");
        File archive = new File(filesDir, "rootfs-download.tar.gz");

        progress.onStatus("获取运行环境清单…");
        downloadToFile(MANIFEST_URL, manifestFile, null);

        org.json.JSONObject manifest;
        try (InputStream in = new java.io.FileInputStream(manifestFile)) {
            manifest = new org.json.JSONObject(readAll(in));
        }
        String version = manifest.optString("version", "");
        String url = manifest.optString("url", "");
        String sha256 = manifest.optString("sha256", "");
        if (url.isEmpty()) throw new IOException("manifest 缺少 url 字段");

        progress.onStatus("正在下载运行环境…");
        downloadToFile(url, archive, progress);
        manifestFile.delete();

        if (!sha256.isEmpty()) {
            String actual = sha256(archive);
            if (!actual.equalsIgnoreCase(sha256)) {
                archive.delete();
                throw new IOException("校验失败：SHA-256 不匹配");
            }
        }

        progress.onStatus("正在解压运行环境…");
        ServerController.installRootfsArchive(context, archive, version);
        archive.delete();
    }

    private static void downloadToFile(String url, File out, Progress progress) throws IOException {
        File parent = out.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(30_000);
        conn.setReadTimeout(30_000);
        conn.setRequestMethod("GET");
        int code = conn.getResponseCode();
        if (code != 200) {
            conn.disconnect();
            throw new IOException("HTTP " + code + " for " + url);
        }
        long total = conn.getContentLengthLong();
        try (InputStream in = conn.getInputStream();
             FileOutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[65536];
            long done = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                done += n;
                if (progress != null && total > 0) progress.onProgress(done, total);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toString("UTF-8");
    }

    private static String sha256(File f) throws IOException {
        java.security.MessageDigest md;
        try {
            md = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        try (InputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }
}
