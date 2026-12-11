package com.msr.freehandbox;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Shared-storage export helpers and the Android “All files access”
 * (MANAGE_EXTERNAL_STORAGE) state check.
 *
 * <p>The Freehand guest lives in the app's private {@code filesDir}; a normal
 * file manager cannot see it. Exporting copies bytes out of that private tree
 * into the phone-visible {@code Download/FreehandBox} directory.
 *
 * <p>Everything here is deliberately conservative: only paths under the guest
 * {@code /root} are accepted, canonical-path checks reject {@code ..} and
 * symlink escapes, and directory export skips symlinks (which also prevents
 * cycles). All methods are static; no inner classes, for the same D8 reason as
 * the rest of this build.
 */
public final class StorageAccess {
    public static final String EXPORT_DIR_NAME = "FreehandBox";

    private StorageAccess() {}

    /**
     * True when this app may write anywhere in shared storage. Android 11+
     * uses the special “All files access” toggle; Android 10 and below use the
     * legacy WRITE_EXTERNAL_STORAGE runtime grant.
     */
    public static boolean hasAllFilesAccess(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Phone-visible export root: {@code /sdcard/Download/FreehandBox}. */
    public static File exportDir() {
        File downloads = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        File dir = new File(downloads, EXPORT_DIR_NAME);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    /** Host-side location of the guest {@code /root}. */
    public static File guestRoot(Context ctx) {
        return new File(new File(ctx.getFilesDir(), "rootfs"), "root");
    }

    /**
     * Resolve a guest path to a real file under {@link #guestRoot(Context)}.
     * Accepts {@code /root/foo}, {@code root/foo}, or {@code foo}; rejects
     * anything that canonicalises outside the guest home (including symlinks)
     * and anything that does not exist.
     */
    public static File resolveGuest(Context ctx, String guestPath) throws IOException {
        String p = guestPath == null ? "" : guestPath.trim();
        if (p.isEmpty()) throw new IOException("empty path");
        while (p.startsWith("/")) p = p.substring(1);
        if (p.startsWith("root/")) p = p.substring("root/".length());
        File root = guestRoot(ctx).getCanonicalFile();
        File f = new File(root, p).getCanonicalFile();
        String rootPath = root.getPath();
        if (!f.getPath().equals(rootPath)
                && !f.getPath().startsWith(rootPath + File.separator)) {
            throw new IOException("path escapes Freehand home: " + guestPath);
        }
        if (!f.exists()) throw new IOException("not found: " + guestPath);
        return f;
    }

    /** Pick a target name that does not overwrite an existing file. */
    private static File uniqueTarget(File dir, String name) throws IOException {
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        File target = new File(dir, name);
        if (!target.exists()) return target;
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i < 10000; i++) {
            File cand = new File(dir, base + "-" + i + ext);
            if (!cand.exists()) return cand;
        }
        throw new IOException("could not find a free name for " + name);
    }

    /** Export one regular file; returns the phone-visible target. */
    public static File exportFile(Context ctx, String guestPath, String targetName)
            throws IOException {
        if (!hasAllFilesAccess(ctx)) throw new IOException("all_files_access_not_granted");
        File src = resolveGuest(ctx, guestPath);
        if (src.isDirectory()) throw new IOException("is a directory: " + guestPath);
        String name = (targetName == null || targetName.trim().isEmpty())
                ? src.getName() : sanitizeName(targetName.trim());
        if (name.isEmpty()) name = "export.bin";
        File target = uniqueTarget(exportDir(), name);
        copyFile(src, target);
        return target;
    }

    /** Zip a guest directory into {@code Download/FreehandBox/exports/}. */
    public static File exportFolderZip(Context ctx, String guestPath, String zipName)
            throws IOException {
        if (!hasAllFilesAccess(ctx)) throw new IOException("all_files_access_not_granted");
        File src = resolveGuest(ctx, guestPath);
        if (!src.isDirectory()) throw new IOException("not a directory: " + guestPath);
        String name = (zipName == null || zipName.trim().isEmpty())
                ? src.getName() + ".zip" : sanitizeName(zipName.trim());
        if (!name.toLowerCase().endsWith(".zip")) name += ".zip";
        File exports = new File(exportDir(), "exports");
        File target = uniqueTarget(exports, name);
        zipTree(src, target);
        return target;
    }

    /** Strip path separators and control characters from a user-supplied name. */
    private static String sanitizeName(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || c < 0x20) sb.append('_');
            else sb.append(c);
        }
        String s = sb.toString().trim();
        if (s.length() > 200) s = s.substring(0, 200);
        return s;
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(src));
             BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(dst))) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    /**
     * Zip a directory tree. Symlinks are skipped on purpose: following them
     * could escape the guest home or create cycles. The archive uses paths
     * relative to the directory being exported.
     */
    private static void zipTree(File srcDir, File zipFile) throws IOException {
        File root = srcDir.getCanonicalFile();
        Set<String> visited = new HashSet<>();
        try (ZipOutputStream zos = new ZipOutputStream(
                new BufferedOutputStream(new FileOutputStream(zipFile)))) {
            zipDir(root, root, zos, visited);
        }
    }

    private static void zipDir(File root, File dir, ZipOutputStream zos, Set<String> visited)
            throws IOException {
        String canon = dir.getCanonicalPath();
        if (!visited.add(canon)) return;          // cycle guard
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            File canonChild = child.getCanonicalFile();
            String rootPath = root.getPath();
            String childPath = canonChild.getPath();
            if (!childPath.equals(rootPath)
                    && !childPath.startsWith(rootPath + File.separator)) {
                continue;                          // symlink escaping the tree
            }
            if (child.isDirectory()) {
                zipDir(root, child, zos, visited);
            } else if (child.isFile()) {
                String rel = root.toURI().relativize(child.toURI()).getPath();
                if (rel.isEmpty()) continue;
                ZipEntry entry = new ZipEntry(rel);
                zos.putNextEntry(entry);
                try (FileInputStream fis = new FileInputStream(child)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = fis.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
            }
        }
    }
}
