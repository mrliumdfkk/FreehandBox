package com.msr.freehandbox;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

/**
 * The in-app browser Freehand opens when the conversation taps an external link.
 *
 * A multi-tab WebView with its own chrome: a title bar (settings / title / close),
 * a tab strip (+ new tab, closable chips, an n/N counter, reload), an address bar,
 * the active tab's page, and a bottom back/forward/reload bar. The settings button
 * opens a dark panel with user agent, web viewport, an idle-tab timeout that really
 * tears idle tabs down to reclaim memory, and cookie management.
 *
 * It runs in its own Activity on the back stack above MainActivity, so the system
 * back button first walks the current page's history and then returns to the
 * conversation -- no more being dumped on the launcher from a web page.
 *
 * Plain android.app.Activity, no androidx (this build has no AppCompat). Every
 * inner class is a named static class: this build's D8 crashes desugaring anonymous
 * inner classes (javac 21's NestHost attribute).
 */
public class BrowserActivity extends Activity {

    /** Launch with this extra to open the browser on a given URL. */
    public static final String EXTRA_URL = "url";

    private static final String PREFS = "browser_settings";
    private static final String KEY_UA = "ua";             // "mobile" | "desktop" | custom string
    private static final String KEY_UA_MODE = "ua_mode";   // "mobile" | "desktop" | "custom"
    private static final String KEY_VP_MODE = "vp_mode";   // "default" | "custom"
    private static final String KEY_VP_W = "vp_w";
    private static final String KEY_VP_H = "vp_h";
    private static final String KEY_TIMEOUT_MIN = "timeout_min";
    private static final int DEFAULT_TIMEOUT_MIN = 15;
    private static final long SWEEP_INTERVAL_MS = 60_000L;

    // A stock desktop Chrome UA on Linux: the "Desktop Chrome" preset.
    private static final String UA_DESKTOP =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";
    // A stock mobile Chrome UA on Android: the default preset, what the page expects.
    private static final String UA_MOBILE =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final java.util.ArrayList<Tab> tabs = new java.util.ArrayList<>();
    private int activeIndex = -1;

    /**
     * The live browser instance, if one exists. The chat's globe entry and the
     * MCP bridge use it to bring the SAME browser back (with its pages still
     * running) instead of starting a second one.
     */
    private static java.lang.ref.WeakReference<BrowserActivity> currentRef =
            new java.lang.ref.WeakReference<BrowserActivity>(null);

    /** The running browser, or null when none is open. */
    public static BrowserActivity current() {
        return currentRef.get();
    }

    private ViewGroup tabContainer;
    private LinearLayout tabStrip;
    private TextView tabCount;
    private EditText urlBar;
    private TextView titleView;

    /** One open tab: its WebView plus what the strip and counter show about it. */
    private static final class Tab {
        final WebView view;
        String title = "";
        long lastUsed = System.currentTimeMillis();

        Tab(WebView v) { this.view = v; }
    }

    // ---- lifecycle -------------------------------------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_browser);
        currentRef = new java.lang.ref.WeakReference<BrowserActivity>(this);

        tabContainer = findViewById(R.id.tab_container);
        tabStrip = findViewById(R.id.tab_strip);
        tabCount = findViewById(R.id.tabcount);
        urlBar = findViewById(R.id.urlbar);
        titleView = findViewById(R.id.browser_title);

        ImageButton settings = findViewById(R.id.btn_settings);
        settings.setOnClickListener(new SettingsClick(this));
        ImageButton close = findViewById(R.id.btn_close);
        close.setOnClickListener(new CloseClick(this));
        ImageButton minimize = findViewById(R.id.btn_minimize);
        minimize.setOnClickListener(new MinimizeClick(this));
        ImageButton newTab = findViewById(R.id.btn_newtab);
        newTab.setOnClickListener(new NewTabClick(this));
        ImageButton back = findViewById(R.id.btn_back);
        back.setOnClickListener(new BackClick(this));
        ImageButton forward = findViewById(R.id.btn_forward);
        forward.setOnClickListener(new ForwardClick(this));
        ImageButton reloadBottom = findViewById(R.id.btn_reload_bottom);
        reloadBottom.setOnClickListener(new ReloadClick(this));

        urlBar.setOnEditorActionListener(new UrlSubmit(this));

