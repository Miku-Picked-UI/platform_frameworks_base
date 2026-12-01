/*
 * SPDX-FileCopyrightText: 2026 Miku-Picked UI
 * SPDX-License-Identifier: Apache-2.0
 *
 * Native ROM implementation of Bezel Pop (reverse-engineered from BezelPop 2.2 by dev.flexy):
 * forwards hardware volume/power key presses from PhoneWindowManager to SystemUI's BezelPopView
 * and optionally suppresses the stock volume panel when Bezel Pop is active.
 */

package com.android.server.policy;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;
import android.view.KeyEvent;

/**
 * System-server bridge for Bezel Pop.
 *
 * @hide
 */
public final class PickedBezelPop {
    private static final String TAG = "PickedBezelPop";

    public static final String ACTION_KEY = "com.android.systemui.picked.bezelpop.KEY";
    public static final String EXTRA_BUTTON = "button";
    public static final String EXTRA_DOWN = "down";

    public static final String SETTING_ENABLED = "picked_bezel_pop";
    public static final String SETTING_UP_ON = "picked_bezel_pop_up_on";
    public static final String SETTING_DOWN_ON = "picked_bezel_pop_down_on";
    public static final String SETTING_HIDE_PANEL = "picked_bezel_pop_hide_panel";

    private static final long PANEL_WINDOW_MS = 1200L;

    private static volatile Handler sSender;
    private static volatile boolean sHideVolumePanel;
    private static volatile long sVolumeKeyAt;

    private PickedBezelPop() {}

    /** Called from PhoneWindowManager.interceptKeyBeforeQueueing. */
    public static void onKey(Context context, KeyEvent event, boolean interactive) {
        if (context == null || event == null) return;
        final int button;
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP:
                button = 0;
                break;
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                button = 1;
                break;
            case KeyEvent.KEYCODE_POWER:
                button = 2;
                break;
            default:
                return;
        }
        final int action = event.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return;
        final boolean down = action == KeyEvent.ACTION_DOWN;
        if (down && button != 2) {
            sVolumeKeyAt = event.getEventTime();
        }
        if (down && event.getRepeatCount() > 0) return;
        if (down && !interactive) return;

        ensureSender().post(() -> dispatch(context, button, down));
    }

    /** Called from AudioService.VolumeController.postVolumeChanged to optionally hide the panel. */
    public static boolean shouldHideVolumePanel() {
        if (!sHideVolumePanel) return false;
        final long elapsed = SystemClock.uptimeMillis() - sVolumeKeyAt;
        return elapsed >= 0L && elapsed < PANEL_WINDOW_MS;
    }

    private static Handler ensureSender() {
        Handler h = sSender;
        if (h == null) {
            synchronized (PickedBezelPop.class) {
                h = sSender;
                if (h == null) {
                    HandlerThread thread = new HandlerThread("PickedBezelPopKeys",
                            Process.THREAD_PRIORITY_DISPLAY);
                    thread.start();
                    h = new Handler(thread.getLooper());
                    sSender = h;
                }
            }
        }
        return h;
    }

    private static void dispatch(Context context, int button, boolean down) {
        try {
            final boolean enabled = Settings.Secure.getIntForUser(
                    context.getContentResolver(), SETTING_ENABLED, 0,
                    UserHandle.USER_CURRENT) != 0;
            if (!enabled) {
                sHideVolumePanel = false;
                return;
            }
            if (button != 2) {
                final boolean upOn = Settings.Secure.getIntForUser(
                        context.getContentResolver(), SETTING_UP_ON, 1,
                        UserHandle.USER_CURRENT) != 0;
                final boolean downOn = Settings.Secure.getIntForUser(
                        context.getContentResolver(), SETTING_DOWN_ON, 1,
                        UserHandle.USER_CURRENT) != 0;
                final boolean hide = Settings.Secure.getIntForUser(
                        context.getContentResolver(), SETTING_HIDE_PANEL, 1,
                        UserHandle.USER_CURRENT) != 0;
                sHideVolumePanel = hide && (upOn || downOn);
            }
            Intent intent = new Intent(ACTION_KEY)
                    .setPackage("com.android.systemui")
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(EXTRA_BUTTON, button)
                    .putExtra(EXTRA_DOWN, down);
            context.sendBroadcastAsUser(intent, UserHandle.SYSTEM);
        } catch (Throwable t) {
            Slog.w(TAG, "dispatch failed", t);
        }
    }
}
