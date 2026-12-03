/*
 * Copyright (C) 2026 The PenguinOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.internal.penguin.glass;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowInsets;
import android.widget.AbsSeekBar;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.WeakHashMap;

/**
 *
 * @hide
 */
public final class LiquidTabBars {
    private static final String TAG = "LiquidTabBars";

    public static final String SETTING_ENABLED = "penguin_glass_tab_bars";
    public static final String SETTING_EXCLUDED = "penguin_glass_tab_bars_excluded";
    public static final String SETTING_FLOAT = "penguin_glass_tab_bars_float";
    public static final String SETTING_FORCED = "penguin_glass_tab_bars_forced";

    private static final String[] BAR_CLASSES = {
            "BottomNavigationView", "NavigationBarView", "PivotBar", "BottomNavigation",
            "BottomBar", "TabBar", "MainTabStrip", "BottomTabBar", "TabLayout",
    };
    private static final String[] BAR_ID_PATTERNS = {
            "tab_bar", "tabbar", "bottom_nav", "bottomnav", "navigation_bar", "navbar",
            "bottom_bar", "bottom_tab", "main_tab", "pivot_bar",
    };
    private static final String[] EXCLUDED_ID_PATTERNS = {
            "shadow", "divider", "scrim", "stub", "banner", "search", "sheet", "snack",
            "toast", "keyboard", "ime", "input", "composer", "comment", "player", "control",
            "toolbar", "action_bar", "header",
    };
    private static final String[] SCROLLER_CLASSES = {
            "RecyclerView", "ListView", "ScrollView", "GridView",
    };
    // Banking / payment / security apps are skipped automatically unless explicitly forced by the
    // user, so zero views or listeners are ever touched inside apps with tamper/overlay checks.
    private static final String[] PROTECTED_PKG_TOKENS = {
            "otpbank", "mobilbank", "netbank", "revolut", "erstebank", "raiffeisen",
            "unicredit", "mbhbank", "cibbank", "khbank", "bankid", "banking", "walletnfcrel",
            "paypal", "wise.android", "authenticator", "magisk", "kernelsu", "apatch",
    };
    private static final long SCAN_INTERVAL_MS = 500;
    private static final long EAGER_MS = 3500;

    private final Context mContext;
    private final boolean mFloat;
    private final boolean mForced;
    private final float mDensity;
    private final List<LiquidTabBar> mBars = new ArrayList<>();
    private ComposeTabBar mComposeBar;
    private long mNextComposeScan;
    private int mComposeMisses;
    private final WeakHashMap<View, Boolean> mPadded = new WeakHashMap<>();
    private final WeakHashMap<View, Boolean> mFloated = new WeakHashMap<>();
    private long mLastScan;
    private boolean mScanPending;

    private LiquidTabBars(Context context, boolean floatOverContent, boolean forced) {
        mContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        mFloat = floatOverContent;
        mForced = forced;
        mDensity = context.getResources().getDisplayMetrics().density;
        mCreated = SystemClock.uptimeMillis();
    }

    private final long mCreated;

    public static boolean isProtectedApp(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String lower = pkg.toLowerCase(Locale.ROOT);
        for (String token : PROTECTED_PKG_TOKENS) {
            if (lower.contains(token)) return true;
        }
        String[] parts = lower.split("\\.");
        for (String part : parts) {
            if ("bank".equals(part) || "banking".equals(part)) return true;
        }
        return false;
    }

