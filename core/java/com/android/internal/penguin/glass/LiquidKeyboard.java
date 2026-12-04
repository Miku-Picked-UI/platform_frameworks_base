/*
 * SPDX-FileCopyrightText: 2026 Miku-Picked UI
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.internal.penguin.glass;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableContainer;
import android.graphics.drawable.DrawableWrapper;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.NinePatchDrawable;
import android.graphics.drawable.PaintDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewRootImpl;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.android.internal.graphics.drawable.BackgroundBlurDrawable;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.WeakHashMap;

/**
 * Miku-Picked UI: Frosted glass backdrop for the default IME keyboard (Gboard or whichever IME is
 * configured as {@link Settings.Secure#DEFAULT_INPUT_METHOD}).
 *
 * <p>Attaches to {@code TYPE_INPUT_METHOD} windows in {@link ViewRootImpl}, draws a single unified
 * SurfaceFlinger cross-window {@link BackgroundBlurDrawable} + theme-adaptive translucent frosted
 * tint and subtle top glass rim behind the keyboard panel (extending seamlessly through the bottom
 * navigation bar strip when docked), suppresses redundant opaque backdrop fills without mutating
 * the IME's own view state, and softly frosts opaque key-cap backgrounds while keeping all labels,
 * icons, emojis, and GIFs 100% crisp.
 *
 * <p>Controlled live by {@code Settings.Secure.picked_frosted_keyboard} (default {@code 1}).
 *
 * @hide
 */
public final class LiquidKeyboard {

    public static final String SETTING_ENABLED = "picked_frosted_keyboard";

    private static final float BLUR_RADIUS_DP = 28f;
    private static final float FLOATING_CORNER_DP = 20f;
    private static final float TOP_SHEEN_DP = 18f;
    private static final float HAIRLINE_DP = 1f;

    private static final int DARK_TINT_ALPHA = 0x7A;      // ~48% theme tint over frost
    private static final int LIGHT_TINT_ALPHA = 0x94;     // ~58% theme tint over frost
    private static final int DARK_VEIL_COLOR = 0x0CFFFFFF;
    private static final int LIGHT_VEIL_COLOR = 0x1EFFFFFF;
    private static final int DARK_HAIRLINE_COLOR = 0x2EFFFFFF;
    private static final int LIGHT_HAIRLINE_COLOR = 0x8CFFFFFF;
    private static final int DARK_SHEEN_TOP = 0x18FFFFFF;
    private static final int LIGHT_SHEEN_TOP = 0x38FFFFFF;
    private static final int PHOTO_LAYER_ALPHA = 98;      // ~38% custom photo theme over frost
    private static final int DARK_KEY_CAP_ALPHA = 182;    // ~71% translucent frosted key cap
    private static final int LIGHT_KEY_CAP_ALPHA = 202;   // ~79% translucent frosted key cap
    private static final int MIN_OPAQUE_KEY_ALPHA = 210;

    private static final int FALLBACK_DARK_COLOR = 0xFF1C1C1E;
    private static final int FALLBACK_LIGHT_COLOR = 0xFFF2F2F7;

    private static final long RESCAN_THROTTLE_MS = 120L;

    private final Context mContext;
    private final String mPackage;
    private final float mDensity;
    private final Handler mMainHandler;
    private final ContentObserver mObserver;

    private boolean mDestroyed;
    private boolean mEnabled;
    private boolean mIsDefaultIme;

    private WeakReference<View> mRootRef;
    private WeakReference<View> mInputAreaRef;
    private WeakReference<View> mCandidatesAreaRef;
    private WeakReference<View> mExtractAreaRef;
    private final ArrayList<WeakReference<View>> mBackdropViews = new ArrayList<>();
    private final WeakHashMap<Drawable, BackdropInfo> mDrawableCache = new WeakHashMap<>();
    private final WeakHashMap<Drawable, Integer> mKeyStockAlphas = new WeakHashMap<>();
    private final WeakHashMap<View, KeyCapFrostDecoration> mKeyDecorations = new WeakHashMap<>();
    private final WeakHashMap<View, View.PickedDrawDecoration> mSuppressedViews =
            new WeakHashMap<>();

    private final RootFrostDecoration mRootDecoration = new RootFrostDecoration();
    private final Rect mPanelRect = new Rect();
    private final Rect mLastDrawnPanelRect = new Rect();
    private final int[] mRootLoc = new int[2];
    private final int[] mTmpLoc = new int[2];

    private boolean mDocked = true;
    private int mSampledColor = 0;
    private boolean mHasSampledColor = false;
    private long mLastScanMs = 0L;
    private int mLastInputHeight = -1;
    private int mLastRootW = -1;
    private int mLastRootH = -1;

