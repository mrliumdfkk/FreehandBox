package com.msr.freehandbox;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Boots a proot Linux userspace from bundled assets and shows Freehand's web
 * UI in a WebView. The agent itself (python + bash) runs inside proot.
 *
 * The Activity is deliberately thin: the proot+freehand server is owned by
 * ServerService (a foreground service) through ServerController's process-wide
 * singleton. The service keeps the server -- and the statics -- alive while the
 * app is backgrounded, so a relaunch reuses the live server instead of the old
 * white-screen re-boot. This Activity only shows the branded splash while the
 * server comes up and swaps in the WebView once ServerController has an address.
 */
public class MainActivity extends Activity {
    private WebView web;
    private TextView status;
    private Button retry;

    private ValueCallback<Uri[]> fileCallback;

    private static final int FILE_CHOOSER_REQUEST = 1001;

    /**
     * Installed once per Freehand page load. It turns a click on an external
     * link into a call to the Android bridge, which opens the in-app browser.
     * Doing this in JS avoids relying on WebView's target="_blank"
     * onCreateWindow callback, which newer WebView versions no longer fire
     * reliably for rel="noopener" links. Localhost links and downloads are
     * left alone.
     */
    private static final String LINK_HOOK_JS =
        "(function(){if(window.__fhLinkHook)return;window.__fhLinkHook=1;"
        + "document.addEventListener('click',function(e){"
        + "if(e.defaultPrevented||e.button!==0||e.metaKey||e.ctrlKey||e.shiftKey||e.altKey)return;"
        + "var a=e.target&&e.target.closest?e.target.closest('a[href]'):null;"
        + "if(!a||a.hasAttribute('download'))return;"
        + "var h=a.href||'';if(!/^https?:/i.test(h))return;"
        + "try{var u=new URL(h);if(u.hostname==='127.0.0.1'||u.hostname==='localhost')return;}catch(_){return;}"
        + "if(window.Android&&window.Android.openBrowserUrl){"
        + "e.preventDefault();e.stopPropagation();window.Android.openBrowserUrl(h);}"
        + "},true);})();";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // First launch: no rootfs yet. The wizard downloads and installs it,
        // then configures a model before this Activity ever starts a server.
        if (!ServerController.isRootfsReady(this)) {
            startActivity(new Intent(this, SetupActivity.class));
            finish();
            return;
        }

        // Do not show the boot screen yet. The service normally keeps the
        // server alive, so most relaunches can skip it entirely; the probe
        // below decides between "show the page now" and "show the splash while
        // the server starts". A real cold boot still gets the branded splash.
        // Register the Shizuku client listeners at app start so the binder is
        // captured as soon as Shizuku's provider hands it over -- this is what
        // makes FreehandBox eligible to appear in Shizuku's authorization list.
        ShizukuManager.get().init(this);

        // Expose WebView's Chrome DevTools endpoint so the Freehand agent (in
        // proot) can drive the in-app browser over CDP instead of bundling
        // Playwright/Chromium (which cannot run on Alpine/musl). This creates
        // the abstract socket `webview_devtools_remote_<pid>`; the guest scans
        // /proc/net/unix for it. It is the standard WebView debugging switch,
        // not an auth bypass; other apps on the device could also reach that
        // socket, so this is a deliberate capability trade-off (plan A).
        WebView.setWebContentsDebuggingEnabled(true);

        // Foreground service keeps the server (and its state) alive in the
        // background; start it from the Activity so it stays in the foreground.
        Intent svc = new Intent(this, ServerService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }

        // The service normally keeps the server alive, so most relaunches can
        // skip the "starting the server" screen entirely. Probe in the
        // background first (never on the UI thread); only a real cold boot
        // goes through the splash + BootTask path.
        new Thread(new WarmStartCheck(this)).start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // A stopped window can be resumed before Chromium has produced its next
        // composited frame. Nudge the renderer and the view hierarchy instead of
        // waiting for the user's first tap to make the existing page visible.
        if (web != null) {
            web.onResume();
            repaintWeb();
        }
        // If the server died while we were away (system reclaimed memory, or a
        // forced reboot of the guest), bring it back and reload. Normally the
        // service keeps it alive, so this is a fallback.
        if (web != null && !ServerController.isAlive()) {
            web = null;
            setContentView(R.layout.activity_main);
            status = findViewById(R.id.status);
            retry = findViewById(R.id.retry);
            retry.setOnClickListener(new RetryClick(this));
            new Thread(new BootTask(this)).start();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // Some WebView builds resume JavaScript after the Activity's first
        // resumed frame. Repainting when the window actually gains focus covers
        // that gap without reloading the page or losing an unsent draft.
        if (hasFocus && web != null) {
            web.onResume();
            repaintWeb();
        }
    }

