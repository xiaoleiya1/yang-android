package com.yang.controller.controlled;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;

import java.util.concurrent.atomic.AtomicBoolean;

/** Invisible trampoline for the system capture consent: a viewer
 *  asked to share (relay start_share or LAN connect), this
 *  immediately shows the system dialog (whole screen vs single
 *  app on Android 14+). With the ADB PROJECT_MEDIA grant held the
 *  system returns RESULT_OK at once and nothing is shown.
 *  Agreeing hands the grant to ScreenShareService; refusing tells
 *  the waiting side(s) so they can say so.
 *
 *  Launched redundantly from the background (direct start, ADB
 *  shell `am start`, full-screen notification tap) because
 *  background activity launch is restricted and a blocked launch
 *  fails silently; ACTIVE makes the duplicates harmless — the
 *  first instance owns the ask, later ones finish at once. */
public class ShareConsentActivity extends Activity {
    private static final int REQUEST_CAPTURE = 41;
    private static final AtomicBoolean ACTIVE = new AtomicBoolean(false);

    private boolean owner;
    private boolean answered;

    /** A consent trampoline is actually on screen (so the
     *  fallback full-screen notification is not needed). */
    static boolean isActive() {
        return ACTIVE.get();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Exported for the ADB shell route (see manifest), so any
        // app could launch this: without a viewer actually
        // waiting on consent there is nothing to ask — finish
        // before claiming ACTIVE or showing any dialog.
        if (ShareLink.sharing || !ShareLink.hasWaitingViewer()
                || !ACTIVE.compareAndSet(false, true)) {
            finish();
            return;
        }
        owner = true;
        // 熄屏唤醒: a remote ask on a dark screen must light it
        // (over the keyguard) or capture is black / the consent
        // never surfaces. Secure lock stays for unlock flow;
        // swipe-only lock is dismissed.
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                setShowWhenLocked(true);
                setTurnScreenOn(true);
            }
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                            | WindowManager.LayoutParams
                                    .FLAG_SHOW_WHEN_LOCKED
                            | WindowManager.LayoutParams
                                    .FLAG_TURN_SCREEN_ON);
            android.app.KeyguardManager keyguard =
                    (android.app.KeyguardManager) getSystemService(
                            KEYGUARD_SERVICE);
            if (keyguard != null && keyguard.isKeyguardLocked()
                    && !keyguard.isKeyguardSecure()
                    && Build.VERSION.SDK_INT >= 26) {
                keyguard.requestDismissKeyguard(this, null);
            }
            Wake.hold(this, 600000);
        } catch (Throwable ignored) {
        }
        try {
            MediaProjectionManager manager = (MediaProjectionManager)
                    getSystemService(MEDIA_PROJECTION_SERVICE);
            if (manager == null) {
                throw new IllegalStateException("no projection manager");
            }
            startActivityForResult(manager.createScreenCaptureIntent(),
                    REQUEST_CAPTURE);
        } catch (Throwable refused) {
            // Consent cannot even be shown: answer the waiting
            // side now instead of leaving it to the timeout.
            answered = true;
            ShareLink.onConsentDenied();
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_CAPTURE) return;
        answered = true;
        if (resultCode != RESULT_OK || data == null
                || !ShareLink.hasWaitingViewer()) {
            // Refused, or every waiting side already gave up.
            ShareLink.onConsentDenied();
            finish();
            return;
        }
        Intent start = new Intent(this, ScreenShareService.class);
        start.setAction(ScreenShareService.ACTION_START);
        start.putExtra("resultCode", resultCode);
        start.putExtra("data", data);
        try {
            // This activity is in the foreground, so the
            // mediaProjection foreground service may start even
            // though the ask arrived while YANG was backgrounded.
            startForegroundService(start);
        } catch (Throwable refused) {
            ShareLink.onConsentDenied();
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        if (owner) ACTIVE.set(false);
        // Dismissed without answering counts as a refusal, so the
        // waiting side does not wait for the full timeout.
        if (owner && !answered && !ShareLink.sharing
                && ShareLink.hasWaitingViewer()) {
            ShareLink.onConsentDenied();
        }
        super.onDestroy();
    }
}