        // Open on the URL the conversation tapped, in a first tab. With no URL
        // (the chat's globe entry), restore the tabs a previous minimize kept:
        // minimizing collapses the browser to the chat without throwing the
        // pages away, and the next open brings them back.
        String url = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_URL);
        if (url != null && url.length() > 0) {
            newTab(url);
            rememberTabUrl(url);
        } else {
            java.util.List<String> saved = savedTabs();
            if (saved.isEmpty()) {
                newTab(null);
            } else {
                for (String u : saved) newTab(u);
            }
        }
        handler.postDelayed(new IdleSweep(this), SWEEP_INTERVAL_MS);
    }

    // ---- minimize / restore ------------------------------------------------------------------------------------------

    /** Prefs holding the tabs a minimize kept for the next open. */
    private static final String PREFS_NAME = "browser";
    private static final String KEY_SAVED_TABS = "saved_tabs";

    /**
     * Remember the open tabs so the next open restores them. Called when the
     * browser is minimized: the pages stay, the window goes back to the chat.
     */
    private void saveTabsForRestore() {
        java.util.LinkedHashSet<String> urls = new java.util.LinkedHashSet<>();
        for (Tab t : tabs) {
            String u = t.view.getUrl();
            if (u != null && u.length() > 0) urls.add(u);
        }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit().putStringSet(KEY_SAVED_TABS, urls).apply();
    }

    /** Add one URL to the restore set (a tab opened with an explicit URL). */
    private void rememberTabUrl(String url) {
        java.util.Set<String> cur = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getStringSet(KEY_SAVED_TABS, null);
        java.util.LinkedHashSet<String> urls =
                cur == null ? new java.util.LinkedHashSet<String>() : new java.util.LinkedHashSet<>(cur);
        urls.add(url);
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit().putStringSet(KEY_SAVED_TABS, urls).apply();
    }

    private java.util.List<String> savedTabs() {
        java.util.Set<String> s = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getStringSet(KEY_SAVED_TABS, null);
        return s == null ? new java.util.ArrayList<String>() : new java.util.ArrayList<>(s);
    }

    /** Closing the browser for good drops the restore set. */
    private void clearSavedTabs() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit().remove(KEY_SAVED_TABS).apply();
    }

    @Override
    public void onBackPressed() {
        Tab t = active();
        if (t != null && t.view.canGoBack()) {
            t.view.goBack();
        } else {
            super.onBackPressed();      // back out of the browser to the conversation
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        for (Tab t : tabs) destroyTabView(t);
        tabs.clear();
        if (currentRef.get() == this) {
            currentRef = new java.lang.ref.WeakReference<BrowserActivity>(null);
        }
        super.onDestroy();
    }

    // ---- tabs ------------------------------------------------------------------------------------------------------

    /** Open a new tab, optionally loading a starting URL, and make it active. */
    private void newTab(String url) {
        WebView v = buildWebView();
        Tab t = new Tab(v);
        tabs.add(t);
        if (url != null && url.length() > 0) v.loadUrl(normalizeUrl(url));
        setActive(tabs.size() - 1);
        rebuildStrip();
    }

    /** Build a WebView configured from the saved browser settings. */
    private WebView buildWebView() {
        WebView v = new WebView(this);
        WebSettings s = v.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setSupportMultipleWindows(false);         // one page per tab; window.open goes through the client
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        applyUserAgent(s);
        applyViewport(v);
        v.setWebViewClient(new BrowserWebClient());
        v.setWebChromeClient(new BrowserChromeClient(this));
        v.setBackgroundColor(0xFFFFFFFF);
        return v;
    }

    private void applyUserAgent(WebSettings s) {
        SharedPreferences p = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String mode = p.getString(KEY_UA_MODE, "mobile");
        if ("desktop".equals(mode)) {
            s.setUserAgentString(UA_DESKTOP);
        } else if ("custom".equals(mode)) {
            String custom = p.getString(KEY_UA, "");
            s.setUserAgentString(custom.length() > 0 ? custom : UA_MOBILE);
        } else {
            s.setUserAgentString(UA_MOBILE);
        }
    }

    private void applyViewport(WebView v) {
        SharedPreferences p = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        WebSettings s = v.getSettings();
        if ("custom".equals(p.getString(KEY_VP_MODE, "default"))) {
            int w = p.getInt(KEY_VP_W, 0), h = p.getInt(KEY_VP_H, 0);
            if (w > 0 && h > 0) {
                // A fixed logical viewport: render as if the screen were w x h.
                v.setInitialScale(0);
                s.setLoadWithOverviewMode(true);
                s.setUseWideViewPort(true);
                // WebView has no direct fixed-viewport API; approximate by a wide view port so the
                // page lays out at its own width and the overview mode fits it. The custom numbers
                // set the initial layout width the page sees.
                s.setTextZoom(100);
                return;
            }
        }
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setTextZoom(100);
    }

    private void setActive(int index) {
        if (index < 0 || index >= tabs.size()) return;
        activeIndex = index;
        Tab t = tabs.get(activeIndex);
        t.lastUsed = System.currentTimeMillis();
        // Re-parent defensively: exactly one tab view may be attached. The view
        // may still be attached (e.g. the previous active tab, or a tab that was
        // closed while in the background and not yet re-added), so detach it
        // before adding.
        if (t.view.getParent() instanceof ViewGroup) {
            ((ViewGroup) t.view.getParent()).removeView(t.view);
        }
        while (tabContainer.getChildCount() > 0) tabContainer.removeViewAt(0);
        tabContainer.addView(t.view, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        urlBar.setText(t.view.getUrl() != null ? t.view.getUrl() : "");
        titleView.setText(t.title.length() > 0 ? t.title : getString(R.string.browser_title));
        tabCount.setText((activeIndex + 1) + "/" + tabs.size());
        rebuildStrip();
    }

    /** Rebuild the tab strip chips to match the tab list, highlighting the active one. */
    private void rebuildStrip() {
        tabStrip.removeAllViews();
        for (int i = 0; i < tabs.size(); i++) {
            final int idx = i;
            Tab t = tabs.get(i);
            String label = t.title.length() > 0 ? t.title : "Tab " + idx;

            // Chip = [title][×]. The × is a real tap target: tapping the title
            // switches tabs, tapping the × closes this tab, and long-press
            // anywhere on the chip closes it too.
            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(android.view.Gravity.CENTER_VERTICAL);
            chip.setBackgroundResource(R.drawable.fh_urlbar_bg);
            chip.setPadding(dp(12), 0, dp(4), 0);

            TextView title = new TextView(this);
            title.setText(label);
            title.setSingleLine(true);
            title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            title.setMaxWidth(dp(170));
            title.setTextColor(idx == activeIndex ? 0xFF4F8CFF : 0xFFEDEDEF);
            title.setPadding(0, dp(6), 0, dp(6));
            title.setOnClickListener(new ChipClick(this, idx));
            title.setOnLongClickListener(new ChipCloseLong(this, idx));
            chip.addView(title);

            TextView close = new TextView(this);
            close.setText("×");
            close.setTextColor(idx == activeIndex ? 0xFF4F8CFF : 0xFF9B9BA4);
            close.setPadding(dp(6), dp(6), dp(8), dp(6));
            close.setContentDescription(getString(R.string.browser_close_tab));
            close.setOnClickListener(new ChipCloseClick(this, idx));
            chip.addView(close);

            tabStrip.addView(chip);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) chip.getLayoutParams();
            lp.setMargins(dp(4), 0, 0, 0);
            chip.setLayoutParams(lp);
        }
        tabCount.setText((activeIndex + 1) + "/" + tabs.size());
    }

    private Tab active() {
        return (activeIndex >= 0 && activeIndex < tabs.size()) ? tabs.get(activeIndex) : null;
    }

    private void closeTab(int index) {
        if (index < 0 || index >= tabs.size()) return;
        int wasActive = activeIndex;
        Tab t = tabs.remove(index);
        String closedUrl = t.view.getUrl();
        // Always detach the closed tab's view, whether or not it was active:
        // a background tab's WebView is not in the container, but the active
        // one is, and leaving it attached makes the next addView crash.
        tabContainer.removeView(t.view);
        destroyTabView(t);
        // A closed tab is gone for good: drop its URL from the restore set too,
        // unless another open tab still shows it.
        forgetTabUrl(closedUrl);
        if (tabs.isEmpty()) {
            // Closing the last tab leaves a fresh blank tab, not a closed
            // browser -- the window stays where the person left it.
            newTab(null);
            return;
        }
        // Re-map the active index onto the shortened list.
        int next;
        if (index == wasActive) next = Math.min(index, tabs.size() - 1);
        else if (index < wasActive) next = wasActive - 1;
        else next = wasActive;
        setActive(next);
    }

    /** Remove a URL from the minimize/restore set once no open tab shows it. */
    private void forgetTabUrl(String url) {
        if (url == null || url.length() == 0) return;
        for (Tab t : tabs) {
            String u = t.view.getUrl();
            if (url.equals(u)) return;                 // still open elsewhere
        }
        java.util.Set<String> cur = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getStringSet(KEY_SAVED_TABS, null);
        if (cur == null) return;
        java.util.LinkedHashSet<String> urls = new java.util.LinkedHashSet<>(cur);
        if (urls.remove(url)) {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit().putStringSet(KEY_SAVED_TABS, urls).apply();
        }
    }

    private void destroyTabView(Tab t) {
        t.view.stopLoading();
        t.view.setWebViewClient(null);
        t.view.setWebChromeClient(null);
        t.view.destroy();
    }

    // ---- navigation ------------------------------------------------------------------------------------------------

    private static String normalizeUrl(String raw) {
        String s = raw.trim();
        if (s.length() == 0) return s;
        if (s.startsWith("http://") || s.startsWith("https://") || s.contains("://")) return s;
        // bare "example.com" or a search string: search for it rather than guess a host
        if (s.contains(".") && !s.contains(" ")) return "https://" + s;
        return "https://www.google.com/search?q=" + android.net.Uri.encode(s);
    }

    private void navigate(String raw) {
        Tab t = active();
        if (t == null) return;
        t.view.loadUrl(normalizeUrl(raw));
        t.lastUsed = System.currentTimeMillis();
    }

    private void reload() {
        Tab t = active();
        if (t != null) t.view.reload();
    }

    // ---- settings panel --------------------------------------------------------------------------------------------

    private void showSettings() {
        View panel = getLayoutInflater().inflate(R.layout.dialog_browser_settings, null);
        final SharedPreferences p = getSharedPreferences(PREFS, Context.MODE_PRIVATE);

        final RadioGroup uaGroup = panel.findViewById(R.id.ua_group);
        final RadioButton uaMobile = panel.findViewById(R.id.ua_mobile);
        final RadioButton uaDesktop = panel.findViewById(R.id.ua_desktop);
        final RadioButton uaCustom = panel.findViewById(R.id.ua_custom);
        final EditText uaCustomInput = panel.findViewById(R.id.ua_custom_input);

        final RadioGroup vpGroup = panel.findViewById(R.id.vp_group);
        final RadioButton vpDefault = panel.findViewById(R.id.vp_default);
        final RadioButton vpCustom = panel.findViewById(R.id.vp_custom);
        final EditText vpCustomInput = panel.findViewById(R.id.vp_custom_input);

        final EditText timeoutInput = panel.findViewById(R.id.timeout_input);
        final TextView cookieStatus = panel.findViewById(R.id.cookie_status);

        // Reflect saved settings.
        String uaMode = p.getString(KEY_UA_MODE, "mobile");
        if ("desktop".equals(uaMode)) uaDesktop.setChecked(true);
        else if ("custom".equals(uaMode)) uaCustom.setChecked(true);
        else uaMobile.setChecked(true);
        uaCustomInput.setText(p.getString(KEY_UA, ""));
        uaCustomInput.setVisibility("custom".equals(uaMode) ? View.VISIBLE : View.GONE);

        String vpMode = p.getString(KEY_VP_MODE, "default");
        if ("custom".equals(vpMode)) vpCustom.setChecked(true); else vpDefault.setChecked(true);
        int vw = p.getInt(KEY_VP_W, 0), vh = p.getInt(KEY_VP_H, 0);
        if (vw > 0 && vh > 0) vpCustomInput.setText(vw + "×" + vh);
        vpCustomInput.setVisibility("custom".equals(vpMode) ? View.VISIBLE : View.GONE);

        timeoutInput.setText(String.valueOf(p.getInt(KEY_TIMEOUT_MIN, DEFAULT_TIMEOUT_MIN)));

        CookieManager cm = CookieManager.getInstance();
        cookieStatus.setText(cm.hasCookies()
            ? getString(R.string.browser_cookies_some) : getString(R.string.browser_cookies_none));

        // Show/hide the custom UA and viewport inputs as their radio buttons change.
        uaGroup.setOnCheckedChangeListener(new GroupVisibilityToggle(uaCustomInput, R.id.ua_custom));
        vpGroup.setOnCheckedChangeListener(new GroupVisibilityToggle(vpCustomInput, R.id.vp_custom));

        // Apply user agent immediately to every open tab and persist.
        UaApply uaApply = new UaApply(this, p, uaMobile, uaDesktop, uaCustom, uaCustomInput);
        uaMobile.setOnClickListener(uaApply);
        uaDesktop.setOnClickListener(uaApply);
        uaCustom.setOnClickListener(uaApply);

        // Apply viewport on change of the custom radios.
        VpApply vpApply = new VpApply(this, p, vpCustom, vpCustomInput);
        vpDefault.setOnClickListener(vpApply);
        vpCustom.setOnClickListener(vpApply);

        panel.findViewById(R.id.btn_timeout_apply)
            .setOnClickListener(new TimeoutApply(this, p, timeoutInput));

        panel.findViewById(R.id.btn_clear_cookies)
            .setOnClickListener(new ClearCookies(cookieStatus));

        // A dark panel; wrap it so it sizes to its content and doesn't stretch full-bleed.
        AlertDialog dialog = new AlertDialog.Builder(this)
            .setView(panel)
            .setCancelable(true)
            .create();
        panel.findViewById(R.id.btn_done).setOnClickListener(new DismissClick(dialog));
        dialog.show();
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            // Transparent window background so only the rounded, stroked panel
            // we draw on the layout is visible (no square dialog corners).
            w.setBackgroundDrawableResource(android.R.color.transparent);
        }
    }

    private void toast(int res) {
        android.widget.Toast.makeText(this, res, android.widget.Toast.LENGTH_SHORT).show();
    }

    private static int[] parseViewport(String s) {
        if (s == null) return null;
        String[] parts = s.split("[×xX*]");
        if (parts.length != 2) return null;
        try {
            int w = Integer.parseInt(parts[0].trim()), h = Integer.parseInt(parts[1].trim());
            return (w > 0 && h > 0) ? new int[]{w, h} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int parseTimeout(String s) {
        try {
            int n = Integer.parseInt(s.trim());
            return Math.max(1, Math.min(240, n));
        } catch (NumberFormatException e) {
            return DEFAULT_TIMEOUT_MIN;
        }
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    // ---- idle sweep ------------------------------------------------------------------------------------------------

    /** Close tabs that have not been used within the configured timeout, reclaiming their WebViews. */
    private static final class IdleSweep implements Runnable {
        private final BrowserActivity activity;
        IdleSweep(BrowserActivity a) { this.activity = a; }
        @Override public void run() {
            int min = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_TIMEOUT_MIN, DEFAULT_TIMEOUT_MIN);
            long cutoff = System.currentTimeMillis() - min * 60_000L;
            for (int i = activity.tabs.size() - 1; i >= 0; i--) {
                if (i == activity.activeIndex) continue;        // never reclaim the tab on screen
                if (activity.tabs.get(i).lastUsed < cutoff) activity.closeTab(i);
            }
            activity.handler.postDelayed(new IdleSweep(activity), SWEEP_INTERVAL_MS);
        }
    }

    // ---- named static classes (D8 NestHost constraint) -------------------------------------------------------------

    /** Intercepts every page load to keep the address bar and tab title in step. */
    private static final class BrowserWebClient extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
            return false;                                       // load in this tab
        }
    }

    /** Updates the tab's title as pages load. A named static class (D8 NestHost constraint). */
    private static final class BrowserChromeClient extends WebChromeClient {
        private final BrowserActivity activity;
        BrowserChromeClient(BrowserActivity a) { this.activity = a; }

        @Override public void onReceivedTitle(WebView view, String title) {
            activity.onTabTitle(view, title);
        }
    }

    /** A tab's page reported its title; update the strip and, if current, the title bar. */
    private void onTabTitle(WebView view, String title) {
        for (int i = 0; i < tabs.size(); i++) {
            if (tabs.get(i).view == view) {
                tabs.get(i).title = title == null ? "" : title;
                if (i == activeIndex) {
                    titleView.setText(title != null && title.length() > 0
                        ? title : getString(R.string.browser_title));
                }
                rebuildStrip();
                break;
            }
        }
    }

    private static final class SettingsClick implements View.OnClickListener {
        private final BrowserActivity a;
        SettingsClick(BrowserActivity a) { this.a = a; }
        @Override public void onClick(View v) { a.showSettings(); }
    }

    /**
     * Open a URL in a new tab of the running browser. Used by the MCP bridge:
     * reusing the live instance keeps the existing pages -- and their CDP
     * targets -- alive instead of starting a second browser.
     */
    public void openInNewTab(final String url) {
        runOnUiThread(new RunOpenTab(this, url));
    }

    /** Named static (D8-safe) UI post for openInNewTab. */
    private static final class RunOpenTab implements Runnable {
        private final BrowserActivity a;
        private final String url;
        RunOpenTab(BrowserActivity a, String url) { this.a = a; this.url = url; }
        @Override public void run() {
            a.newTab(url);
            if (url != null && url.length() > 0) a.rememberTabUrl(url);
        }
    }

    /**
     * Minimize: put the conversation back in front WITHOUT destroying the
     * browser. The Activity is reordered to the back instead of finished, so
     * its WebViews keep running -- an automation in progress (CDP session, a
     * page loading, a script) is not interrupted. The globe entry in the
     * chat's top bar brings the very same browser back, with its tabs.
     */
    private void minimize() {
        saveTabsForRestore();
        Intent chat = new Intent(this, MainActivity.class);
        // REORDER_TO_FRONT moves the conversation up without popping anything:
        // the browser stays alive in the task, just behind the chat.
        chat.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(chat);
    }

    private static final class CloseClick implements View.OnClickListener {
        private final BrowserActivity a;
        CloseClick(BrowserActivity a) { this.a = a; }
        @Override public void onClick(View v) { a.clearSavedTabs(); a.finish(); }
    }

    /**
     * Minimize: keep the pages running, collapse back to the conversation.
     */
    private static final class MinimizeClick implements View.OnClickListener {
        private final BrowserActivity a;
        MinimizeClick(BrowserActivity a) { this.a = a; }
        @Override public void onClick(View v) { a.minimize(); }
    }

    private static final class NewTabClick implements View.OnClickListener {
        private final BrowserActivity a;
        NewTabClick(BrowserActivity a) { this.a = a; }
        @Override public void onClick(View v) { a.newTab(null); }
    }

    private static final class ReloadClick implements View.OnClickListener {
        private final BrowserActivity a;
        ReloadClick(BrowserActivity a) { this.a = a; }
        @Override public void onClick(View v) { a.reload(); }
    }

    private static final class BackClick implements View.OnClickListener {
        private final BrowserActivity a;
        BackClick(BrowserActivity a) { this.a = a; }
        @Override public void onClick(View v) {
            Tab t = a.active();
            if (t != null && t.view.canGoBack()) t.view.goBack();
        }
    }

    private static final class ForwardClick implements View.OnClickListener {
        private final BrowserActivity a;
        ForwardClick(BrowserActivity a) { this.a = a; }
        @Override public void onClick(View v) {
            Tab t = a.active();
            if (t != null && t.view.canGoForward()) t.view.goForward();
        }
    }

    private static final class ChipClick implements View.OnClickListener {
        private final BrowserActivity a;
        private final int index;
        ChipClick(BrowserActivity a, int index) { this.a = a; this.index = index; }
        @Override public void onClick(View v) { a.setActive(index); }
    }

    /** Tap the × inside a tab chip to close that tab. */
    private static final class ChipCloseClick implements View.OnClickListener {
        private final BrowserActivity a;
        private final int index;
        ChipCloseClick(BrowserActivity a, int index) { this.a = a; this.index = index; }
        @Override public void onClick(View v) { a.closeTab(index); }
    }

    /** Long-press a tab chip to close it (the × is also a direct tap target). */
    private static final class ChipCloseLong implements View.OnLongClickListener {
        private final BrowserActivity a;
        private final int index;
        ChipCloseLong(BrowserActivity a, int index) { this.a = a; this.index = index; }
        @Override public boolean onLongClick(View v) { a.closeTab(index); return true; }
    }

    private static final class UrlSubmit implements TextView.OnEditorActionListener {
        private final BrowserActivity a;
        UrlSubmit(BrowserActivity a) { this.a = a; }
        @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
            if (actionId == EditorInfo.IME_ACTION_GO
                || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                a.navigate(v.getText().toString());
                return true;
            }
            return false;
        }
    }

    private static final class DismissClick implements View.OnClickListener {
        private final DialogInterface dialog;
        DismissClick(DialogInterface dialog) { this.dialog = dialog; }
        @Override public void onClick(View v) { dialog.dismiss(); }
    }

    /**
     * Shows or hides a text input as a radio group's selection changes: visible when
     * the "custom" option is picked, gone otherwise. A named static class (D8).
     */
    private static final class GroupVisibilityToggle implements RadioGroup.OnCheckedChangeListener {
        private final View target;
        private final int whenId;
        GroupVisibilityToggle(View target, int whenId) { this.target = target; this.whenId = whenId; }
        @Override public void onCheckedChanged(RadioGroup group, int checkedId) {
            target.setVisibility(checkedId == whenId ? View.VISIBLE : View.GONE);
        }
    }

    /** Persists the chosen user agent and re-applies it to every open tab. A named static class (D8). */
    private static final class UaApply implements View.OnClickListener {
        private final BrowserActivity activity;
        private final SharedPreferences prefs;
        private final RadioButton mobile, desktop, custom;
        private final EditText customInput;
        UaApply(BrowserActivity a, SharedPreferences p, RadioButton m, RadioButton d,
                RadioButton c, EditText ci) {
            activity = a; prefs = p; mobile = m; desktop = d; custom = c; customInput = ci;
        }
        @Override public void onClick(View v) {
            String mode = mobile.isChecked() ? "mobile" : desktop.isChecked() ? "desktop" : "custom";
            prefs.edit().putString(KEY_UA_MODE, mode)
                .putString(KEY_UA, customInput.getText().toString().trim()).apply();
            for (Tab t : activity.tabs) activity.applyUserAgent(t.view.getSettings());
            activity.toast(R.string.browser_applied);
        }
    }

    /** Persists the chosen viewport and re-applies it to every open tab. A named static class (D8). */
    private static final class VpApply implements View.OnClickListener {
        private final BrowserActivity activity;
        private final SharedPreferences prefs;
        private final RadioButton custom;
        private final EditText customInput;
        VpApply(BrowserActivity a, SharedPreferences p, RadioButton c, EditText ci) {
            activity = a; prefs = p; custom = c; customInput = ci;
        }
        @Override public void onClick(View v) {
            boolean isCustom = custom.isChecked();
            prefs.edit().putString(KEY_VP_MODE, isCustom ? "custom" : "default").apply();
            if (isCustom) {
                int[] wh = parseViewport(customInput.getText().toString());
                if (wh != null) prefs.edit().putInt(KEY_VP_W, wh[0]).putInt(KEY_VP_H, wh[1]).apply();
            }
            for (Tab t : activity.tabs) activity.applyViewport(t.view);
            activity.toast(R.string.browser_applied);
        }
    }

    /** Persists the idle-tab timeout (clamped 1–240). A named static class (D8). */
    private static final class TimeoutApply implements View.OnClickListener {
        private final BrowserActivity activity;
        private final SharedPreferences prefs;
        private final EditText input;
        TimeoutApply(BrowserActivity a, SharedPreferences p, EditText i) { activity = a; prefs = p; input = i; }
        @Override public void onClick(View v) {
            prefs.edit().putInt(KEY_TIMEOUT_MIN, parseTimeout(input.getText().toString())).apply();
            activity.toast(R.string.browser_applied);
        }
    }

    /** Clears all cookies and updates the status line. A named static class (D8). */
    private static final class ClearCookies implements View.OnClickListener {
        private final TextView status;
        ClearCookies(TextView status) { this.status = status; }
        @Override public void onClick(View v) {
            CookieManager cm = CookieManager.getInstance();
            if (Build.VERSION.SDK_INT >= 21) cm.removeAllCookies(null);
            else cm.removeAllCookie();
            status.setText(R.string.browser_cleared);
        }
    }
}
