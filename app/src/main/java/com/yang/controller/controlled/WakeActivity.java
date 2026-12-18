package com.yang.controller.controlled;

import android.app.Activity;
import android.app.KeyguardManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;

/** Invisible turn-screen-on trampoline (Wake route 4): the
 *  system-sanctioned way to light a dark display over the
 *  keyguard. Shows nothing, holds the screen on briefly,
 *  dismisses a swipe-only lock, then finishes so the lock
 *  screen (secure) or the previous app (unlocked) is what
 *  the remote viewer sees — never a YANG page. */
public class WakeActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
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
            KeyguardManager keyguard = (KeyguardManager)
                    getSystemService(KEYGUARD_SERVICE);
            if (keyguard != null && keyguard.isKeyguardLocked()
                    && !keyguard.isKeyguardSecure()
                    && Build.VERSION.SDK_INT >= 26) {
                // Swipe-only lock: dismiss it so remote
                // control lands on the home screen. A secure
                // lock is left alone for the unlock flow.
                keyguard.requestDismissKeyguard(this, null);
            }
        } catch (Throwable ignored) {
        }
        Wake.hold(this, 120000);
        new Handler(Looper.getMainLooper())
                .postDelayed(this::finish, 900);
    }
}