    /** Reattach the existing page so Android recreates its drawing surface. */
    private void repaintWeb() {
        web.setVisibility(View.VISIBLE);
        web.requestLayout();
        web.invalidate();
        final WebView target = web;
        final ViewGroup host = (target.getParent() instanceof ViewGroup)
                ? (ViewGroup) target.getParent() : null;
        if (host != null) {
            host.removeView(target);
            host.addView(target, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        target.postDelayed(new RepaintWeb(target), 120);
    }

    private static final class RepaintWeb implements Runnable {
        private final WebView web;
        RepaintWeb(WebView web) { this.web = web; }
        @Override public void run() {
            web.requestLayout();
            web.invalidate();
        }
    }

    /** Show the WebView pointed at the (reused or freshly booted) server. */
    private void showWeb(String url) {
        if (isFinishing()) return;
        // The conversation fills a host frame; a small floating button above it opens
        // the in-app browser, so the browser has a visible entry independent of links.
        setContentView(R.layout.activity_web);
        ViewGroup host = findViewById(R.id.web_host);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        // Let window.open and target=_blank flow through the client below, so every
        // external link the conversation taps opens in the in-app browser instead of
        // overwriting this conversation view.
        web.getSettings().setSupportMultipleWindows(true);
        // target="_blank" links are opened by the page's own JS hook below; also
        // allow script-opened windows so older WebView builds keep working.
        web.getSettings().setJavaScriptCanOpenWindowsAutomatically(true);
        web.setWebViewClient(new FreehandWebClient(this));
        web.setWebChromeClient(new FreehandChromeClient(this));
        // Freehand's file menu "Download" is an <a download> pointing at the local
        // server's /api/sessions/<sid>/download endpoint. Without a DownloadListener
        // the WebView silently ignores it; this saves the response into the phone's
        // Download/FreehandBox directory instead.
        web.setDownloadListener(new FreehandDownloadListener(this));
        host.addView(web, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // The browser and privilege entries are not native buttons any more -- they
        // live inside the Freehand web top bar and call back into this bridge. The
        // name "Android" is what window.Android resolves to in app.js; addJavascriptInterface
        // exposes these @JavascriptInterface methods to the page's JS.
        web.addJavascriptInterface(new AndroidBridge(this), "Android");
        // The startup folder is resolved inside Freehand's own web code (app.js
        // start()): with no desktop bridge it falls back to the server's launch
        // directory, which is /root -- upstream behaviour, and what keeps the
        // files already in the guest home visible. Do not append a URL flag
        // here -- the upstream page never reads one.
        web.loadUrl(url);
    }

    /**
     * JS bridge the Freehand web top bar calls when its browser / privilege
     * buttons are tapped (see index.html .head-tools and app.js window.Android).
     * Static (named nested class): this build's D8 crashes desugaring non-static
     * inner classes carrying javac 21's NestHost attribute. The @JavascriptInterface
     * methods run on a WebView binder thread, not the UI thread; startActivity is
     * safe there. The page only reaches this bridge if it is the conversation we
     * loaded, so no external page can trigger these -- the WebViewClient keeps
     * external links in the browser.
     */
    private static final class AndroidBridge {
        /** Open the in-app browser on a blank tab. */
        @android.webkit.JavascriptInterface
        public void openBrowser() {
            MainActivity host = activity.get();
            if (host == null) return;
            Intent i = new Intent(host, BrowserActivity.class);
            // REORDER_TO_FRONT brings the browser that is already running back
            // to the front instead of starting a second one: a minimized
            // browser keeps its pages (and any automation on them) alive.
            i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            host.startActivity(i);
        }

        /** Open the in-app browser on a specific URL (chat links call this). */
        @android.webkit.JavascriptInterface
        public void openBrowserUrl(String url) {
            MainActivity host = activity.get();
            if (host == null || url == null || url.isEmpty()) return;
            Intent i = new Intent(host, BrowserActivity.class);
            i.putExtra(BrowserActivity.EXTRA_URL, url);
            // Reuse a running browser instead of stacking a second activity.
            i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            host.startActivity(i);
        }

        /** Open the privilege status page. */
        @android.webkit.JavascriptInterface
        public void openPrivileges() {
            MainActivity host = activity.get();
            if (host != null) host.startActivity(new Intent(host, PrivilegeActivity.class));
        }

        /** Weak ref to the owning Activity: a static class must not pin it. */
        private final java.lang.ref.WeakReference<MainActivity> activity;
        AndroidBridge(MainActivity activity) { this.activity = new java.lang.ref.WeakReference<>(activity); }
    }

    /** Show a failed boot with the reason and a Retry button (no eternal white screen). */
    private void showError(String message) {
        if (isFinishing()) return;
        if (status != null) status.setText(message);
        if (retry != null) retry.setVisibility(View.VISIBLE);
    }

    /**
     * Saves a WebView download into the phone-visible {@code Download/FreehandBox}
     * directory. Freehand's file menu “Download” is exactly this path: an
     * {@code <a download>} to the local server's
     * {@code /api/sessions/<sid>/download?path=...}. It carries the session
     * cookie, so the request header is copied from {@link CookieManager}.
     *
     * <p>DownloadManager does the transfer in the system process, so this works
     * even before the user grants “All files access”; the directory is created
     * by the system on first use.
     *
     * <p>Named static class (D8 NestHost constraint).
     */
    private static final class FreehandDownloadListener implements DownloadListener {
        private final MainActivity activity;
        FreehandDownloadListener(MainActivity activity) { this.activity = activity; }

        @Override
        public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                    String mimetype, long contentLength) {
            MainActivity host = activity;
            if (host == null || host.isFinishing()) return;
            try {
                String name = pickName(url, contentDisposition, mimetype);
                name = name.replace('/', '_').replace('\\', '_');
                DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                // Prefer a MIME derived from the real extension over a generic
                // application/octet-stream, which some DownloadManager builds map
                // to a ".bin" suffix.
                String ext = android.webkit.MimeTypeMap.getFileExtensionFromUrl(name);
                String guessed = ext == null || ext.isEmpty() ? null
                        : android.webkit.MimeTypeMap.getSingleton()
                            .getMimeTypeFromExtension(ext.toLowerCase());
                if (guessed != null) req.setMimeType(guessed);
                else if (mimetype != null && !mimetype.isEmpty()) req.setMimeType(mimetype);
                req.setTitle(name);
                req.setDescription("FreehandBox");
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null && !cookie.isEmpty()) {
                    req.addRequestHeader("Cookie", cookie);
                }
                if (userAgent != null && !userAgent.isEmpty()) {
                    req.addRequestHeader("User-Agent", userAgent);
                }
                req.setNotificationVisibility(
                        DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                req.setDestinationInExternalPublicDir(
                        Environment.DIRECTORY_DOWNLOADS, "FreehandBox/" + name);
                DownloadManager dm = (DownloadManager)
                        host.getSystemService(Context.DOWNLOAD_SERVICE);
                if (dm == null) throw new IllegalStateException("no DownloadManager");
                dm.enqueue(req);
                Toast.makeText(host, "保存到 Download/FreehandBox/" + name,
                        Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(host, "下载失败: " + e.getMessage(),
                        Toast.LENGTH_LONG).show();
            }
        }

        /**
         * Best filename for a Freehand download. The URL is
         * {@code /api/sessions/<sid>/download?path=/root/name.png}, so the
         * {@code path} query parameter carries the real filename (and its
         * extension) even when WebView hands us a weak or RFC 5987-encoded
         * Content-Disposition. Fallbacks: filename* / filename / quoted
         * filename, then URLUtil, then a generic name.
         */
        private static String pickName(String url, String contentDisposition, String mimetype) {
            String name = null;
            try {
                String p = Uri.parse(url).getQueryParameter("path");
                if (p != null && !p.isEmpty()) {
                    int slash = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
                    name = slash >= 0 ? p.substring(slash + 1) : p;
                }
            } catch (Exception ignored) {
                // fall through to the header / URL heuristics
            }
            if (name == null || name.isEmpty()) name = fromDisposition(contentDisposition);
            if (name == null || name.isEmpty()) {
                name = URLUtil.guessFileName(url, contentDisposition, mimetype);
            }
            if (name == null || name.trim().isEmpty()) name = "freehand-download";
            return name;
        }

        /** Decode RFC 5987 {@code filename*=UTF-8''...} or plain/quotd filename. */
        private static String fromDisposition(String cd) {
            if (cd == null || cd.isEmpty()) return null;
            java.util.regex.Pattern star = java.util.regex.Pattern.compile(
                    "filename\\*\\s*=\\s*UTF-8''([^;]+)",
                    java.util.regex.Pattern.CASE_INSENSITIVE);
            java.util.regex.Matcher m = star.matcher(cd);
            if (m.find()) {
                try {
                    return java.net.URLDecoder.decode(m.group(1), "UTF-8");
                } catch (Exception ignored) {
                    // fall through
                }
            }
            java.util.regex.Pattern quoted = java.util.regex.Pattern.compile(
                    "filename\\s*=\\s*\"([^\"]*)\"",
                    java.util.regex.Pattern.CASE_INSENSITIVE);
            m = quoted.matcher(cd);
            if (m.find()) return m.group(1);
            java.util.regex.Pattern bare = java.util.regex.Pattern.compile(
                    "filename\\s*=\\s*([^;]+)",
                    java.util.regex.Pattern.CASE_INSENSITIVE);
            m = bare.matcher(cd);
            if (m.find()) return m.group(1).trim();
            return null;
        }
    }

    /**
     * Captures the URL a window.open / target=_blank was trying to open and sends it
     * to the in-app browser, then destroys the throwaway probe WebView that carried
     * the load. Returning true cancels the load so the conversation page is untouched.
     * A named static class (D8 NestHost constraint).
     */
    private static final class WindowCapture extends WebViewClient {
        private final MainActivity activity;
        private final WebView probe;

        WindowCapture(MainActivity activity, WebView probe) {
            this.activity = activity;
            this.probe = probe;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
            return capture(request.getUrl() == null ? null : request.getUrl().toString());
        }

        @SuppressWarnings("deprecation")
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            return capture(url);
        }

        private boolean capture(String url) {
            if (url == null) return true;
            Intent b = new Intent(activity, BrowserActivity.class);
            b.putExtra(BrowserActivity.EXTRA_URL, url);
            activity.startActivity(b);
            probe.post(new DestroyProbe(probe));
            return true;
        }
    }

    /** Destroys the window.open probe WebView on the UI thread once its URL is captured. */
    private static final class DestroyProbe implements Runnable {
        private final WebView probe;
        DestroyProbe(WebView probe) { this.probe = probe; }
        @Override public void run() { probe.destroy(); }
    }

    /**
     * The hardware/gesture back button. In-app navigation first: the WebView
     * keeps a history as Freehand opens links (release pages, docs) inside the
     * conversation. Without this, a back press finished the Activity straight
     * to the launcher -- the only way out of an opened web page was to close
     * the app. When there is nothing left to go back to in the WebView, finish
     * as usual.
     */
    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    /**
     * Routes navigation: Freehand's own server (localhost) stays in this conversation
     * WebView; every other http/https link opens in the in-app browser activity, so a
     * tapped web page no longer overwrites the conversation. Without this hook the
     * WebView loads external links in place, hiding the conversation behind them.
     * A named static class (see the note below).
     */
    private static final class FreehandWebClient extends WebViewClient {
        private final MainActivity activity;

        FreehandWebClient(MainActivity activity) { this.activity = activity; }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
            return route(activity, request.getUrl());
        }

        @SuppressWarnings("deprecation")
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            return route(activity, android.net.Uri.parse(url));
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            // Install the link hook on each Freehand page. It is idempotent
            // (window.__fhLinkHook), so SPA navigations do not stack handlers.
            view.evaluateJavascript(LINK_HOOK_JS, null);
        }

        /** True if the URL was sent to the browser and the WebView should not load it. */
        private static boolean route(MainActivity activity, android.net.Uri uri) {
            if (uri == null) return false;
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
            if (!"http".equals(scheme) && !"https".equals(scheme)) return false;  // mailto, intent, etc.: let the system deal
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
            if ("127.0.0.1".equals(host) || "localhost".equals(host)) return false;  // Freehand's own server
            Intent b = new Intent(activity, BrowserActivity.class);
            b.putExtra(BrowserActivity.EXTRA_URL, uri.toString());
            activity.startActivity(b);
            return true;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != FILE_CHOOSER_REQUEST || fileCallback == null) return;
        ValueCallback<Uri[]> callback = fileCallback;
        fileCallback = null;

        Uri[] uris = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
        if (uris == null || uris.length == 0) {
            callback.onReceiveValue(null);
            return;
        }

        // Freehand's web UI only accepts images/text as message attachments;
        // a phone content:// URI has no desktop-style local path, so archives
        // and other binaries are rejected with "Requires a local file path".
        // Import every picked file into the guest home instead and reference it
        // with @path in the composer, where Freehand's agent can open it.
        final java.util.List<String> refs = new java.util.ArrayList<>();
        for (Uri uri : uris) {
            String ref = importToGuest(uri);
            if (ref != null) refs.add(ref);
        }
        callback.onReceiveValue(null);        // never hand content:// to the web page

        if (!refs.isEmpty()) {
            insertPaths(refs);
            String msg = refs.size() == 1
                    ? "已导入 " + refs.get(0)
                    : "已导入 " + refs.size() + " 个文件到 /root/imports";
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, "导入失败", Toast.LENGTH_LONG).show();
        }
    }

    /** Copy a content:// (or file://) pick into the guest's /root/imports and
     *  return the guest-side @path. Never trust the supplied display name:
     *  strip separators so a malicious provider cannot escape the directory. */
    private String importToGuest(Uri uri) {
        String name = displayName(uri);
        if (name == null || name.trim().isEmpty()) name = "import-" + System.currentTimeMillis();
        name = new File(name).getName().replace('/', '_').replace('\\', '_');
        File dir = new File(getFilesDir(), "rootfs/root/imports");
        if (!dir.isDirectory() && !dir.mkdirs()) return null;
        File dst = uniqueFile(dir, name);
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(dst)) {
            if (in == null) return null;
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return "/root/imports/" + dst.getName();
        } catch (Exception e) {
            dst.delete();
            return null;
        }
    }

    private String displayName(Uri uri) {
        if ("file".equals(uri.getScheme())) return uri.getLastPathSegment();
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {}
        return uri.getLastPathSegment();
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; i < 1000; i++) {
            f = new File(dir, base + "-" + i + ext);
            if (!f.exists()) return f;
        }
        return new File(dir, "import-" + System.nanoTime() + ext);
    }

    /** Insert guest paths into the Freehand composer, at the caret, quoted
     *  when they contain whitespace (the same rule as the web UI's insertPaths). */
    private void insertPaths(final java.util.List<String> paths) {
        if (web == null || paths.isEmpty()) return;
        StringBuilder arr = new StringBuilder("[");
        for (int i = 0; i < paths.size(); i++) {
            if (i > 0) arr.append(',');
            arr.append(org.json.JSONObject.quote(paths.get(i)));
        }
        arr.append(']');
        String js = "(function(){var p=" + arr + ",e=document.getElementById('input');"
                + "if(!e)return;var at=e.selectionStart==null?e.value.length:e.selectionStart;"
                + "var before=e.value.slice(0,at),after=e.value.slice(e.selectionEnd==null?at:e.selectionEnd);"
                + "var names=p.map(function(s){return s.indexOf(' ')>=0?JSON.stringify(s):s;});"
                + "var text=names.join(' ');var pad=before&&!/\\s$/.test(before)?' ':'';"
                + "var ins=pad+text+(after.startsWith(' ')?'':' ');"
                + "e.value=before+ins+after;e.focus();e.setSelectionRange(before.length+ins.length,before.length+ins.length);"
                + "e.dispatchEvent(new Event('input',{bubbles:true}));})()";
        web.evaluateJavascript(js, null);
    }

    @Override
    protected void onDestroy() {
        cancelFileChooser();
        if (web != null) {
            ViewGroup parent = (web.getParent() instanceof ViewGroup)
                    ? (ViewGroup) web.getParent() : null;
            if (parent != null) parent.removeView(web);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    /**
     * A named (not anonymous) WebChromeClient: this build's D8 crashes with an
     * internal NullPointerException when desugaring an anonymous inner class
     * carrying javac 21's NestHost attribute. A static nested class avoids it.
     * It bridges the web page's hidden <input type="file"> to Android's document
     * picker -- without this the Freehand composer's "+" (attach) button does
     * nothing, because the WebView has no default file chooser.
     */
    private static final class FreehandChromeClient extends WebChromeClient {
        private final MainActivity activity;

        FreehandChromeClient(MainActivity activity) {
            this.activity = activity;
        }

        /**
         * window.open(url, "_blank") and target="_blank" links land here when the
         * WebView allows multiple windows (see showWeb). The new window's URL isn't
         * handed to us directly; instead the platform asks this transport's WebView
         * to load it. We hand back a throwaway probe whose client routes the URL to
         * the in-app browser and cancels the actual load, so the conversation page
         * stays put and the link opens in BrowserActivity. The probe is discarded
         * once the URL has been captured.
         */
        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture,
                android.os.Message resultMsg) {
            if (!isUserGesture || resultMsg == null) return false;
            WebView probe = new WebView(activity);
            probe.setWebViewClient(new WindowCapture(activity, probe));
            ((WebView.WebViewTransport) resultMsg.obj).setWebView(probe);
            return true;
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                FileChooserParams params) {
            MainActivity host = activity;
            host.cancelFileChooser();
            host.fileCallback = callback;
            try {
                host.startActivityForResult(params.createIntent(), FILE_CHOOSER_REQUEST);
            } catch (Exception e) {
                host.fileCallback = null;
                callback.onReceiveValue(null);
                return false;
            }
            return true;
        }
    }

    /** Drop a pending file-chooser request so a new one can be issued. */
    private void cancelFileChooser() {
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
    }

    /**
     * Warm-start shortcut. A relaunch after a brief backgrounding usually finds
     * the foreground service's server still answering, and then there is no
     * reason to show the "starting the server" screen at all: the page is
     * swapped in directly. If the server is gone (true cold start, or the
     * system killed the process), fall back to the normal boot path. Runs off
     * the UI thread because it performs one short HTTP probe.
     */
    private static final class WarmStartCheck implements Runnable {
        private final MainActivity activity;

        WarmStartCheck(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void run() {
            final String url = ServerController.getServerUrl();
            if (url != null && ServerController.isServerUp()) {
                activity.runOnUiThread(new ShowWeb(activity, url));
            } else {
                activity.runOnUiThread(new ColdStart(activity));
            }
        }
    }

    /** Install the branded boot screen, then start the (slow) server boot. */
    private static final class ColdStart implements Runnable {
        private final MainActivity activity;

        ColdStart(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void run() {
            if (activity.isFinishing()) return;
            activity.setContentView(R.layout.activity_main);
            activity.status = activity.findViewById(R.id.status);
            activity.retry = activity.findViewById(R.id.retry);
            activity.retry.setOnClickListener(new RetryClick(activity));
            new Thread(new BootTask(activity)).start();
        }
    }

    /** Waits for ServerController to hand over the address, then swaps in the WebView. */
    private static final class BootTask implements Runnable {
        private final MainActivity activity;

        BootTask(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void run() {
            try {
                String url = ServerController.ensureServer(activity.getApplicationContext());
                activity.runOnUiThread(new ShowWeb(activity, url));
            } catch (final Exception e) {
                activity.runOnUiThread(new ShowError(activity, e));
            }
        }
    }

    /** Named static (D8-safe) UI post: swap the splash for the WebView. */
    private static final class ShowWeb implements Runnable {
        private final MainActivity activity;
        private final String url;

        ShowWeb(MainActivity activity, String url) {
            this.activity = activity;
            this.url = url;
        }

        @Override
        public void run() {
            activity.showWeb(url);
        }
    }

    /** Named static (D8-safe) UI post: surface a boot failure instead of hanging. */
    private static final class ShowError implements Runnable {
        private final MainActivity activity;
        private final Exception e;

        ShowError(MainActivity activity, Exception e) {
            this.activity = activity;
            this.e = e;
        }

        @Override
        public void run() {
            activity.showError("Failed to start:\n" + e.getMessage());
        }
    }

    /** Retry button re-runs the boot. */
    private static final class RetryClick implements View.OnClickListener {
        private final MainActivity activity;

        RetryClick(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void onClick(View v) {
            if (activity.status != null) activity.status.setText(R.string.loading);
            if (activity.retry != null) activity.retry.setVisibility(View.GONE);
            new Thread(new BootTask(activity)).start();
        }
    }
}