    private LiquidKeyboard(Context context, String pkg) {
        mContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        mPackage = pkg;
        mDensity = context.getResources().getDisplayMetrics().density;
        mMainHandler = new Handler(Looper.getMainLooper());
        readSettings();
        mObserver = new ContentObserver(mMainHandler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                if (mDestroyed) return;
                boolean wasActive = isActive();
                readSettings();
                boolean nowActive = isActive();
                if (wasActive != nowActive) {
                    if (!nowActive) {
                        restoreAll();
                    } else {
                        mLastScanMs = 0L;
                        View root = getRoot();
                        if (root != null && root.isAttachedToWindow()) {
                            onLayout(root);
                        }
                    }
                    invalidateRoot();
                }
            }
        };
        registerObservers();
    }

    /** Creates the frosted keyboard controller for a {@code TYPE_INPUT_METHOD} window. */
    public static LiquidKeyboard create(Context context) {
        if (context == null || Process.myUid() < Process.FIRST_APPLICATION_UID) return null;
        try {
            String pkg = context.getPackageName();
            if (pkg == null || pkg.isEmpty()) return null;
            return new LiquidKeyboard(context, pkg);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void registerObservers() {
        try {
            ContentResolver cr = mContext.getContentResolver();
            cr.registerContentObserver(
                    Settings.Secure.getUriFor(SETTING_ENABLED), false, mObserver);
            cr.registerContentObserver(
                    Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD),
                    false, mObserver);
        } catch (RuntimeException ignored) {
        }
    }

    private void readSettings() {
        try {
            ContentResolver cr = mContext.getContentResolver();
            mEnabled = Settings.Secure.getInt(cr, SETTING_ENABLED, 1) != 0;
            String defIme = Settings.Secure.getString(cr, Settings.Secure.DEFAULT_INPUT_METHOD);
            if (defIme != null && !defIme.isEmpty()) {
                int slash = defIme.indexOf('/');
                String defPkg = (slash > 0) ? defIme.substring(0, slash) : defIme;
                mIsDefaultIme = mPackage.equals(defPkg);
            } else {
                mIsDefaultIme = "com.google.android.inputmethod.latin".equals(mPackage)
                        || "com.android.inputmethod.latin".equals(mPackage);
            }
        } catch (RuntimeException e) {
            mEnabled = true;
            mIsDefaultIme = "com.google.android.inputmethod.latin".equals(mPackage)
                    || "com.android.inputmethod.latin".equals(mPackage);
        }
    }

    private boolean isActive() {
        return !mDestroyed && mEnabled && mIsDefaultIme;
    }

    private View getRoot() {
        return mRootRef != null ? mRootRef.get() : null;
    }

    private void invalidateRoot() {
        View root = getRoot();
        if (root != null) {
            root.invalidate();
        }
    }

    /** Called by {@link ViewRootImpl} after layout of the IME window. */
    public void onLayout(View root) {
        if (mDestroyed || !(root instanceof ViewGroup rootGroup)) return;

        View prevRoot = getRoot();
        if (prevRoot != root) {
            if (prevRoot != null && prevRoot.getPickedDrawDecoration() == mRootDecoration) {
                prevRoot.setPickedDrawDecoration(null);
            }
            mRootRef = new WeakReference<>(root);
        }

        if (!isActive()) {
            mRootDecoration.hideBlur();
            return;
        }

        if (root.getPickedDrawDecoration() == null) {
            root.setPickedDrawDecoration(mRootDecoration);
        }

        if (root.getVisibility() != View.VISIBLE || root.getWidth() <= 0 || root.getHeight() <= 0) {
            mPanelRect.setEmpty();
            mRootDecoration.hideBlur();
            return;
        }

        View inputArea = root.findViewById(android.R.id.inputArea);
        View candidatesArea = root.findViewById(android.R.id.candidatesArea);
        View extractArea = root.findViewById(android.R.id.extractArea);
        mInputAreaRef = inputArea != null ? new WeakReference<>(inputArea) : null;
        mCandidatesAreaRef = candidatesArea != null ? new WeakReference<>(candidatesArea) : null;
        mExtractAreaRef = extractArea != null ? new WeakReference<>(extractArea) : null;

        if (inputArea == null || !inputArea.isShown() || inputArea.getHeight() <= 0) {
            mPanelRect.setEmpty();
            mLastInputHeight = 0;
            mRootDecoration.hideBlur();
            return;
        }

        int rootW = root.getWidth();
        int rootH = root.getHeight();
        int inputH = inputArea.getHeight();
        long now = SystemClock.uptimeMillis();
        boolean geometryChanged = (inputH != mLastInputHeight)
                || (rootW != mLastRootW) || (rootH != mLastRootH);
        if (!geometryChanged && (now - mLastScanMs) < RESCAN_THROTTLE_MS
                && !mBackdropViews.isEmpty()) {
            return;
        }
        mLastScanMs = now;
        mLastInputHeight = inputH;
        mLastRootW = rootW;
        mLastRootH = rootH;

        int prevColor = mSampledColor;
        boolean prevHasColor = mHasSampledColor;
        scanWindow(rootGroup, inputArea, candidatesArea, rootW, rootH);
        updatePanelRect(root);
        if (!mPanelRect.equals(mLastDrawnPanelRect)
                || prevColor != mSampledColor
                || prevHasColor != mHasSampledColor) {
            root.invalidate();
        }
    }

    /** Called by {@link ViewRootImpl#doDie()} when the IME window is torn down. */
    public void destroy() {
        if (mDestroyed) return;
        mDestroyed = true;
        try {
            mContext.getContentResolver().unregisterContentObserver(mObserver);
        } catch (RuntimeException ignored) {
        }
        restoreAll();
        View root = getRoot();
        if (root != null && root.getPickedDrawDecoration() == mRootDecoration) {
            root.setPickedDrawDecoration(null);
        }
        mRootDecoration.hideBlur();
        mBackdropViews.clear();
        mDrawableCache.clear();
    }

    private void restoreAll() {
        mRootDecoration.hideBlur();
        mPanelRect.setEmpty();
        for (View v : new ArrayList<>(mSuppressedViews.keySet())) {
            if (v != null) {
                View.PickedDrawDecoration dec = mSuppressedViews.get(v);
                if (v.getPickedDrawDecoration() == dec) {
                    v.setPickedDrawDecoration(null);
                }
                v.invalidate();
            }
        }
        mSuppressedViews.clear();
        for (View v : new ArrayList<>(mKeyDecorations.keySet())) {
            if (v != null) {
                KeyCapFrostDecoration dec = mKeyDecorations.get(v);
                if (dec != null) dec.restore();
                if (v.getPickedDrawDecoration() == dec) {
                    v.setPickedDrawDecoration(null);
                }
                v.invalidate();
            }
        }
        mKeyDecorations.clear();
        for (Drawable d : new ArrayList<>(mKeyStockAlphas.keySet())) {
            Integer orig = mKeyStockAlphas.get(d);
            if (d != null && orig != null && d.getAlpha() != orig) {
                d.setAlpha(orig);
            }
        }
        mKeyStockAlphas.clear();
        mBackdropViews.clear();
        mHasSampledColor = false;
    }

    private void scanWindow(ViewGroup root, View inputArea, View candidatesArea,
            int rootW, int rootH) {
        mBackdropViews.clear();
        int[] bestColorArea = new int[] { 0 };
        int[] bestColor = new int[] { 0 };

        // Suppress DecorView's solid navigation bar color view and NavigationBarFrame background
        // so the frosted glass flows continuously to the bottom edge without a horizontal seam.
        View navBg = root.findViewById(com.android.internal.R.id.navigationBarBackground);
        if (navBg != null) {
            attachNavBarSuppression(navBg, View.PickedDrawDecoration.SKIP_DRAW);
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if ("NavigationBarFrame".equals(child.getClass().getSimpleName())) {
                attachNavBarSuppression(child, View.PickedDrawDecoration.SKIP_BACKGROUND);
            }
        }

        // Check parentPanel / fullscreenArea / inputArea / candidatesArea and their subtrees.
        View parentPanel = root.findViewById(com.android.internal.R.id.parentPanel);
        if (parentPanel != null && parentPanel.getBackground() != null) {
            maybeSuppressBackdrop(parentPanel, rootW, rootH, false, bestColorArea, bestColor);
        }
        if (candidatesArea != null && candidatesArea.isShown() && candidatesArea.getHeight() > 0) {
            scanSubtree(candidatesArea, rootW, rootH, false, 0, bestColorArea, bestColor);
        }
        scanSubtree(inputArea, rootW, rootH, true, 0, bestColorArea, bestColor);

        if (bestColorArea[0] > 0) {
            mSampledColor = bestColor[0];
            mHasSampledColor = true;
        }
    }

    private void scanSubtree(View view, int rootW, int rootH, boolean allowKeys, int depth,
            int[] bestColorArea, int[] bestColor) {
        if (view == null || view.getVisibility() != View.VISIBLE || depth > 14) return;
        int w = view.getWidth();
        int h = view.getHeight();
        if (w <= 0 || h <= 0) return;

        boolean wasBackdrop = maybeSuppressBackdrop(
                view, rootW, rootH, allowKeys, bestColorArea, bestColor);
        if (!wasBackdrop && allowKeys) {
            maybeFrostKeyCap(view, rootW);
        }

        if (view instanceof ViewGroup group) {
            for (int i = 0, n = group.getChildCount(); i < n; i++) {
                scanSubtree(group.getChildAt(i), rootW, rootH, allowKeys, depth + 1,
                        bestColorArea, bestColor);
            }
        }
    }

    private boolean maybeSuppressBackdrop(View view, int rootW, int rootH, boolean insideInput,
            int[] bestColorArea, int[] bestColor) {
        if (view instanceof TextView || view instanceof CompoundButton
                || view instanceof ProgressBar) {
            return false;
        }
        int w = view.getWidth();
        int h = view.getHeight();
        int minW = Math.round(rootW * 0.50f);
        int minH = Math.round(32f * mDensity);
        int maxH = Math.round(rootH * 0.78f);
        if (w < minW || h < minH || h > maxH) return false;

        int area = w * h;

        // 1. Check View.getBackground() on both ViewGroups and leaf Views.
        Drawable bg = view.getBackground();
        if (bg != null) {
            BackdropInfo info = analyzeDrawable(bg);
            if (info.opaque) {
                if (insideInput) {
                    mBackdropViews.add(new WeakReference<>(view));
                }
                if (info.uniform) {
                    if (area >= bestColorArea[0]) {
                        bestColorArea[0] = area;
                        bestColor[0] = info.color;
                    }
                    int flags = (view instanceof ViewGroup)
                            ? View.PickedDrawDecoration.SKIP_BACKGROUND
                            : View.PickedDrawDecoration.SKIP_DRAW;
                    attachBackdropSuppression(view, flags);
                    return true;
                } else if (isBottomBackdropLayer(view)) {
                    attachPhotoFrost(view);
                    return true;
                }
            }
        }

        // 2. Check ImageView.getDrawable() for dedicated keyboard background image layers
        // (such as Gboard's theme/background ImageView).
        if (view instanceof ImageView iv) {
            Drawable img = iv.getDrawable();
            if (img != null) {
                BackdropInfo info = analyzeDrawable(img);
                if (info.opaque) {
                    if (info.uniform) {
                        if (insideInput) {
                            mBackdropViews.add(new WeakReference<>(view));
                        }
                        if (area >= bestColorArea[0]) {
                            bestColorArea[0] = area;
                            bestColor[0] = info.color;
                        }
                        attachBackdropSuppression(view, View.PickedDrawDecoration.SKIP_DRAW);
                        return true;
                    } else if (isBottomBackdropLayer(view)) {
                        if (insideInput) {
                            mBackdropViews.add(new WeakReference<>(view));
                        }
                        attachPhotoFrost(view);
                        return true;
                    }
                }
            }
        }

        return false;
    }

    /**
     * Returns true only when {@code view} is the bottom-most full-size layer inside its parent
     * (i.e. a keyboard wallpaper/photo background layer, never a GIF/sticker/emoji preview).
     */
    private static boolean isBottomBackdropLayer(View view) {
        ViewParent parent = view.getParent();
        if (!(parent instanceof ViewGroup group)) return false;
        if (group.indexOfChild(view) != 0) return false;
        int pw = group.getWidth();
        int ph = group.getHeight();
        return pw > 0 && ph > 0
                && view.getWidth() >= pw * 0.88f
                && view.getHeight() >= ph * 0.65f;
    }

    private void maybeFrostKeyCap(View view, int rootW) {
        if (view instanceof ImageView || view instanceof CompoundButton
                || view instanceof ProgressBar) {
            return;
        }
        // Key caps in Gboard (SoftKeyView) and AOSP IMEs are ViewGroups or Buttons with a
        // solid rounded background drawable; skip plain TextViews (suggestion words/labels).
        if (!(view instanceof ViewGroup) && !(view instanceof Button)) return;

        Drawable bg = view.getBackground();
        if (bg == null) return;

        int w = view.getWidth();
        int h = view.getHeight();
        int minW = Math.round(20f * mDensity);
        int maxW = Math.round(rootW * 0.55f);
        int minH = Math.round(26f * mDensity);
        int maxH = Math.round(84f * mDensity);
        if (w < minW || w > maxW || h < minH || h > maxH) return;

        if (mKeyDecorations.containsKey(view)) return;
        if (view.getPickedDrawDecoration() != null) return;

        BackdropInfo info = analyzeDrawable(bg);
        if (!info.opaque) return;

        KeyCapFrostDecoration dec = new KeyCapFrostDecoration();
        view.setPickedDrawDecoration(dec);
        mKeyDecorations.put(view, dec);
    }

    private void attachBackdropSuppression(View view, int skipFlag) {
        View.PickedDrawDecoration existing = mSuppressedViews.get(view);
        if (existing instanceof BackdropSuppressDecoration b && b.mSkipFlag == skipFlag) {
            if (view.getPickedDrawDecoration() != b) {
                view.setPickedDrawDecoration(b);
            }
            return;
        }
        if (view.getPickedDrawDecoration() != null && existing == null) return;
        BackdropSuppressDecoration dec = new BackdropSuppressDecoration(skipFlag, false);
        view.setPickedDrawDecoration(dec);
        mSuppressedViews.put(view, dec);
        view.invalidate();
    }

    private void attachNavBarSuppression(View view, int skipFlag) {
        View.PickedDrawDecoration existing = mSuppressedViews.get(view);
        if (existing instanceof BackdropSuppressDecoration b && b.mSkipFlag == skipFlag) {
            if (view.getPickedDrawDecoration() != b) {
                view.setPickedDrawDecoration(b);
            }
            return;
        }
        if (view.getPickedDrawDecoration() != null && existing == null) return;
        BackdropSuppressDecoration dec = new BackdropSuppressDecoration(skipFlag, true);
        view.setPickedDrawDecoration(dec);
        mSuppressedViews.put(view, dec);
        view.invalidate();
    }

    private void attachPhotoFrost(View view) {
        View.PickedDrawDecoration existing = mSuppressedViews.get(view);
        if (existing instanceof PhotoFrostDecoration) {
            if (view.getPickedDrawDecoration() != existing) {
                view.setPickedDrawDecoration(existing);
            }
            return;
        }
        if (view.getPickedDrawDecoration() != null && existing == null) return;
        PhotoFrostDecoration dec = new PhotoFrostDecoration();
        view.setPickedDrawDecoration(dec);
        mSuppressedViews.put(view, dec);
        view.invalidate();
    }

    private boolean updatePanelRect(View root) {
        mPanelRect.setEmpty();
        if (!isActive() || root.getVisibility() != View.VISIBLE) return false;
        int rootW = root.getWidth();
        int rootH = root.getHeight();
        if (rootW <= 0 || rootH <= 0) return false;

        View extractArea = mExtractAreaRef != null ? mExtractAreaRef.get() : null;
        if (extractArea != null && extractArea.isShown() && extractArea.getHeight() > rootH / 3) {
            // Fullscreen extract mode: keep standard readable extract UI.
            return false;
        }

        View inputArea = mInputAreaRef != null ? mInputAreaRef.get() : null;
        if (inputArea == null || !inputArea.isShown() || inputArea.getHeight() <= 0) {
            return false;
        }

        root.getLocationInWindow(mRootLoc);

        for (int i = mBackdropViews.size() - 1; i >= 0; i--) {
            View v = mBackdropViews.get(i).get();
            if (v == null || !v.isAttachedToWindow()) {
                mBackdropViews.remove(i);
                continue;
            }
            if (!v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0) continue;
            v.getLocationInWindow(mTmpLoc);
            int l = mTmpLoc[0] - mRootLoc[0];
            int t = mTmpLoc[1] - mRootLoc[1];
            mPanelRect.union(l, t, l + v.getWidth(), t + v.getHeight());
        }

        // Include visible candidates bar if present.
        View candidatesArea = mCandidatesAreaRef != null ? mCandidatesAreaRef.get() : null;
        if (candidatesArea != null && candidatesArea.isShown() && candidatesArea.getHeight() > 0) {
            candidatesArea.getLocationInWindow(mTmpLoc);
            int l = mTmpLoc[0] - mRootLoc[0];
            int t = mTmpLoc[1] - mRootLoc[1];
            mPanelRect.union(l, t, l + candidatesArea.getWidth(), t + candidatesArea.getHeight());
        }

        // Fallback to inputArea itself if no child backdrop view was detected.
        if (mPanelRect.isEmpty() && inputArea.getHeight() <= Math.round(rootH * 0.78f)) {
            inputArea.getLocationInWindow(mTmpLoc);
            int l = mTmpLoc[0] - mRootLoc[0];
            int t = mTmpLoc[1] - mRootLoc[1];
            mPanelRect.set(l, t, l + inputArea.getWidth(), t + inputArea.getHeight());
        }

        if (mPanelRect.isEmpty()) return false;

        mPanelRect.intersect(0, 0, rootW, rootH);
        if (mPanelRect.isEmpty()) return false;

        int navBottom = getNavBottomInset(root);
        int dockTolerance = navBottom + Math.round(24f * mDensity);
        mDocked = mPanelRect.width() >= Math.round(rootW * 0.92f)
                && mPanelRect.bottom >= rootH - dockTolerance;
        if (mDocked) {
            mPanelRect.left = 0;
            mPanelRect.right = rootW;
            mPanelRect.bottom = rootH;
        }
        return !mPanelRect.isEmpty();
    }

    private int getNavBottomInset(View root) {
        WindowInsets insets = root.getRootWindowInsets();
        if (insets != null) {
            int nav = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.navigationBars() | WindowInsets.Type.captionBar()).bottom;
            if (nav > 0) return nav;
        }
        View navBg = root.findViewById(com.android.internal.R.id.navigationBarBackground);
        if (navBg != null && navBg.getHeight() > 0) return navBg.getHeight();
        return Math.round(48f * mDensity);
    }

    private int effectiveThemeColor(View root) {
        if (mHasSampledColor) return mSampledColor;
        int uiMode = root.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        return (uiMode == Configuration.UI_MODE_NIGHT_YES)
                ? FALLBACK_DARK_COLOR : FALLBACK_LIGHT_COLOR;
    }

    private boolean isLightTheme(View root) {
        return Color.luminance(effectiveThemeColor(root)) >= 0.45f;
    }

    private BackdropInfo analyzeDrawable(Drawable d) {
        BackdropInfo cached = mDrawableCache.get(d);
        if (cached != null) return cached;
        BackdropInfo info = computeDrawableInfo(d, 0);
        mDrawableCache.put(d, info);
        return info;
    }

    private static BackdropInfo computeDrawableInfo(Drawable d, int depth) {
        if (d == null || depth > 5) return BackdropInfo.TRANSPARENT;
        int alpha = d.getAlpha();
        if (alpha < 0x40) return BackdropInfo.TRANSPARENT;

        if (d instanceof ColorDrawable cd) {
            int c = cd.getColor();
            int effAlpha = (Color.alpha(c) * alpha) / 255;
            if (effAlpha < 0x40) return BackdropInfo.TRANSPARENT;
            return new BackdropInfo(true, true, c | 0xFF000000);
        }
        if (d instanceof GradientDrawable gd) {
            ColorStateList csl = gd.getColor();
            if (csl != null) {
                int c = csl.getDefaultColor();
                int effAlpha = (Color.alpha(c) * alpha) / 255;
                if (effAlpha < 0x40) return BackdropInfo.TRANSPARENT;
                return new BackdropInfo(true, true, c | 0xFF000000);
            }
            int[] colors = gd.getColors();
            if (colors != null && colors.length > 0) {
                int c = colors[0];
                int effAlpha = (Color.alpha(c) * alpha) / 255;
                if (effAlpha < 0x40) return BackdropInfo.TRANSPARENT;
                return new BackdropInfo(true, true, c | 0xFF000000);
            }
        }
        if (d instanceof DrawableWrapper wrapper) {
            return computeDrawableInfo(wrapper.getDrawable(), depth + 1);
        }
        if (d instanceof DrawableContainer container) {
            return computeDrawableInfo(container.getCurrent(), depth + 1);
        }
        if (d instanceof LayerDrawable layers) {
            for (int i = 0; i < layers.getNumberOfLayers(); i++) {
                if (layers.getId(i) == android.R.id.mask) continue;
                BackdropInfo sub = computeDrawableInfo(layers.getDrawable(i), depth + 1);
                if (sub.opaque) return sub;
            }
            return BackdropInfo.TRANSPARENT;
        }

        // Probe custom / bitmap / 9-patch drawables via a tiny 4x4 sample to detect solid themes
        // vs custom photo wallpapers and extract the exact theme color.
        if (d instanceof BitmapDrawable || d instanceof NinePatchDrawable
                || d instanceof PaintDrawable || d instanceof ShapeDrawable
                || d.getOpacity() != PixelFormat.TRANSPARENT) {
            return probeDrawablePixels(d);
        }
        return BackdropInfo.TRANSPARENT;
    }

    private static BackdropInfo probeDrawablePixels(Drawable d) {
        Rect savedBounds = new Rect(d.getBounds());
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, 4, 4);
            d.draw(c);
            int minR = 255, maxR = 0, minG = 255, maxG = 0, minB = 255, maxB = 0;
            long sumR = 0, sumG = 0, sumB = 0, sumA = 0;
            int count = 0;
            for (int y = 0; y < 4; y++) {
                for (int x = 0; x < 4; x++) {
                    int p = bmp.getPixel(x, y);
                    int a = Color.alpha(p);
                    sumA += a;
                    if (a >= 0x40) {
                        int r = Color.red(p);
                        int g = Color.green(p);
                        int b = Color.blue(p);
                        sumR += r;
                        sumG += g;
                        sumB += b;
                        if (r < minR) minR = r;
                        if (r > maxR) maxR = r;
                        if (g < minG) minG = g;
                        if (g > maxG) maxG = g;
                        if (b < minB) minB = b;
                        if (b > maxB) maxB = b;
                        count++;
                    }
                }
            }
            if (count < 8 || (sumA / 16) < 0x40) {
                return BackdropInfo.TRANSPARENT;
            }
            int avgColor = Color.rgb((int) (sumR / count), (int) (sumG / count),
                    (int) (sumB / count));
            int spread = Math.max(maxR - minR, Math.max(maxG - minG, maxB - minB));
            return new BackdropInfo(true, spread <= 38, avgColor);
        } catch (RuntimeException ignored) {
            return BackdropInfo.TRANSPARENT;
        } finally {
            d.setBounds(savedBounds);
            if (bmp != null) bmp.recycle();
        }
    }

    private static final class BackdropInfo {
        static final BackdropInfo TRANSPARENT = new BackdropInfo(false, false, 0);
        final boolean opaque;
        final boolean uniform;
        final int color;

        BackdropInfo(boolean opaque, boolean uniform, int color) {
            this.opaque = opaque;
            this.uniform = uniform;
            this.color = color;
        }
    }

    /**
     * Attached to the IME window's {@code DecorView}: draws the single unified cross-window
     * frosted glass blur + translucent theme tint + subtle top glass sheen/hairline behind the
     * keyboard panel before any children draw.
     */
    private final class RootFrostDecoration implements View.PickedDrawDecoration {
        private final Paint mTintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mVeilPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mSheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRectF = new RectF();
        private final RectF mSheenRectF = new RectF();

        private BackgroundBlurDrawable mBlur;
        private ViewRootImpl mBlurRoot;
        private int mSheenTop = Integer.MIN_VALUE;
        private boolean mSheenLight;

        RootFrostDecoration() {
            mRimPaint.setStyle(Paint.Style.STROKE);
        }

        void hideBlur() {
            if (mBlur != null) {
                mBlur.setVisible(false, false);
            }
            mLastDrawnPanelRect.setEmpty();
        }

        @Override
        public int onPreDraw(View view, Canvas canvas) {
            if (!updatePanelRect(view) || !canvas.isHardwareAccelerated()) {
                hideBlur();
                return 0;
            }
            ViewRootImpl vri = view.getViewRootImpl();
            if (vri == null) {
                hideBlur();
                return 0;
            }
            if (mBlur == null || mBlurRoot != vri) {
                hideBlur();
                mBlur = vri.createBackgroundBlurDrawable();
                // Default SRC clears transparent window pixels so SurfaceFlinger blur composites
                // cleanly over the app / wallpaper underneath.
                mBlur.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
                mBlur.setColor(Color.TRANSPARENT);
                mBlurRoot = vri;
            }

            mLastDrawnPanelRect.set(mPanelRect);
            float radius = mDocked ? 0f : FLOATING_CORNER_DP * mDensity;
            int blurPx = Math.round(BLUR_RADIUS_DP * mDensity);

            mBlur.setVisible(true, false);
            mBlur.setAlpha(255);
            mBlur.setBlurRadius(blurPx);
            mBlur.setCornerRadius(radius);
            mBlur.setBounds(mPanelRect);
            mBlur.draw(canvas);

            int themeColor = effectiveThemeColor(view);
            boolean light = Color.luminance(themeColor) >= 0.45f;
            int tintAlpha = light ? LIGHT_TINT_ALPHA : DARK_TINT_ALPHA;
            mTintPaint.setColor(Color.argb(tintAlpha,
                    Color.red(themeColor), Color.green(themeColor), Color.blue(themeColor)));
            mVeilPaint.setColor(light ? LIGHT_VEIL_COLOR : DARK_VEIL_COLOR);

            mRectF.set(mPanelRect);
            if (radius > 0f) {
                canvas.drawRoundRect(mRectF, radius, radius, mTintPaint);
                canvas.drawRoundRect(mRectF, radius, radius, mVeilPaint);
            } else {
                canvas.drawRect(mRectF, mTintPaint);
                canvas.drawRect(mRectF, mVeilPaint);
            }

            // Subtle frosted top sheen + 1dp specular hairline along the top glass edge.
            float sheenH = Math.min(TOP_SHEEN_DP * mDensity, mRectF.height() * 0.25f);
            if (mSheenTop != mPanelRect.top || mSheenLight != light) {
                mSheenTop = mPanelRect.top;
                mSheenLight = light;
                mSheenPaint.setShader(new LinearGradient(
                        0f, mPanelRect.top, 0f, mPanelRect.top + sheenH,
                        light ? LIGHT_SHEEN_TOP : DARK_SHEEN_TOP,
                        Color.TRANSPARENT,
                        Shader.TileMode.CLAMP));
            }
            mSheenRectF.set(mRectF.left, mRectF.top, mRectF.right, mRectF.top + sheenH);
            if (radius > 0f) {
                int sc = canvas.save();
                canvas.clipRect(mSheenRectF);
                canvas.drawRoundRect(mRectF, radius, radius, mSheenPaint);
                canvas.restoreToCount(sc);

                float stroke = Math.max(1f, HAIRLINE_DP * mDensity);
                mRimPaint.setStrokeWidth(stroke);
                mRimPaint.setColor(light ? LIGHT_HAIRLINE_COLOR : DARK_HAIRLINE_COLOR);
                mRectF.inset(stroke * 0.5f, stroke * 0.5f);
                canvas.drawRoundRect(mRectF, Math.max(0f, radius - stroke * 0.5f),
                        Math.max(0f, radius - stroke * 0.5f), mRimPaint);
            } else {
                canvas.drawRect(mSheenRectF, mSheenPaint);

                float stroke = Math.max(1f, HAIRLINE_DP * mDensity);
                mRimPaint.setStrokeWidth(stroke);
                mRimPaint.setColor(light ? LIGHT_HAIRLINE_COLOR : DARK_HAIRLINE_COLOR);
                float y = mRectF.top + stroke * 0.5f;
                canvas.drawLine(mRectF.left, y, mRectF.right, y, mRimPaint);
            }

            return 0;
        }

        @Override
        public void onPostDraw(View view, Canvas canvas, int token) {
        }
    }

    /** Suppresses opaque stacked panel backgrounds or the nav bar color view while frosted. */
    private final class BackdropSuppressDecoration implements View.PickedDrawDecoration {
        final int mSkipFlag;
        final boolean mDockedOnly;

        BackdropSuppressDecoration(int skipFlag, boolean dockedOnly) {
            mSkipFlag = skipFlag;
            mDockedOnly = dockedOnly;
        }

        @Override
        public int onPreDraw(View view, Canvas canvas) {
            if (!isActive() || mPanelRect.isEmpty()) return 0;
            if (mDockedOnly && !mDocked) return 0;
            return mSkipFlag;
        }

        @Override
        public void onPostDraw(View view, Canvas canvas, int token) {
        }
    }

    /** Blends custom user photo keyboard themes translucently over the live frosted blur. */
    private final class PhotoFrostDecoration implements View.PickedDrawDecoration {
        private int mSaveCount = -1;

        @Override
        public int onPreDraw(View view, Canvas canvas) {
            if (!isActive() || mPanelRect.isEmpty()) {
                mSaveCount = -1;
                return 0;
            }
            mSaveCount = canvas.saveLayerAlpha(
                    view.getScrollX(), view.getScrollY(),
                    view.getScrollX() + view.getWidth(), view.getScrollY() + view.getHeight(),
                    PHOTO_LAYER_ALPHA);
            return 1;
        }

        @Override
        public void onPostDraw(View view, Canvas canvas, int token) {
            if (token != 0 && mSaveCount >= 0) {
                canvas.restoreToCount(mSaveCount);
                mSaveCount = -1;
            }
        }
    }

    /**
     * Softens opaque key-cap backgrounds idempotently to translucent frosted tiles while keeping
     * all key text and icons at 100% full opacity.
     */
    private final class KeyCapFrostDecoration implements View.PickedDrawDecoration {
        private Drawable mLastDrawable;

        @Override
        public int onPreDraw(View view, Canvas canvas) {
            Drawable bg = view.getBackground();
            if (bg == null) return 0;
            mLastDrawable = bg;

            if (!isActive() || mPanelRect.isEmpty()) {
                restore();
                return 0;
            }

            Integer stock = mKeyStockAlphas.get(bg);
            if (stock == null) {
                stock = bg.getAlpha();
                mKeyStockAlphas.put(bg, stock);
            }
            if (stock < MIN_OPAQUE_KEY_ALPHA) {
                return 0;
            }
            View root = getRoot();
            int target = (root != null && isLightTheme(root))
                    ? LIGHT_KEY_CAP_ALPHA : DARK_KEY_CAP_ALPHA;
            if (bg.getAlpha() != target) {
                bg.setAlpha(target);
            }
            return 0;
        }

        @Override
        public void onPostDraw(View view, Canvas canvas, int token) {
        }

        void restore() {
            Drawable bg = mLastDrawable;
            if (bg == null) return;
            Integer stock = mKeyStockAlphas.get(bg);
            if (stock != null && bg.getAlpha() != stock) {
                bg.setAlpha(stock);
            }
        }
    }
}