    public static LiquidTabBars create(Context context) {
        if (Process.myUid() < Process.FIRST_APPLICATION_UID) return null;
        try {
            String pkg = context.getPackageName();
            if (listed(context, SETTING_EXCLUDED, pkg)) return null;
            boolean forced = listed(context, SETTING_FORCED, pkg);
            if (!forced && isProtectedApp(pkg)) return null;
            if (Settings.Secure.getInt(context.getContentResolver(), SETTING_ENABLED, 0) == 0) {
                return null;
            }
            boolean floatOver = isFloatEnabled(context, pkg, forced);
            return new LiquidTabBars(context, floatOver, forced);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isFloatEnabled(Context context, String pkg, boolean forced) {
        if (forced) return true;
        String val = Settings.Secure.getString(context.getContentResolver(), SETTING_FLOAT);
        if (val == null) return false;
        String trimmed = val.trim();
        if (trimmed.isEmpty() || "0".equals(trimmed) || "false".equalsIgnoreCase(trimmed)) {
            return false;
        }
        if ("1".equals(trimmed) || "true".equalsIgnoreCase(trimmed)) {
            return true;
        }
        return Arrays.asList(trimmed.split(",")).contains(pkg);
    }

    private static boolean listed(Context context, String key, String pkg) {
        String list = Settings.Secure.getString(context.getContentResolver(), key);
        if (list == null || list.isEmpty()) return false;
        for (String item : list.split(",")) {
            if (pkg.equals(item.trim())) return true;
        }
        return false;
    }

    private int getBottomInset(View root) {
        WindowInsets insets = root.getRootWindowInsets();
        if (insets != null) {
            int nav = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
            if (nav > 0) return nav;
        }
        return Math.round(56f * mDensity);
    }

    public void onLayout(View root) {
        boolean attached = false;
        for (int i = mBars.size() - 1; i >= 0; i--) {
            LiquidTabBar bar = mBars.get(i);
            if (bar.mBar.isAttachedToWindow()) {
                attached = true;
            } else {
                bar.remove();
                mBars.remove(i);
            }
        }
        if (mComposeBar != null) {
            if (mComposeBar.mView.isAttachedToWindow() && mComposeBar.update()) {
                attached = true;
            } else {
                mComposeBar.remove();
                mComposeBar = null;
            }
        }
        if (attached || !(root instanceof ViewGroup)) return;
        long now = SystemClock.uptimeMillis();
        boolean eager = now - mCreated < EAGER_MS;
        long wait = eager ? 0 : SCAN_INTERVAL_MS - (now - mLastScan);
        if (wait > 0) {
            if (!mScanPending) {
                mScanPending = true;
                root.postDelayed(() -> {
                    mScanPending = false;
                    if (root.isAttachedToWindow()) onLayout(root);
                }, wait);
            }
            return;
        }
        mLastScan = now;
        int rootW = root.getWidth();
        int rootH = root.getHeight();
        if (rootW <= 0 || rootH <= 0) return;
        int bottomInset = getBottomInset(root);
        int minBottom = rootH - bottomInset - Math.round((mForced ? 44f : 24f) * mDensity);
        ViewGroup found = findBestBar((ViewGroup) root, rootW, rootH, minBottom);
        if (found == null) {
            if (eager || now >= mNextComposeScan) {
                findCompose((ViewGroup) root, rootH, bottomInset);
                if (mComposeBar == null) {
                    mComposeMisses = Math.min(mComposeMisses + 1, 4);
                    mNextComposeScan = now + (SCAN_INTERVAL_MS << mComposeMisses);
                } else {
                    mComposeMisses = 0;
                }
            }
            if (mComposeBar == null && !mScanPending) {
                mScanPending = true;
                root.postDelayed(() -> {
                    mScanPending = false;
                    if (root.isAttachedToWindow()) onLayout(root);
                }, Math.max(mNextComposeScan - now, SCAN_INTERVAL_MS));
            }
            return;
        }
        try {
            mBars.add(new LiquidTabBar(found));
            if (mFloat && !mFloated.containsKey(found)) {
                mFloated.put(found, Boolean.TRUE);
                floatOverContent(found);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not restyle " + found.getClass().getName(), e);
        }
    }

    public boolean onTouch(MotionEvent ev) {
        if (mComposeBar != null && mComposeBar.onTouch(ev)) return true;
        for (int i = 0; i < mBars.size(); i++) {
            LiquidTabBar bar = mBars.get(i);
            View view = bar.mBar;
            if (!view.isAttachedToWindow() || !view.isShown()) continue;
            view.getLocationInWindow(mLocation);
            MotionEvent local = MotionEvent.obtain(ev);
            local.offsetLocation(-mLocation[0], -mLocation[1]);
            float sx = view.getScaleX();
            float sy = view.getScaleY();
            if (sx != 1f || sy != 1f) {
                local.setLocation(local.getX() / sx, local.getY() / sy);
            }
            bar.onObserveTouch(local);
            local.recycle();
        }
        return false;
    }

    private final int[] mLocation = new int[2];

    private void findCompose(ViewGroup group, int rootHeight, int bottomInset) {
        int minBottom = rootHeight - bottomInset - Math.round((mForced ? 44f : 24f) * mDensity);
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE || child.getWidth() == 0) continue;
            child.getLocationInWindow(mLocation);
            if (mLocation[1] + child.getHeight() < minBottom) continue;
            if (child.getAccessibilityNodeProvider() != null) {
                try {
                    mComposeBar = ComposeTabBar.find(child, mFloat, mForced, bottomInset);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Could not look for a Compose tab bar", e);
                }
                if (mComposeBar != null) {
                    return;
                }
            }
            if (child instanceof ViewGroup g) {
                findCompose(g, rootHeight, bottomInset);
                if (mComposeBar != null) return;
            }
        }
    }

    private ViewGroup findBestBar(ViewGroup root, int rootWidth, int rootHeight, int minBottom) {
        // Tier 1: Standard Material / known navigation bar classes.
        ViewGroup found = findByClass(root, rootWidth, rootHeight, minBottom);
        if (found != null) return found;
        // Tier 2: Known resource IDs (e.g. Instagram app:id/tab_bar, Spotify app:id/navigation_bar).
        found = findById(root, rootWidth, rootHeight, minBottom);
        if (found != null) return found;
        // Tier 3: Structural horizontal bottom tab bar (works for obfuscated apps like TikTok
        // and any app selected in Force-hook mode).
        return findByStructure(root, rootWidth, rootHeight, minBottom);
    }

    private ViewGroup findByClass(ViewGroup group, int rootWidth, int rootHeight, int minBottom) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE || !(child instanceof ViewGroup g)) continue;
            if (isBottomBarBox(g, rootWidth, rootHeight, minBottom, 0.85f, 160f)
                    && matches(g.getClass(), BAR_CLASSES)
                    && !containsForbiddenChild(g, 3)) {
                return g;
            }
            ViewGroup found = findByClass(g, rootWidth, rootHeight, minBottom);
            if (found != null) return found;
        }
        return null;
    }

    private ViewGroup findById(ViewGroup group, int rootWidth, int rootHeight, int minBottom) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE || !(child instanceof ViewGroup g)) continue;
            // Prefer innermost matching container.
            ViewGroup deeper = findById(g, rootWidth, rootHeight, minBottom);
            if (deeper != null) return deeper;
            if (isBottomBarBox(g, rootWidth, rootHeight, minBottom, 0.82f, 130f)
                    && matchesId(g, BAR_ID_PATTERNS)
                    && !matchesId(g, EXCLUDED_ID_PATTERNS)
                    && !containsForbiddenChild(g, 3)
                    && hasHorizontalTabs(g, 2, false)) {
                return g;
            }
        }
        return null;
    }

    private ViewGroup findByStructure(
            ViewGroup group, int rootWidth, int rootHeight, int minBottom) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE || !(child instanceof ViewGroup g)) continue;
            // Prefer innermost matching horizontal tab row.
            ViewGroup deeper = findByStructure(g, rootWidth, rootHeight, minBottom);
            if (deeper != null) return deeper;
            float minWidthFrac = mForced ? 0.72f : 0.85f;
            float maxHeightDp = mForced ? 140f : 115f;
            int minTabs = mForced ? 2 : 3;
            if (isBottomBarBox(g, rootWidth, rootHeight, minBottom, minWidthFrac, maxHeightDp)
                    && !matchesId(g, EXCLUDED_ID_PATTERNS)
                    && !containsForbiddenChild(g, 3)
                    && hasHorizontalTabs(g, minTabs, !mForced)) {
                return g;
            }
        }
        return null;
    }

    private boolean isBottomBarBox(ViewGroup v, int rootWidth, int rootHeight, int minBottom,
            float minWidthFrac, float maxHeightDp) {
        int w = v.getWidth();
        int h = v.getHeight();
        if (w < rootWidth * minWidthFrac || h < 36f * mDensity || h > maxHeightDp * mDensity) {
            return false;
        }
        v.getLocationInWindow(mLocation);
        int bottom = mLocation[1] + h;
        return bottom >= minBottom && bottom <= rootHeight + 8;
    }

    private boolean hasHorizontalTabs(ViewGroup group, int minTabs, boolean requireSelectionOrHint) {
        int barW = group.getWidth();
        int barH = group.getHeight();
        if (barW <= 0 || barH <= 0) return false;
        int count = 0;
        int clickable = 0;
        int selected = 0;
        int lastRight = Integer.MIN_VALUE / 2;
        int totalW = 0;
        int minW = Integer.MAX_VALUE;
        int maxW = 0;
        for (int i = 0; i < group.getChildCount(); i++) {
            View c = group.getChildAt(i);
            if (c.getVisibility() != View.VISIBLE) continue;
            int cw = c.getWidth();
            int ch = c.getHeight();
            if (cw <= 0 || ch <= 0) continue;
            // Ignore thin horizontal divider lines inside the container.
            if (ch <= Math.round(4f * mDensity) && cw >= barW * 0.8f) continue;
            if (c.getLeft() < lastRight - Math.round(4f * mDensity)) return false;
            if (ch < barH * 0.45f) return false;
            lastRight = c.getRight();
            count++;
            totalW += cw;
            if (cw < minW) minW = cw;
            if (cw > maxW) maxW = cw;
            if (isClickableOrHasClickable(c, 2)) clickable++;
            if (LiquidTabBar.isSelectedView(c, 2)) selected++;
        }
        if (count < minTabs || count > 6) return false;
        if (totalW < barW * 0.70f) return false;
        if (minW < barW * 0.10f || maxW > barW * 0.58f) return false;
        if (minW > 0 && maxW > minW * 2.4f) return false;
        if (clickable < 2) return false;
        if (requireSelectionOrHint) {
            if (selected == 1) return true;
            String id = entryName(group);
            if (id != null) {
                String lower = id.toLowerCase(Locale.ROOT);
                if (lower.contains("tab") || lower.contains("nav") || lower.contains("bottom")) {
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    private static boolean isClickableOrHasClickable(View v, int depth) {
        if (v.isClickable()) return true;
        if (depth > 0 && v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                if (isClickableOrHasClickable(g.getChildAt(i), depth - 1)) return true;
            }
        }
        return false;
    }

    private static boolean containsForbiddenChild(View v, int depth) {
        if (v instanceof EditText || v instanceof AbsSeekBar) return true;
        if (depth > 0 && v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c.getVisibility() == View.VISIBLE && containsForbiddenChild(c, depth - 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String entryName(View v) {
        int id = v.getId();
        if (id == View.NO_ID || (id >>> 24) == 0) return null;
        try {
            return v.getResources().getResourceEntryName(id);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean matchesId(View v, String[] patterns) {
        String name = entryName(v);
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String p : patterns) {
            if (lower.contains(p)) return true;
        }
        return false;
    }

    private static boolean matches(Class<?> cls, String[] names) {
        for (Class<?> c = cls; c != null && c != View.class; c = c.getSuperclass()) {
            String name = c.getSimpleName();
            for (String n : names) {
                if (name.contains(n)) return true;
            }
        }
        return false;
    }

    private void floatOverContent(ViewGroup bar) {
        ViewParent p = bar.getParent();
        if (!(p instanceof ViewGroup parent)) return;
        int barHeight = bar.getHeight();
        View content = null;
        boolean isVerticalLinear =
                parent instanceof LinearLayout ll && ll.getOrientation() == LinearLayout.VERTICAL;
        if (isVerticalLinear) {
            int index = parent.indexOfChild(bar);
            if (index > 0 && bar.getLayoutParams() instanceof ViewGroup.MarginLayoutParams lp) {
                lp.topMargin -= barHeight;
                bar.setLayoutParams(lp);
                content = parent.getChildAt(index - 1);
            }
        } else {
            for (int i = 0; i < parent.getChildCount(); i++) {
                View child = parent.getChildAt(i);
                if (child == bar || child.getVisibility() != View.VISIBLE) continue;
                if (Math.abs(child.getBottom() - bar.getTop()) > Math.round(4f * mDensity)) {
                    continue;
                }
                if (child.getHeight() <= Math.round(4f * mDensity)) continue;
                if (extendToBottom(child, bar, barHeight)) {
                    content = child;
                    break;
                }
            }
            bar.bringToFront();
        }
        if (content != null) padScrollers(content, barHeight);
    }

    private static boolean extendToBottom(View child, View bar, int barHeight) {
        ViewGroup.LayoutParams lp = child.getLayoutParams();
        if (lp instanceof RelativeLayout.LayoutParams rl
                && rl.getRule(RelativeLayout.ABOVE) == bar.getId()) {
            rl.removeRule(RelativeLayout.ABOVE);
            rl.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
            child.setLayoutParams(rl);
            return true;
        }
        if (setConstraint(lp, bar.getId())) {
            child.setLayoutParams(lp);
            return true;
        }
        if (lp instanceof ViewGroup.MarginLayoutParams m && m.bottomMargin >= barHeight - 2) {
            m.bottomMargin -= barHeight;
            child.setLayoutParams(m);
            return true;
        }
        return false;
    }

    private static boolean setConstraint(ViewGroup.LayoutParams lp, int barId) {
        try {
            Class<?> cls = lp.getClass();
            Field toTop = cls.getField("bottomToTop");
            if (barId == View.NO_ID || toTop.getInt(lp) != barId) return false;
            toTop.setInt(lp, -1);
            cls.getField("bottomToBottom").setInt(lp, 0);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    private void padScrollers(View view, int barHeight) {
        if (view instanceof ViewGroup group) {
            if (matches(view.getClass(), SCROLLER_CLASSES) && !mPadded.containsKey(view)) {
                mPadded.put(view, true);
                group.setClipToPadding(false);
                view.setPadding(view.getPaddingLeft(), view.getPaddingTop(),
                        view.getPaddingRight(), view.getPaddingBottom() + barHeight);
                return;
            }
            for (int i = 0; i < group.getChildCount(); i++) {
                padScrollers(group.getChildAt(i), barHeight);
            }
        }
    }
}
