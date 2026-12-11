package com.msr.freehandbox;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

/**
 * First-run wizard. It installs the Alpine rootfs from the GitHub release (or
 * the bundled fallback), then hands over to MainActivity.  Model configuration
 * (provider / model / API key) happens inside Freehand's own UI once the
 * server is up, so this page collects nothing: it is a progress screen.
 */
public class SetupActivity extends Activity {

    private TextView status;
    private TextView error;
    private ProgressBar progress;
    private Button envButton;
    private ObjectAnimator sweep;
    private ObjectAnimator halo;

    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Already set up: not the first launch, go straight to Freehand.
        if (ServerController.isRootfsReady(this)) {
            startMain();
            return;
        }

        setContentView(R.layout.activity_setup);

        status = findViewById(R.id.setup_env_status);
        error = findViewById(R.id.setup_error);
        progress = findViewById(R.id.setup_env_progress);
        envButton = findViewById(R.id.setup_env_button);

        // One entry, not two: the logo's own glow breathes while the rootfs is
        // prepared. No full-page fade plus a second pulse on top of it.
        final View glow = findViewById(R.id.setup_glow);
        ObjectAnimator glowPulse = ObjectAnimator.ofFloat(glow, "alpha", 0.45f, 1f);
        glowPulse.setDuration(2200);
        glowPulse.setRepeatMode(ValueAnimator.REVERSE);
        glowPulse.setRepeatCount(ValueAnimator.INFINITE);
        glowPulse.setInterpolator(new LinearInterpolator());
        glowPulse.start();
        halo = glowPulse;

        envButton.setOnClickListener(new EnvClick(this));
        startInstall();
    }

    private void setStatus(String text) {
        status.setText(text);
    }

    private void startMain() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        finish();
    }

    private void startInstall() {
        envButton.setVisibility(View.GONE);
        error.setVisibility(View.GONE);
        startSweep();
        new Thread(new InstallTask(this)).start();
    }

    /** Sweep the gradient fill back and forth while the size is unknown,
     *  so the bar reads as working rather than as a static grey block. */
    private void startSweep() {
        if (sweep == null) {
            sweep = ObjectAnimator.ofInt(progress, "progress", 4, 100);
            sweep.setDuration(1500);
            sweep.setInterpolator(new LinearInterpolator());
            sweep.setRepeatMode(ValueAnimator.REVERSE);
            sweep.setRepeatCount(ValueAnimator.INFINITE);
        }
        if (!sweep.isStarted()) sweep.start();
    }

    private void stopSweep() {
        if (sweep != null && sweep.isStarted()) sweep.cancel();
    }

    @Override
    protected void onDestroy() {
        stopSweep();
        if (halo != null && halo.isStarted()) halo.cancel();
        super.onDestroy();
    }

    /** Async rootfs installer; all UI updates are posted back to this Activity. */
    private static final class InstallTask implements Runnable {
        private final SetupActivity activity;
        InstallTask(SetupActivity activity) { this.activity = activity; }

        @Override public void run() {
            try {
                RootfsInstaller.downloadAndInstall(
                        activity.getApplicationContext(), new InstallProgress(activity));
                activity.ui.post(new InstallDone(activity, true, ""));
            } catch (final Exception e) {
                String msg = e.getMessage() == null ? "unknown error" : e.getMessage();
                activity.ui.post(new InstallDone(activity, false, msg));
            }
        }
    }

    /** Named progress callback (D8 NestHost constraint). */
    private static final class InstallProgress implements RootfsInstaller.Progress {
        private final SetupActivity activity;
        InstallProgress(SetupActivity activity) { this.activity = activity; }

        @Override public void onStatus(final String text) {
            activity.ui.post(new StatusUpdate(activity, text, -1));
        }

        @Override public void onProgress(final long done, final long total) {
            final int pct = total > 0 ? (int) (done * 100 / total) : -1;
            final String text = activity.getString(R.string.setup_env_downloading, pct);
            activity.ui.post(new StatusUpdate(activity, text, pct));
        }
    }

    private static final class StatusUpdate implements Runnable {
        private final SetupActivity activity;
        private final String text;
        private final int pct;                     // -1 keeps indeterminate mode
        StatusUpdate(SetupActivity activity, String text, int pct) {
            this.activity = activity; this.text = text; this.pct = pct;
        }
        @Override public void run() {
            if (activity.isFinishing()) return;
            activity.setStatus(text);
            if (pct >= 0) {
                // A known size arrived: switch from the sweep to the real fill.
                activity.stopSweep();
                activity.progress.setIndeterminate(false);
                activity.progress.setProgress(pct);
            }
        }
    }

    private static final class InstallDone implements Runnable {
        private final SetupActivity activity;
        private final boolean ok;
        private final String message;
        InstallDone(SetupActivity activity, boolean ok, String message) {
            this.activity = activity; this.ok = ok; this.message = message;
        }
        @Override public void run() {
            if (activity.isFinishing()) return;
            activity.stopSweep();
            if (ok) {
                activity.setStatus(activity.getString(R.string.setup_env_done));
                activity.progress.setIndeterminate(false);
                activity.progress.setProgress(100);
                // A beat so "完成" is readable, then into Freehand.
                activity.ui.postDelayed(new EnterMain(activity), 450);
            } else {
                activity.setStatus(activity.getString(R.string.setup_env_failed, message));
                activity.error.setText(message);
                activity.error.setVisibility(View.VISIBLE);
                activity.progress.setIndeterminate(false);
                activity.progress.setProgress(0);
                activity.envButton.setVisibility(View.VISIBLE);
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
            }
        }
    }

    private static final class EnterMain implements Runnable {
        private final SetupActivity activity;
        EnterMain(SetupActivity activity) { this.activity = activity; }
        @Override public void run() {
            if (!activity.isFinishing()) activity.startMain();
        }
    }

    private static final class EnvClick implements View.OnClickListener {
        private final SetupActivity activity;
        EnvClick(SetupActivity activity) { this.activity = activity; }
        @Override public void onClick(View v) { activity.startInstall(); }
    }
}
