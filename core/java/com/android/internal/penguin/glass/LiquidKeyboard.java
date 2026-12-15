/*
 * SPDX-FileCopyrightText: 2026 Miku-Picked UI
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Native framework port of LiquidGboard (github.com/SenthilOMG1/LiquidGboard, GPL-3.0) for the
 * default Gboard IME window, paired with Miku-Picked UI's SurfaceFlinger Liquid Glass blur
 * regions. Shader maths adapted from QWEA0/Liquid-Glass-Android (MIT) and iyinchao's
 * liquid-glass-studio (MIT).
 */

package com.android.internal.penguin.glass;

import android.animation.ValueAnimator;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableContainer;
import android.graphics.drawable.DrawableWrapper;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.inputmethodservice.InputMethodService;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Layout;
import android.util.Log;
import android.util.SparseArray;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewRootImpl;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.widget.ImageView;
import android.widget.TextView;

import com.android.internal.graphics.drawable.BackgroundBlurDrawable;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.WeakHashMap;

/**
 * Miku-Picked UI: Native LiquidGboard engine for the default keyboard (Gboard).
 *
 * <p>Strips Gboard's opaque skin, key foreground shapes, InputView gesture-bar paint, and IME
 * navigation-bar fills, replacing the keyboard body with a real cross-window SurfaceFlinger blur /
 * Liquid Glass slab ({@link BodyDrawable}, 26 dp top corners, 70 px blur) and every {@code
 * SoftKeyView} with LiquidGboard's AGSL glass lens ({@link KeyDrawable}), gravity-driven tilt
 * lighting, 120 Hz spring press + magnifying lens refraction + liquid key fusion, emoji/GIF grid
 * clipping, and frosted glass key-preview / accent-picker popups.
 *
 * <p>Controlled live by {@code Settings.Secure.picked_frosted_keyboard} (default {@code 1}).
 *
 * @hide
 */
public final class LiquidKeyboard {

    private static final String TAG = "LiquidKeyboard";
    public static final String SETTING_ENABLED = "picked_frosted_keyboard";

    private static final int TAG_DONE = 0x6c6b0001;
    private static final int TAG_CAP = 0x6c6b0002;
    private static final int TAG_CAP_R = 0x6c6b0003;
    private static final int TAG_GOO = 0x6c6b0004;
    private static final int TAG_LENS = 0x6c6b0005;
    private static final int TAG_LENS_SHADER = 0x6c6b0006;
    private static final int TAG_CLIPPED = 0x6c6b0007;
    private static final int TAG_POPUP_TARGET = 0x6c6b0008;
    private static final int TAG_POPUP_ORIG_BG = 0x6c6b0009;
    private static final int TAG_PAD_KILLED = 0x6c6b000a;
    private static final int TAG_WIN_INIT = 0x6c6b000b;
    private static final int TAG_HINT_SIG = 0x6c6b000c;

    private static final float HEADER_DROP_DP = 2.5f;

    // ---- AGSL shaders from SenthilOMG1/LiquidGboard (Universal.java) ----

    private static final String CAP_SHADER = ""
            + "uniform float2 size;\n"
            + "uniform float radius;\n"
            + "uniform float dark;\n"
            + "uniform float2 light;\n"
            + "uniform float press;\n"
            + "uniform float dp;\n"
            + "uniform float density;\n"
            + "uniform float merge;\n"
            + "uniform float4 rectB;\n"
            + "uniform float radiusB;\n"
            + "uniform float k;\n"
            + "float sdRound(float2 p, float2 b, float r) {\n"
            + "  float2 q = abs(p) - b + r;\n"
            + "  return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;\n"
            + "}\n"
            + "float sminf(float a, float b, float kk) {\n"
            + "  if (kk <= 0.0001) return min(a, b);\n"
            + "  float h = clamp(0.5 + 0.5 * (b - a) / kk, 0.0, 1.0);\n"
            + "  return mix(b, a, h) - kk * h * (1.0 - h);\n"
            + "}\n"
            + "float field(float2 xy) {\n"
            + "  float dA = sdRound(xy - size * 0.5, size * 0.5, radius);\n"
            + "  if (merge < 0.5) return dA;\n"
            + "  float2 cb = (rectB.xy + rectB.zw) * 0.5;\n"
            + "  float dB = sdRound(xy - cb, (rectB.zw - rectB.xy) * 0.5, radiusB);\n"
            + "  return sminf(dA, dB, k);\n"
            + "}\n"
            + "half4 main(float2 xy) {\n"
            + "  float d = field(xy);\n"
            + "  float aa = 1.0 - smoothstep(-0.75, 0.75, d);\n"
            + "  if (aa <= 0.0) return half4(0);\n"
            + "  float e = 0.5;\n"
            + "  float2 g = float2(field(xy + float2(e, 0)) - field(xy - float2(e, 0)),\n"
            + "                    field(xy + float2(0, e)) - field(xy - float2(0, e)));\n"
            + "  float2 n = normalize(g + 1e-5);\n"
            + "  float2 c = size * 0.5;\n"
            + "  float2 p = xy - c;\n"
            + "  float v = clamp(xy.y / max(size.y, 1.0), 0.0, 1.0);\n"
            + "  float depth = max(-d, 0.0);\n"
            + "  float body = (mix(0.15, 0.10, v) + 0.08 * press) * density;\n"
            + "  if (dark < 0.5) body = min(0.9, (mix(0.50, 0.40, v) + 0.10 * press) * mix(1.0, density, 0.5));\n"
            + "  float2 ld = -normalize(light + 1e-5);\n"
            + "  float cs = dot(n, ld);\n"
            + "  float facing = max(cs, 0.0);\n"
            + "  float fres = pow(1.0 - clamp(depth / (1.3 * dp), 0.0, 1.0), 3.0);\n"
            + "  float rimLit = fres * (0.16 + 0.34 * facing);\n"
            + "  float lobe = pow(cs * cs, 1.4);\n"
            + "  float side = mix(0.30, 1.0, smoothstep(-0.15, 0.15, cs));\n"
            + "  float glareGeo = pow(1.0 - clamp(depth / (3.2 * dp), 0.0, 1.0), 2.2);\n"
            + "  float glare = lobe * side * glareGeo * (0.62 - 0.14 * dark) * (1.0 - 0.35 * press);\n"
            + "  float bevel = smoothstep(0.0, 1.0, 1.0 - clamp(depth / (6.0 * dp), 0.0, 1.0)) * facing * 0.06;\n"
            + "  float ang = atan(n.y, n.x);\n"
            + "  float3 spectrum = 0.5 + 0.5 * cos(ang * 2.0 + float3(0.0, 2.094, 4.188));\n"
            + "  float fringe = fres * facing * 0.07;\n"
            + "  float pool = press * exp(-dot(p / max(c, float2(1.0)), p / max(c, float2(1.0))) * 1.6) * 0.16;\n"
            + "  float glow = clamp(body + rimLit + glare + bevel + pool, 0.0, 1.0);\n"
            + "  float bandIn = smoothstep(0.6 * dp, 1.4 * dp, depth);\n"
            + "  float bandOut = 1.0 - smoothstep(2.2 * dp, 4.2 * dp, depth);\n"
            + "  float band = bandIn * bandOut * (0.07 + 0.07 * dark) * (1.0 - 0.6 * facing);\n"
            + "  float3 col = float3(1.0) * glow + (spectrum - 0.5) * fringe;\n"
            + "  float a = clamp(glow + fringe * 0.5 + band * (1.0 - glow), 0.0, 1.0);\n"
            + "  col = clamp(col, float3(0.0), float3(a));\n"
            + "  return half4(half3(col) * half(aa), half(a * aa));\n"
            + "}\n";

    private static final String LENS_SHADER = ""
            + "uniform shader content;\n"
            + "uniform float2 size;\n"
            + "uniform float2 at;\n"
            + "uniform float k;\n"
            + "half4 main(float2 xy) {\n"
            + "  float2 d = xy - at;\n"
            + "  float r = length(d) / max(min(size.x, size.y) * 0.55, 1.0);\n"
            + "  float bulge = k * 0.20 * exp(-r * r * 1.8);\n"
            + "  float2 base = at + d * (1.0 - bulge);\n"
            + "  float2 disp = d * k * 0.012 * smoothstep(0.2, 0.9, r);\n"
            + "  half4 m = content.eval(base);\n"
            + "  half4 sr = content.eval(base + disp);\n"
            + "  half4 sb = content.eval(base - disp);\n"
            + "  half a = max(m.a, max(sr.a, sb.a));\n"
            + "  return half4(min(half3(sr.r, m.g, sb.b), half3(a)), a);\n"
            + "}\n";

    // ---- Process-wide shared state (Gboard runs in one process) ----

    private static final HashMap<Integer, String> sIdNames = new HashMap<>();
    private static final HashMap<Class<?>, Boolean> sEffectCls = new HashMap<>();
    private static volatile boolean sShaderBroken;
    private static int sShaderFailures;
    private static volatile boolean sLensBroken;
    private static volatile Boolean sThemeDark;
    private static volatile boolean sHintsOn;
    private static int sGeneration;

    // Gravity tilt light (active only while main keyboard window is visible)
    private static volatile float sLightX = 0.35f;
    private static volatile float sLightY = 0.94f;
    private static SensorManager sSensorManager;
    private static boolean sSensorListening;
    private static long sLastTiltInvalidate;
    private static final ArrayList<WeakReference<View>> sTiltKeys = new ArrayList<>();

    private static final SensorEventListener sGravityListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent e) {
            float gx = -e.values[0] / 9.81f;
            float gy = e.values[1] / 9.81f;
            float nx = 0.8f * sLightX + 0.2f * Math.max(-1f, Math.min(1f, gx * 1.4f + 0.2f));
            float ny = 0.8f * sLightY + 0.2f * (0.75f + 0.25f * Math.max(-1f, Math.min(1f, gy)));
            float moved = Math.abs(nx - sLightX) + Math.abs(ny - sLightY);
            sLightX = nx;
            sLightY = ny;
            long now = SystemClock.uptimeMillis();
            if (moved > 0.03f && now - sLastTiltInvalidate > 50L) {
                sLastTiltInvalidate = now;
                for (int i = sTiltKeys.size() - 1; i >= 0; i--) {
                    View k = sTiltKeys.get(i).get();
                    if (k == null) {
                        sTiltKeys.remove(i);
                        continue;
                    }
                    if (k.isShown() && k.getBackground() instanceof KeyDrawable) {
                        k.getBackground().invalidateSelf();
                    }
                }
            }
        }

        @Override
        public void onAccuracyChanged(Sensor s, int accuracy) {}
    };

    private static void setTiltLight(Context c, boolean on) {
        if (sShaderBroken) on = false;
        try {
            if (sSensorManager == null) {
                sSensorManager = (SensorManager) c.getApplicationContext()
                        .getSystemService(Context.SENSOR_SERVICE);
            }
            if (sSensorManager == null) return;
            if (on && !sSensorListening) {
                Sensor g = sSensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY);
                if (g != null) {
                    sSensorListening = sSensorManager.registerListener(
                            sGravityListener, g, SensorManager.SENSOR_DELAY_UI);
                }
            } else if (!on && sSensorListening) {
                sSensorManager.unregisterListener(sGravityListener);
                sSensorListening = false;
            }
        } catch (Throwable ignored) {
        }
    }

    // ---- Per-window instance state ----

    private final Context mContext;
    private final String mPackage;
    private final boolean mIsImeWindow;
    private final float mDensity;
    private final Handler mMainHandler;
    private final ContentObserver mObserver;

    private boolean mDestroyed;
    private boolean mEnabled;
    private boolean mIsDefaultIme;
    private volatile int mWindowFormat;
    private Drawable mWindowBackground;
    private int mNavBarColor;
    private boolean mHasAddedFlag;

    private WeakReference<View> mHostRef;
    private WeakReference<View> mInputViewRef;
    private WeakReference<Window> mImeWindowRef;
    private WeakReference<View> mImeNavFrameRef;

    private final WeakHashMap<View, String> mStyled = new WeakHashMap<>();
    private final WeakHashMap<View, float[]> mRowBand = new WeakHashMap<>();
    private final ArrayList<View> mCurrentKeys = new ArrayList<>();
    private final ArrayList<ViewGroup> mTracks = new ArrayList<>();
    private final ArrayList<WeakReference<View>> mClippedScrollers = new ArrayList<>();
    private final SparseArray<View> mPointerKeys = new SparseArray<>();
    private final int[] mTmpLoc = new int[2];

    private float mStdKeyW;
    private int mSkinW;
    private int mClipHeadBottom = -1;
    private int mClipBarTop = Integer.MAX_VALUE;
    private long mLastApplyMs;
    private long mGuardRanAt;
    private long mNavBarAt;
    private int mLastLayoutSig;
    private boolean mApplyScheduled;
    private boolean mPreDrawAttached;

    private final Runnable mRestyleRunnable;

    private final ViewTreeObserver.OnPreDrawListener mPreDrawGuard = () -> {
        try {
            guardFrame();
        } catch (Throwable ignored) {
        }
        return true;
    };

    private final ViewTreeObserver.OnWindowVisibilityChangeListener mWinVisListener;

    private LiquidKeyboard(Context context, String pkg, boolean isImeWindow) {
        mContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        mPackage = pkg;
        mIsImeWindow = isImeWindow;
        mRestyleRunnable = () -> {
            mApplyScheduled = false;
            if (mDestroyed) return;
            View host = mHostRef != null ? mHostRef.get() : null;
            if (host == null || !host.isAttachedToWindow()) return;
            try {
                if (mIsImeWindow) {
                    applyMain(host);
                } else {
                    applyPopup(host);
                }
            } catch (Throwable t) {
                Log.w(TAG, "apply failed", t);
            }
        };
        mWinVisListener = vis -> {
            try {
                boolean shown = (vis == View.VISIBLE);
                if (mIsImeWindow) {
                    setTiltLight(mContext, shown && isActive());
                    onMainWindowVisibility(shown);
                }
            } catch (Throwable ignored) {
            }
        };
        mDensity = context.getResources().getDisplayMetrics().density;
        mMainHandler = new Handler(Looper.getMainLooper());
        readSettings();
        mObserver = new ContentObserver(mMainHandler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                if (mDestroyed) return;
                boolean was = isActive();
                readSettings();
                boolean now = isActive();
                if (was != now) {
                    sGeneration++;
                    if (!now) {
                        restoreAll();
                    } else {
                        mStyled.clear();
                        scheduleApply(0L);
                    }
                }
            }
        };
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

    /** Creates the controller for the default Gboard IME window or its popup sub-windows. */
    public static LiquidKeyboard create(Context context, boolean isImeWindow) {
        if (context == null || Process.myUid() < Process.FIRST_APPLICATION_UID) return null;
        try {
            String pkg = context.getPackageName();
            if (!"com.google.android.inputmethod.latin".equals(pkg)) return null;
            return new LiquidKeyboard(context, pkg, isImeWindow);
        } catch (RuntimeException e) {
            return null;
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
                mIsDefaultIme = true;
            }
        } catch (RuntimeException e) {
            mEnabled = true;
            mIsDefaultIme = true;
        }
    }

    private boolean isActive() {
        return !mDestroyed && mEnabled && mIsDefaultIme;
    }

    /** Called by {@link ViewRootImpl} after layout. */
    public void onLayout(View host) {
        if (mDestroyed || !(host instanceof ViewGroup)) return;
        View prevHost = mHostRef != null ? mHostRef.get() : null;
        if (prevHost != host) {
            detachListeners(prevHost);
            mHostRef = new WeakReference<>(host);
            mPreDrawAttached = false;
        }
        if (!mPreDrawAttached && host.isAttachedToWindow()) {
            mPreDrawAttached = true;
            ViewTreeObserver vto = host.getViewTreeObserver();
            vto.addOnPreDrawListener(mPreDrawGuard);
            if (mIsImeWindow) {
                vto.addOnWindowVisibilityChangeListener(mWinVisListener);
            }
        }
        if (!isActive()) return;
        if (host.getVisibility() != View.VISIBLE || host.getWidth() <= 0 || host.getHeight() <= 0) {
            if (mIsImeWindow) {
                setBodyBlurVisible(false);
            }
            return;
        }

        if (mIsImeWindow) {
            View inputView = resolveInputView(host);
            if (inputView == null || !inputView.isShown() || inputView.getWidth() <= 0) {
                setBodyBlurVisible(false);
                return;
            }
            if (hasFreshKeys((ViewGroup) inputView, inputView.getWidth())) {
                mMainHandler.removeCallbacks(mRestyleRunnable);
                mApplyScheduled = false;
                try {
                    applyMain(host);
                } catch (Throwable t) {
                    Log.w(TAG, "applyMain failed", t);
                }
                return;
            }
            int sig = layoutSig(inputView, 0);
            if (sig == mLastLayoutSig && inputView.getBackground() instanceof BodyDrawable) {
                return;
            }
            mLastLayoutSig = sig;
            long wait = Math.max(0L, 40L - (SystemClock.uptimeMillis() - mLastApplyMs));
            scheduleApply(wait);
        } else {
            scheduleApply(0L);
        }
    }

    private void scheduleApply(long delayMs) {
        if (mApplyScheduled && delayMs > 0L) return;
        mMainHandler.removeCallbacks(mRestyleRunnable);
        mApplyScheduled = true;
        if (delayMs <= 0L) {
            mMainHandler.post(mRestyleRunnable);
        } else {
            mMainHandler.postDelayed(mRestyleRunnable, delayMs);
        }
    }

    /** Passive touch observer called by {@link ViewRootImpl} for 120 Hz liquid key press & merge. */
    public void onTouch(MotionEvent ev) {
        if (!mIsImeWindow || !isActive() || ev == null) return;
        View inputView = mInputViewRef != null ? mInputViewRef.get() : null;
        if (inputView == null || !inputView.isShown() || mCurrentKeys.isEmpty()) return;

        int action = ev.getActionMasked();
        int idx = ev.getActionIndex();
        inputView.getLocationInWindow(mTmpLoc);
        float ox = mTmpLoc[0];
        float oy = mTmpLoc[1];

        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int pid = ev.getPointerId(idx);
                float rx = ev.getX(idx) - ox;
                float ry = ev.getY(idx) - oy;
                View hit = hitKey(inputView, rx, ry);
                if (hit != null) {
                    mPointerKeys.put(pid, hit);
                    KeyGoo.down(inputView, hit, rx, ry);
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                for (int i = 0; i < ev.getPointerCount(); i++) {
                    int pid = ev.getPointerId(i);
                    View k = mPointerKeys.get(pid);
                    if (k != null && k.isAttachedToWindow()) {
                        KeyGoo.move(inputView, k, ev.getX(i) - ox, ev.getY(i) - oy);
                    }
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int pid = ev.getPointerId(idx);
                View k = mPointerKeys.get(pid);
                mPointerKeys.remove(pid);
                if (k != null) KeyGoo.up(k);
                break;
            }
            case MotionEvent.ACTION_CANCEL: {
                for (int i = 0; i < mPointerKeys.size(); i++) {
                    View k = mPointerKeys.valueAt(i);
                    if (k != null) KeyGoo.up(k);
                }
                mPointerKeys.clear();
                break;
            }
            default:
                break;
        }
    }

    private View hitKey(View root, float rx, float ry) {
        for (int i = 0, n = mCurrentKeys.size(); i < n; i++) {
            View k = mCurrentKeys.get(i);
            if (k == null || !k.isShown() || k.getWidth() <= 0 || k.getHeight() <= 0) continue;
            float[] p = KeyGoo.local(root, k, rx, ry);
            if (p[0] >= 0f && p[0] <= k.getWidth() && p[1] >= 0f && p[1] <= k.getHeight()) {
                return k;
            }
        }
        return null;
    }

    /** Called by {@link ViewRootImpl#doDie()}. */
    public void destroy() {
        if (mDestroyed) return;
        mDestroyed = true;
        mMainHandler.removeCallbacks(mRestyleRunnable);
        try {
            mContext.getContentResolver().unregisterContentObserver(mObserver);
        } catch (RuntimeException ignored) {
        }
        if (mIsImeWindow) {
            setTiltLight(mContext, false);
        }
        View host = mHostRef != null ? mHostRef.get() : null;
        detachListeners(host);
        restoreAll();
    }

    private void detachListeners(View host) {
        if (host != null && mPreDrawAttached) {
            try {
                ViewTreeObserver vto = host.getViewTreeObserver();
                if (vto.isAlive()) {
                    vto.removeOnPreDrawListener(mPreDrawGuard);
                    if (mIsImeWindow) {
                        vto.removeOnWindowVisibilityChangeListener(mWinVisListener);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        mPreDrawAttached = false;
    }

    private void restoreAll() {
        setTiltLight(mContext, false);
        releaseClips();
        for (int i = 0; i < mPointerKeys.size(); i++) {
            View k = mPointerKeys.valueAt(i);
            if (k != null) KeyGoo.up(k);
        }
        mPointerKeys.clear();
        View inputView = mInputViewRef != null ? mInputViewRef.get() : null;
        if (inputView != null) {
            restorePaddingFill(inputView);
            if (inputView.getBackground() instanceof BodyDrawable bd) {
                bd.setBlurVisible(false);
                inputView.setBackground(null);
            }
            for (View k : mCurrentKeys) {
                if (k == null) continue;
                k.setRenderEffect(null);
                k.setScaleX(1f);
                k.setScaleY(1f);
                k.setTranslationX(0f);
                k.setTranslationY(0f);
                k.setTranslationZ(0f);
                if (k.getBackground() instanceof KeyDrawable) {
                    k.setBackground(null);
                }
            }
            inputView.requestLayout();
            inputView.invalidate();
        }
        mCurrentKeys.clear();
        mStyled.clear();
        mRowBand.clear();

        // Restore the window-level changes made by makeWindowTranslucent so the
        // keyboard goes back to its normal opaque state when liquid glass is disabled.
        if (mImeWindowRef != null) {
            Window w = mImeWindowRef.get();
            try {
                if (w.getDecorView() != null) w.getDecorView().setTag(TAG_WIN_INIT, null);
                w.setFormat(mWindowFormat);
                if (mWindowBackground != null) {
                    w.setBackgroundDrawable(mWindowBackground);
                } else {
                    w.setBackgroundDrawable(new ColorDrawable(Color.WHITE));
                }
                w.setNavigationBarColor(mNavBarColor);
                w.setNavigationBarDividerColor(Color.TRANSPARENT);
                w.setNavigationBarContrastEnforced(false);
                w.getDecorView().setBackground(mWindowBackground);
                if (!mHasAddedFlag) {
                    w.getAttributes().flags &= ~WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void setBodyBlurVisible(boolean visible) {
        View inputView = mInputViewRef != null ? mInputViewRef.get() : null;
        if (inputView != null && inputView.getBackground() instanceof BodyDrawable bd) {
            bd.setBlurVisible(visible);
        }
    }

    private void onMainWindowVisibility(boolean shown) {
        View inputView = mInputViewRef != null ? mInputViewRef.get() : null;
        if (!shown) {
            setBodyBlurVisible(false);
            for (View k : mCurrentKeys) {
                if (k == null) continue;
                if (k.getBackground() instanceof KeyDrawable kd) {
                    kd.merge(null, 0f, 0f);
                    kd.hide(false);
                }
                applyLens(k, 0f, 0f, 0f);
            }
            return;
        }
        if (!isActive()) return;
        if (inputView != null) {
            if (inputView.getBackground() instanceof BodyDrawable bd) {
                bd.setBlurVisible(true);
                bd.retryBlur();
            }
            navBar(inputView);
            mStyled.remove(inputView);
            scheduleApply(0L);
            mMainHandler.postDelayed(() -> {
                if (!mDestroyed && isActive()) {
                    View iv = mInputViewRef != null ? mInputViewRef.get() : null;
                    if (iv != null) {
                        navBar(iv);
                        mStyled.remove(iv);
                        scheduleApply(0L);
                    }
                }
            }, 180L);
        }
    }

    // ---- Main keyboard pass (ported from LiquidGboard Glass.apply) ----

    private View resolveInputView(View host) {
        View cached = mInputViewRef != null ? mInputViewRef.get() : null;
        if (cached != null && cached.isAttachedToWindow() && cached.getRootView() == host) {
            return cached;
        }
        View inputArea = host.findViewById(android.R.id.inputArea);
        View search = (inputArea != null) ? inputArea : host;
        View found = findByClassSuffix(search, ".InputView");
        if (found == null && inputArea instanceof ViewGroup g && g.getChildCount() > 0) {
            found = g.getChildAt(0);
        }
        if (found != null) {
            mInputViewRef = new WeakReference<>(found);
        }
        return found;
    }

    private void applyMain(View host) {
        if (!isActive()) return;
        View root = resolveInputView(host);
        if (!(root instanceof ViewGroup rootGroup) || root.getWidth() <= 0
                || root.getVisibility() != View.VISIBLE) {
            setBodyBlurVisible(false);
            return;
        }

        // Skip fullscreen landscape extract mode.
        View extract = host.findViewById(android.R.id.extractArea);
        if (extract != null && extract.isShown() && extract.getHeight() > host.getHeight() / 3) {
            setBodyBlurVisible(false);
            return;
        }

        mLastApplyMs = SystemClock.uptimeMillis();
        Context c = root.getContext();
        float dp = mDensity;

        makeWindowTranslucent(root);
        navBar(root);

        Rect slab = new Rect();
        ArrayList<View> keys = new ArrayList<>();
        mTracks.clear();
        mSkinW = keyboardWidth(root);
        walk(rootGroup, rootGroup, slab, keys);

        detectTheme(keys);
        boolean dark = isDark(c);

        // Slab hugs keyBounds U keyboard_holder without pulling up over the app.
        int screenH = root.getResources().getDisplayMetrics().heightPixels;
        Rect content = new Rect();
        keyBounds(rootGroup, rootGroup, content);
        View holder = findById(root, "keyboard_holder");
        if (holder != null && holder.getVisibility() == View.VISIBLE && holder.getHeight() > 0
                && holder.getHeight() < screenH * 0.8f) {
            Rect hr = new Rect();
            holder.getDrawingRect(hr);
            rootGroup.offsetDescendantRectToMyCoords(holder, hr);
            content.union(hr);
        }
        if (!content.isEmpty() && root.getHeight() - content.top > screenH * 0.8f && holder != null) {
            Rect hr = new Rect();
            holder.getDrawingRect(hr);
            rootGroup.offsetDescendantRectToMyCoords(holder, hr);
            content.set(hr);
        }
        if (!content.isEmpty() && root.getHeight() - content.top < screenH * 0.85f) {
            slab.set(0, Math.max(0, content.top), root.getWidth(), root.getHeight());
        } else if (!slab.isEmpty()) {
            slab.bottom = Math.max(slab.bottom, root.getHeight());
            if (slab.height() > screenH * 0.6f) slab.setEmpty();
        }
        stripSolidBars(rootGroup);

        boolean panel = keys.size() < 14;
        universalNavStrip(root, dark, dp);

        Drawable bg = root.getBackground();
        BodyDrawable body = (bg instanceof BodyDrawable) ? (BodyDrawable) bg : null;
        if (body == null || body.dark != dark) {
            if (body != null) body.setBlurVisible(false);
            body = new BodyDrawable(root, dark, dp);
            root.setBackground(body);
        }
        if (!slab.isEmpty()) {
            body.setBlurVisible(true);
            body.setSlab(slab);
        } else {
            body.setBlurVisible(false);
        }

        // Clip emoji / GIF / sticker scrolling grids between header and bottom tab bar.
        updatePanelClip(rootGroup, keys, panel);

        // Measure key geometry and align row bands before styling caps.
        measureKeys(keys);
        measureRows(root, keys);
        if (!sHintsOn && detectHints(keys)) {
            sHintsOn = true;
        }

        mCurrentKeys.clear();
        mCurrentKeys.addAll(keys);
        sTiltKeys.clear();
        for (View k : keys) sTiltKeys.add(new WeakReference<>(k));
        KeyGoo.setKeys(keys);
        setTiltLight(c, root.getWindowVisibility() == View.VISIBLE);

        String sig = sGeneration + ":" + dark + ":" + panel + (sHintsOn ? ":h" : "");
        for (View k : keys) {
            try {
                styleKey(k, dark, dp, sig);
            } catch (Throwable ignored) {
            }
        }
        root.setTag(TAG_DONE, Boolean.TRUE);
    }

    private void guardFrame() {
        if (!isActive() || !mIsImeWindow) return;
        View root = mInputViewRef != null ? mInputViewRef.get() : null;
        if (root == null || root.getWidth() <= 0 || root.getWindowVisibility() != View.VISIBLE) {
            return;
        }
        if (mClipBarTop != Integer.MAX_VALUE && root instanceof ViewGroup rg && root.isShown()) {
            applyClips(rg);
        }
        clearBottomFills(root, root, 0, root.getHeight() * 0.6f, 64f * mDensity);

        long now = SystemClock.uptimeMillis();
        Window w = mImeWindowRef != null ? mImeWindowRef.get() : null;
        if (w == null || now - mNavBarAt > 1000L) {
            mNavBarAt = now;
            navBarViews(root);
        } else {
            View nf = mImeNavFrameRef != null ? mImeNavFrameRef.get() : null;
            if (w.getNavigationBarColor() != Color.TRANSPARENT) {
                navBar(root);
            } else if (nf != null && nf.getBackground() != null) {
                navBarViews(root);
            }
        }

        boolean lost = false;
        for (int i = 0, n = mCurrentKeys.size(); i < n; i++) {
            View k = mCurrentKeys.get(i);
            if (k == null || k.getWidth() <= 0 || !k.isAttachedToWindow()
                    || k.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (!(k.getBackground() instanceof KeyDrawable)) {
                lost = true;
                continue;
            }
            if (k instanceof ViewGroup kg
                    && (innerFill(kg) || (k.getForeground() != null
                            && paintsShape(k.getForeground(), 0)))) {
                stripBackgrounds(k);
            }
            Object kc = k.getTag(TAG_CAP);
            if (kc instanceof RectF cap && !hintCurrent(k, cap)) {
                placeHints(k, cap, mDensity);
            }
        }
        if (lost && now - mGuardRanAt >= 120L) {
            mGuardRanAt = now;
            View host = mHostRef != null ? mHostRef.get() : null;
            if (host != null) {
                try {
                    applyMain(host);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ---- Popup / long-press accent picker pass ----

    private void applyPopup(View host) {
        if (!isActive() || host.getWidth() <= 0 || host.getHeight() <= 0) return;
        Context c = host.getContext();
        boolean dark = isDark(c);
        float dp = mDensity;
        String sig = sGeneration + ":" + dark + ":" + host.getWidth() + "x" + host.getHeight();
        if (sig.equals(mStyled.get(host))) return;
        mStyled.put(host, sig);

        View bubble = null;
        Object prev = host.getTag(TAG_POPUP_TARGET);
        if (prev instanceof View pv && pv != host && pv.isAttachedToWindow() && pv.getWidth() > 0) {
            bubble = pv;
        }
        if (bubble == null) bubble = findPopupBubble(host);
        int screenArea = c.getResources().getDisplayMetrics().widthPixels
                * c.getResources().getDisplayMetrics().heightPixels;
        if (bubble == null && host.getWidth() * host.getHeight() > screenArea * 0.4f) {
            return;
        }
        if (host.getBackground() != null && !(host.getBackground() instanceof KeyDrawable)) {
            host.setBackground(null);
        }
        View target = (bubble != null) ? bubble : host;
        if (target.getBackground() != null && !(target.getBackground() instanceof KeyDrawable)
                && target.getTag(TAG_POPUP_ORIG_BG) == null) {
            target.setTag(TAG_POPUP_ORIG_BG, target.getBackground());
        }
        stripPopup(target);
        host.setTag(TAG_POPUP_TARGET, target);

        KeyDrawable kd = new KeyDrawable(target, dark, dp);
        kd.panel = true;
        kd.panelRadius = Math.min(18f * dp,
                Math.min(target.getWidth(), target.getHeight()) / 2.4f);
        target.setBackground(kd);
    }

    private static View findPopupBubble(View v) {
        if (!(v instanceof ViewGroup g)) return null;
        View best = null;
        for (int i = 0; i < g.getChildCount(); i++) {
            View ch = g.getChildAt(i);
            if (ch.getVisibility() != View.VISIBLE || ch.getWidth() <= 0) continue;
            if (ch instanceof TextView || ch instanceof ImageView) continue;
            if (ch.getBackground() != null) {
                if (best == null
                        || ch.getWidth() * ch.getHeight() > best.getWidth() * best.getHeight()) {
                    best = ch;
                }
            } else if (ch instanceof ViewGroup) {
                View sub = findPopupBubble(ch);
                if (sub != null && (best == null
                        || sub.getWidth() * sub.getHeight() > best.getWidth() * best.getHeight())) {
                    best = sub;
                }
            }
        }
        return best;
    }

    private static void stripPopup(View v) {
        Drawable bg = v.getBackground();
        if (bg != null && !(bg instanceof KeyDrawable)) v.setBackground(null);
        if (v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                View ch = g.getChildAt(i);
                if (ch.getClass().getName().endsWith("SoftKeyView")) {
                    stripBackgrounds(ch);
                    continue;
                }
                if (!(ch instanceof TextView) && !(ch instanceof ImageView)) {
                    ch.setBackground(null);
                    stripPopup(ch);
                } else if (ch.getWidth() >= v.getWidth() * 0.8f) {
                    ch.setBackground(null);
                }
            }
        }
    }

    // ---- Window & Navigation Bar seamlessly transparent ----

    private void makeWindowTranslucent(View root) {
        InputMethodService ims = findIms(root.getContext());
        Window w = (ims != null && ims.getWindow() != null) ? ims.getWindow().getWindow() : null;
        if (w != null && w.getDecorView() == root.getRootView()) {
            mImeWindowRef = new WeakReference<>(w);
            boolean needInit = w.getDecorView().getTag(TAG_WIN_INIT) == null;
            if (needInit) {
                w.getDecorView().setTag(TAG_WIN_INIT, Boolean.TRUE);
                // Save original state before applying liquid glass so we can fully restore it
                mWindowFormat = w.getAttributes().format;
                mWindowBackground = w.getDecorView() != null ? w.getDecorView().getBackground() : null;
                mNavBarColor = w.getNavigationBarColor();
                mHasAddedFlag = (w.getAttributes().flags
                        & WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS) != 0;
                try {
                    w.setFormat(PixelFormat.TRANSLUCENT);
                    w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                    WindowManager.LayoutParams a = w.getAttributes();
                    int fit = a.getFitInsetsTypes();
                    int nav = WindowInsets.Type.navigationBars();
                    if ((fit & nav) != 0) {
                        a.setFitInsetsTypes(fit & ~nav);
                        w.setAttributes(a);
                    }
                    w.setDecorFitsSystemWindows(false);
                    w.setNavigationBarColor(Color.TRANSPARENT);
                    w.setNavigationBarDividerColor(Color.TRANSPARENT);
                    w.setNavigationBarContrastEnforced(false);
                    w.getDecorView().setBackground(null);
                } catch (Throwable ignored) {
                }
            }
        } else {
            View r = root.getRootView();
            if (r != null && r.getBackground() != null) r.setBackground(null);
        }
    }

    private void navBar(View root) {
        try {
            Window w = mImeWindowRef != null ? mImeWindowRef.get() : null;
            if (w == null || w.getDecorView() != root.getRootView()) {
                InputMethodService ims = findIms(root.getContext());
                if (ims == null || ims.getWindow() == null || ims.getWindow().getWindow() == null) {
                    return;
                }
                w = ims.getWindow().getWindow();
                if (w.getDecorView() != root.getRootView()) return;
                mImeWindowRef = new WeakReference<>(w);
            }
            clearImeNavFrame(w.getDecorView());
            if (root.getClass().getName().endsWith(".InputView")) {
                killPaddingFill(root);
            }
            if ((w.getAttributes().flags
                    & WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS) == 0) {
                w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            }
            if (w.getNavigationBarColor() != Color.TRANSPARENT) {
                w.setNavigationBarColor(Color.TRANSPARENT);
            }
            if (w.getNavigationBarDividerColor() != Color.TRANSPARENT) {
                w.setNavigationBarDividerColor(Color.TRANSPARENT);
            }
            if (w.isNavigationBarContrastEnforced()) {
                w.setNavigationBarContrastEnforced(false);
            }
            WindowInsetsController ic = w.getInsetsController();
            if (ic != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                int want = isDark(root.getContext()) ? 0 : mask;
                if ((ic.getSystemBarsAppearance() & mask) != want) {
                    ic.setSystemBarsAppearance(want, mask);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void navBarViews(View root) {
        try {
            Window w = mImeWindowRef != null ? mImeWindowRef.get() : null;
            if (w == null) {
                navBar(root);
                return;
            }
            if (w.getDecorView() != root.getRootView()) return;
            clearImeNavFrame(w.getDecorView());
            if (root.getClass().getName().endsWith(".InputView")) {
                killPaddingFill(root);
            }
        } catch (Throwable ignored) {
        }
    }

    private void clearImeNavFrame(View decor) {
        View f = mImeNavFrameRef != null ? mImeNavFrameRef.get() : null;
        if (f == null || f.getRootView() != decor) {
            f = findByClass(decor, "android.inputmethodservice.navigationbar.NavigationBarFrame");
            if (f == null) return;
            mImeNavFrameRef = new WeakReference<>(f);
        }
        clearFills(f, 0);
    }

    private static void clearFills(View v, int depth) {
        Drawable bg = v.getBackground();
        String cls = v.getClass().getSimpleName();
        if (bg != null && !(bg instanceof BodyDrawable) && !"KeyButtonView".equals(cls)) {
            v.setBackground(null);
        }
        if (v instanceof ViewGroup g && depth < 4) {
            for (int i = 0; i < g.getChildCount(); i++) {
                clearFills(g.getChildAt(i), depth + 1);
            }
        }
    }

    private void universalNavStrip(View root, boolean dark, float dp) {
        View decor = root.getRootView();
        if (decor == null || decor == root) return;
        int[] rl = new int[2];
        root.getLocationInWindow(rl);
        ArrayList<View> strips = new ArrayList<>();
        collectOutside(decor, root, rl[1] + root.getHeight(), strips);
        for (View v : strips) {
            if (v.getClass().getName().endsWith("NavigationBarFrame")) continue;
            Drawable bg = v.getBackground();
            if (bg instanceof BodyDrawable bd && bd.dark == dark && bd.flat) continue;
            BodyDrawable nav = new BodyDrawable(v, dark, dp);
            nav.flat = true;
            v.setBackground(nav);
            nav.setSlab(new Rect(0, 0, v.getWidth(), v.getHeight()));
        }
    }

    private static void collectOutside(View v, View root, int rootBottom, ArrayList<View> out) {
        if (v == root || v.getVisibility() != View.VISIBLE) return;
        int[] l = new int[2];
        v.getLocationInWindow(l);
        boolean belowKeyboard = l[1] >= rootBottom - 4 && v.getHeight() > 0 && v.getHeight() < 400;
        if (belowKeyboard && v.getWidth() >= root.getWidth() * 0.9f) {
            out.add(v);
            return;
        }
        if (v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                collectOutside(g.getChildAt(i), root, rootBottom, out);
            }
        }
        Drawable bg = v.getBackground();
        if (!belowKeyboard && bg instanceof ColorDrawable cd && Color.alpha(cd.getColor()) > 0
                && !isAncestorOf(v, root)) {
            v.setBackground(null);
        }
    }

    private static boolean isAncestorOf(View a, View b) {
        for (ViewParent p = b.getParent(); p instanceof View; p = p.getParent()) {
            if (p == a) return true;
        }
        return false;
    }

    /** Neutralizes Gboard InputView's onDraw bottom padding Paint (the white/grey nav strip). */
    private static void killPaddingFill(View root) {
        try {
            int n = 0;
            for (Class<?> k = root.getClass();
                    k != null && k != android.widget.FrameLayout.class;
                    k = k.getSuperclass()) {
                for (Field fl : k.getDeclaredFields()) {
                    if (fl.getType() != Paint.class || Modifier.isStatic(fl.getModifiers())) continue;
                    fl.setAccessible(true);
                    Paint pt = (Paint) fl.get(root);
                    if (pt == null || pt.getXfermode() != null) continue;
                    pt.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST));
                    n++;
                }
            }
            if (n > 0) root.invalidate();
            root.setTag(TAG_PAD_KILLED, Boolean.TRUE);
        } catch (Throwable ignored) {
        }
    }

    private static void restorePaddingFill(View root) {
        if (root.getTag(TAG_PAD_KILLED) == null) return;
        root.setTag(TAG_PAD_KILLED, null);
        try {
            for (Class<?> k = root.getClass();
                    k != null && k != android.widget.FrameLayout.class;
                    k = k.getSuperclass()) {
                for (Field fl : k.getDeclaredFields()) {
                    if (fl.getType() != Paint.class || Modifier.isStatic(fl.getModifiers())) continue;
                    fl.setAccessible(true);
                    Paint pt = (Paint) fl.get(root);
                    if (pt != null) pt.setXfermode(null);
                }
            }
            root.invalidate();
        } catch (Throwable ignored) {
        }
    }

    private static void clearBottomFills(View root, View v, int depth, float minTop, float maxH) {
        if (depth > 0 && v.getHeight() > 0 && v.getHeight() < maxH
                && v.getTag(TAG_DONE) == null && v.getWidth() >= root.getWidth() * 0.9f
                && !(v instanceof ViewGroup g && g.getChildCount() > 0)) {
            Drawable bg = v.getBackground();
            if (bg instanceof ColorDrawable cd && cd.getAlpha() > 0) {
                int[] l = new int[2];
                int[] r = new int[2];
                v.getLocationInWindow(l);
                root.getLocationInWindow(r);
                if (l[1] - r[1] >= minTop) {
                    v.setBackground(null);
                }
            }
        }
        if (depth < 4 && v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                clearBottomFills(root, g.getChildAt(i), depth + 1, minTop, maxH);
            }
        }
    }

    // ---- Skin walking, stripping & key styling ----

    private void walk(ViewGroup g, ViewGroup root, Rect slab, ArrayList<View> keys) {
        int rootW = root.getWidth();
        int sw = (mSkinW > 0) ? mSkinW : rootW;
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v.getVisibility() != View.VISIBLE) continue;
            String cls = v.getClass().getName();
            boolean isKey = cls.endsWith("SoftKeyView");
            boolean isBoard = cls.endsWith(".SoftKeyboardView");
            Drawable bg = v.getBackground();

            Object vt = v.getTag();
            if (vt instanceof String s && s.contains("scrollable-expression-tab")) {
                if (v.getParent() instanceof View pv && pv.getParent() instanceof ViewGroup bar) {
                    if (!mTracks.contains(bar)) mTracks.add(bar);
                }
            }
            String vid = idName(v);
            if (v instanceof ViewGroup vg
                    && "keyboard_expression_header_middle_element_container".equals(vid)) {
                if (!mTracks.contains(vg)) mTracks.add(vg);
            }

            if (!isKey && bg != null
                    && (cls.endsWith("AccessPointsBar") || cls.endsWith("AccessPointsPanel"))) {
                v.setBackground(null);
                bg = null;
            }

            boolean wide = (v.getWidth() >= sw * 0.9f || isBoard) && v.getHeight() > 0;
            if (!isKey && wide && (bg != null || isBoard)) {
                Rect r = new Rect();
                v.getDrawingRect(r);
                root.offsetDescendantRectToMyCoords(v, r);
                slab.union(r);
                if (bg != null && !isEffect(bg)) {
                    v.setBackground(null);
                }
            }
            if (isKey && v.getWidth() > 0 && (v.getWidth() < rootW * 0.7f || isCandidate(v))) {
                keys.add(v);
                continue;
            }
            if (v instanceof ViewGroup sub) {
                walk(sub, root, slab, keys);
            }
        }
    }

    private void styleKey(View k, boolean dark, float dp, String sig) {
        boolean cand = isCandidate(k);
        float[] band = mRowBand.get(k);
        String ksig = sig + ":" + k.getWidth() + "x" + k.getHeight()
                + (cand ? ":c" : "")
                + (band != null
                        ? ":r" + Math.round(band[0] - winTop(k)) + "/" + Math.round(band[1]) : "");
        if (ksig.equals(mStyled.get(k)) && k.getBackground() instanceof KeyDrawable) return;
        mStyled.put(k, ksig);

        stripBackgrounds(k);
        k.setTag(TAG_CAP_R, null);

        KeyDrawable kd = new KeyDrawable(k, dark, dp);
        kd.round = inHeader(k) && !cand && k.getWidth() < Math.round(92f * dp);
        if (kd.round) {
            kd.drop = HEADER_DROP_DP * dp;
            shiftContent(k, kd.drop);
        }
        if (isAccentKey(k)) {
            kd.accent = (0x66 << 24) | (materialAccent(k.getContext(), dark) & 0x00FFFFFF);
        }
        RectF cap = capRect(k, dp);
        k.setTag(TAG_CAP, cap);
        placeHints(k, cap, dp);
        k.setBackground(kd);
    }

    private static int materialAccent(Context c, boolean dark) {
        try {
            return c.getColor(dark
                    ? android.R.color.system_accent1_300
                    : android.R.color.system_accent1_500);
        } catch (Throwable t) {
            return 0xFF3F7CFF;
        }
    }

    private static void stripSolidBars(ViewGroup g) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            Drawable bg = v.getBackground();
            if (bg instanceof ColorDrawable cd && Color.alpha(cd.getColor()) > 0) {
                v.setBackground(null);
            }
            if (v instanceof ViewGroup sub && !v.getClass().getName().endsWith("SoftKeyView")) {
                stripSolidBars(sub);
            }
        }
    }

    private static void stripBackgrounds(View v) {
        if (!(v.getBackground() instanceof KeyDrawable)) {
            v.setBackground(null);
        }
        stripKeyForeground(v);
        if (v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                View ch = g.getChildAt(i);
                if (!ch.getClass().getName().endsWith("CardView")) {
                    ch.setBackground(null);
                }
                if (ch instanceof ViewGroup && !(ch instanceof TextView)) {
                    stripBackgrounds(ch);
                }
            }
        }
    }

    private static void stripKeyForeground(View v) {
        if (!v.getClass().getName().endsWith("SoftKeyView")) return;
        Drawable fg = v.getForeground();
        if (fg == null || !paintsShape(fg, 0)) return;
        if (isShape(fg)) {
            v.setForeground(null);
            return;
        }
        fg.mutate();
        hideShapes(fg, 0);
        fg.invalidateSelf();
    }

    private static void hideShapes(Drawable d, int depth) {
        if (d == null || depth > 6) return;
        if (d instanceof RippleDrawable
                || d.getClass().getName().endsWith("FocusRingDrawable")) {
            return;
        }
        if (isShape(d)) {
            d.setAlpha(0);
            return;
        }
        if (d instanceof DrawableWrapper w) {
            hideShapes(w.getDrawable(), depth + 1);
            return;
        }
        if (d instanceof LayerDrawable l) {
            for (int i = 0; i < l.getNumberOfLayers(); i++) {
                hideShapes(l.getDrawable(i), depth + 1);
            }
            return;
        }
        if (d instanceof DrawableContainer c && c.getCurrent() != d) {
            hideShapes(c.getCurrent(), depth + 1);
        }
    }

    private static boolean paintsShape(Drawable d, int depth) {
        if (d == null || depth > 6) return false;
        if (d instanceof RippleDrawable
                || d.getClass().getName().endsWith("FocusRingDrawable")) {
            return false;
        }
        if (isShape(d)) return d.getAlpha() > 0;
        if (d instanceof DrawableWrapper w) return paintsShape(w.getDrawable(), depth + 1);
        if (d instanceof LayerDrawable l) {
            for (int i = 0; i < l.getNumberOfLayers(); i++) {
                if (paintsShape(l.getDrawable(i), depth + 1)) return true;
            }
            return false;
        }
        if (d instanceof DrawableContainer c) {
            return c.getCurrent() != d && paintsShape(c.getCurrent(), depth + 1);
        }
        return false;
    }

    private static boolean isShape(Drawable d) {
        return d instanceof GradientDrawable || d instanceof ColorDrawable
                || d instanceof ShapeDrawable;
    }

    private static boolean innerFill(ViewGroup g) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View ch = g.getChildAt(i);
            if (ch.getBackground() != null && !ch.getClass().getName().endsWith("CardView")) {
                return true;
            }
            if (ch instanceof ViewGroup sub && !(ch instanceof TextView) && innerFill(sub)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isEffect(Drawable d) {
        Class<?> cls = d.getClass();
        Boolean cached = sEffectCls.get(cls);
        if (cached != null) return cached;
        boolean res = false;
        for (Class<?> k = cls; k != null && k != Drawable.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                Class<?> ft = f.getType();
                if (Shader.class.isAssignableFrom(ft) || ValueAnimator.class.isAssignableFrom(ft)) {
                    res = true;
                    break;
                }
            }
            if (res) break;
        }
        sEffectCls.put(cls, res);
        return res;
    }

    // ---- Emoji / GIF / sticker panel clipping (PanelClip) ----

    private void updatePanelClip(ViewGroup root, List<View> keys, boolean panel) {
        int bar = Integer.MAX_VALUE;
        int head = -1;
        if (panel) {
            int h = root.getHeight();
            for (ViewGroup t : mTracks) {
                if (!t.isShown() || t.getHeight() <= 0) continue;
                int top = topIn(root, t);
                if (top > h * 0.55f) {
                    bar = Math.min(bar, top);
                } else {
                    View strip = (t.getParent() instanceof View pv) ? pv : t;
                    head = Math.max(head, topIn(root, strip) + strip.getHeight());
                }
            }
            for (View k : keys) {
                if (!k.isShown() || k.getHeight() <= 0) continue;
                int top = topIn(root, k);
                if (top > h * 0.55f) bar = Math.min(bar, top);
            }
        }
        mClipBarTop = bar;
        mClipHeadBottom = head;
        if (bar == Integer.MAX_VALUE) {
            releaseClips();
            return;
        }
        applyClips(root);
    }

    private void releaseClips() {
        for (int i = mClippedScrollers.size() - 1; i >= 0; i--) {
            View v = mClippedScrollers.get(i).get();
            if (v != null) {
                v.setClipBounds(null);
                v.setTag(TAG_CLIPPED, null);
            }
            mClippedScrollers.remove(i);
        }
    }

    private void applyClips(ViewGroup root) {
        for (int i = mClippedScrollers.size() - 1; i >= 0; i--) {
            View v = mClippedScrollers.get(i).get();
            if (v == null || !v.isAttachedToWindow()) {
                if (v != null) {
                    v.setClipBounds(null);
                    v.setTag(TAG_CLIPPED, null);
                }
                mClippedScrollers.remove(i);
            }
        }
        clipScrollers(root, root);
    }

    private void clipScrollers(ViewGroup g, ViewGroup root) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v.getVisibility() != View.VISIBLE || v.getHeight() <= 0) continue;
            if (v.getClass().getName().endsWith("SoftKeyView")) continue;
            if (v instanceof ViewGroup && v.getWidth() >= root.getWidth() * 0.6f
                    && (v.canScrollVertically(1) || v.canScrollVertically(-1))) {
                int top = topIn(root, v);
                int bottom = top + v.getHeight();
                int from = (mClipHeadBottom > top) ? (mClipHeadBottom - top) : 0;
                int to = (mClipBarTop < bottom) ? (mClipBarTop - top) : v.getHeight();
                if (to > from && top < mClipBarTop && bottom > Math.max(mClipHeadBottom, 0)) {
                    Rect want = new Rect(0, from, v.getWidth(), to);
                    if (!want.equals(v.getClipBounds())) v.setClipBounds(want);
                    if (v.getTag(TAG_CLIPPED) == null) {
                        v.setTag(TAG_CLIPPED, Boolean.TRUE);
                        mClippedScrollers.add(new WeakReference<>(v));
                    }
                } else if (v.getTag(TAG_CLIPPED) != null && v.getClipBounds() != null) {
                    v.setClipBounds(null);
                }
                continue;
            }
            if (v instanceof ViewGroup sub) clipScrollers(sub, root);
        }
    }

    private static int topIn(ViewGroup root, View v) {
        Rect r = new Rect();
        v.getDrawingRect(r);
        root.offsetDescendantRectToMyCoords(v, r);
        return r.top;
    }

    // ---- Key geometry, row alignment, theme detection & hint placement ----

    private static int keyboardWidth(View root) {
        int[] best = { 0 };
        boardWidth(root, best, 0);
        int w = root.getWidth();
        if (best[0] <= 0) return w;
        return Math.max((int) (w * 0.6f), Math.min(w, best[0]));
    }

    private static void boardWidth(View v, int[] best, int depth) {
        if (v.getVisibility() != View.VISIBLE || depth > 24) return;
        if (v.getClass().getName().endsWith(".SoftKeyboardView")) {
            best[0] = Math.max(best[0], v.getWidth());
            return;
        }
        if (v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                boardWidth(g.getChildAt(i), best, depth + 1);
            }
        }
    }

    private static void keyBounds(ViewGroup g, ViewGroup root, Rect out) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v.getVisibility() != View.VISIBLE || v.getWidth() <= 0 || v.getHeight() <= 0
                    || v.getAlpha() < 0.02f) {
                continue;
            }
            if (v.getClass().getName().endsWith("SoftKeyView")) {
                Rect r = new Rect();
                v.getDrawingRect(r);
                root.offsetDescendantRectToMyCoords(v, r);
                out.union(r);
            } else if (v instanceof ViewGroup sub) {
                keyBounds(sub, root, out);
            }
        }
    }

    private static boolean hasFreshKeys(ViewGroup g, int rootW) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v.getVisibility() != View.VISIBLE || v.getWidth() <= 0) continue;
            if (v.getClass().getName().endsWith("SoftKeyView")) {
                if (v.getWidth() < rootW * 0.7f && !(v.getBackground() instanceof KeyDrawable)) {
                    return true;
                }
                continue;
            }
            if (v instanceof ViewGroup sub && hasFreshKeys(sub, rootW)) return true;
        }
        return false;
    }

    private static int layoutSig(View v, int depth) {
        if (v.getVisibility() != View.VISIBLE || depth > 5) return 0;
        int h = (v.getWidth() * 31 + v.getHeight()) * 31 + v.getTop();
        if (v instanceof ViewGroup g) {
            int n = g.getChildCount();
            h = h * 31 + n;
            for (int i = 0; i < n; i++) {
                h = h * 31 + layoutSig(g.getChildAt(i), depth + 1);
            }
        }
        return h;
    }

    private void measureKeys(ArrayList<View> keys) {
        ArrayList<Integer> ws = new ArrayList<>();
        for (View k : keys) {
            TextView t = firstText(k);
            if (t != null && t.getText() != null && !isCandidate(k)
                    && t.getText().toString().codePointCount(0, t.getText().length()) == 1) {
                ws.add(k.getWidth());
            }
        }
        if (ws.size() < 5) {
            mStdKeyW = 0f;
            return;
        }
        Collections.sort(ws);
        mStdKeyW = ws.get(ws.size() / 2);
    }

    private void measureRows(View root, ArrayList<View> keys) {
        mRowBand.clear();
        ArrayList<View> list = new ArrayList<>();
        for (View k : keys) {
            if (k.getHeight() > 0 && k.getWidth() > 0 && !isCandidate(k) && k.isShown()) {
                list.add(k);
            }
        }
        HashMap<View, Float> top = new HashMap<>();
        for (View k : list) top.put(k, winTop(k));
        Collections.sort(list, (a, b) -> Float.compare(
                top.get(a) + a.getHeight() / 2f, top.get(b) + b.getHeight() / 2f));

        ArrayList<ArrayList<View>> rows = new ArrayList<>();
        ArrayList<View> cur = null;
        float curTop = 0f, curBottom = 0f;
        for (View k : list) {
            float t = top.get(k);
            float b = t + k.getHeight();
            float overlap = (cur == null) ? 0f : Math.min(b, curBottom) - Math.max(t, curTop);
            if (cur != null && overlap >= 0.5f * Math.min(k.getHeight(), curBottom - curTop)) {
                cur.add(k);
            } else {
                cur = new ArrayList<>();
                rows.add(cur);
                cur.add(k);
                curTop = t;
                curBottom = b;
            }
        }
        float dp = root.getResources().getDisplayMetrics().density;
        for (ArrayList<View> row : rows) {
            if (row.size() < 2) continue;
            ArrayList<Float> cys = new ArrayList<>();
            ArrayList<Float> halves = new ArrayList<>();
            for (View k : row) {
                float[] c = labelCentre(k);
                if (c != null && c[1] > 0 && c[1] < k.getHeight()) cys.add(top.get(k) + c[1]);
                float h = k.getHeight();
                float iy = Math.min(5f * dp, h * 0.1f);
                halves.add((h - 2f * iy) / 2f);
            }
            if (cys.isEmpty()) continue;
            Collections.sort(cys);
            Collections.sort(halves);
            float[] band = {
                cys.get((cys.size() - 1) / 2),
                halves.get((halves.size() - 1) / 2)
            };
            for (View k : row) mRowBand.put(k, band);
        }
    }

    private RectF capRect(View k, float dp) {
        float w = k.getWidth(), h = k.getHeight();
        float ix = Math.min(3.5f * dp, w * 0.08f);
        float iy = Math.min(5f * dp, h * 0.1f);
        RectF r = new RectF(ix, iy, w - ix, h - iy);
        try {
            float[] c = labelCentre(k);
            float[] band = mRowBand.get(k);
            float half = r.height() / 2f;
            if (band != null) {
                c = new float[] { c != null ? c[0] : w / 2f, band[0] - winTop(k) };
                half = band[1];
            }
            if (c == null) return r;
            float cy = c[1];
            float top = Math.max(0f, cy - half);
            float bottom = Math.min(h, cy + half);
            float half2 = Math.min(cy - top, bottom - cy);
            if (half2 > half * 0.7f) {
                r.top = cy - half2;
                r.bottom = cy + half2;
            }
            View host = (k instanceof ViewGroup) ? findById(k, "host") : null;
            if (host != null && host != k && host.getWidth() > 0 && host.getWidth() < w * 0.92f) {
                Rect hr = new Rect();
                host.getDrawingRect(hr);
                ((ViewGroup) k).offsetDescendantRectToMyCoords(host, hr);
                r.left = Math.max(0f, hr.left + ix);
                r.right = Math.min(w, hr.right - ix);
            } else if (mStdKeyW > 0f && w > mStdKeyW * 1.3f
                    && Math.abs(c[0] - w / 2f) > w * 0.12f && singleLetter(k)) {
                float cw = mStdKeyW - 2f * ix;
                float left = Math.max(0f, Math.min(w - cw, c[0] - cw / 2f));
                r.left = left;
                r.right = left + cw;
            }
            float capTop = r.top, capBottom = r.bottom;
            includeHints(k, r, dp);
            r.top = capTop;
            r.bottom = capBottom;
        } catch (Throwable ignored) {
        }
        return r;
    }

    private static float capRadius(RectF cap, float dp) {
        return Math.min((sHintsOn ? 9f : 12f) * dp, cap.height() / 2f);
    }

    private static float capRadius(View k, RectF cap, float dp) {
        Object t = (k != null) ? k.getTag(TAG_CAP_R) : null;
        return (t instanceof Float f) ? f : capRadius(cap, dp);
    }

    private static void shiftContent(View k, float px) {
        if (!(k instanceof ViewGroup g)) return;
        for (int i = 0; i < g.getChildCount(); i++) {
            View ch = g.getChildAt(i);
            if (Math.abs(ch.getTranslationY() - px) > 0.5f) ch.setTranslationY(px);
        }
    }

    private static boolean detectHints(ArrayList<View> keys) {
        int seen = 0;
        for (View k : keys) {
            if (!(k instanceof ViewGroup kg) || isCandidate(k)) continue;
            int texts = 0;
            ArrayList<View> all = new ArrayList<>();
            collectAll(kg, all);
            for (View v : all) {
                if (v instanceof TextView tv && v.getVisibility() == View.VISIBLE
                        && tv.getText() != null && tv.getText().length() > 0) {
                    texts++;
                }
            }
            if (texts >= 2) return true;
            if (++seen > 30) break;
        }
        return false;
    }

    private static void includeHints(View k, RectF r, float dp) {
        if (!(k instanceof ViewGroup kg)) return;
        TextView main = mainText(k);
        ArrayList<View> all = new ArrayList<>();
        collectAll(kg, all);
        Rect vr = new Rect();
        for (View v : all) {
            if (!(v instanceof TextView t) || v == main || v.getVisibility() != View.VISIBLE
                    || v.getWidth() <= 0) {
                continue;
            }
            if (t.getText() == null || t.getText().length() == 0 || t.getLayout() == null) continue;
            Layout lay = t.getLayout();
            t.getDrawingRect(vr);
            kg.offsetDescendantRectToMyCoords(t, vr);
            float x0 = vr.left + t.getTotalPaddingLeft() + lay.getLineLeft(0) - t.getScrollX();
            float x1 = vr.left + t.getTotalPaddingLeft() + lay.getLineRight(0) - t.getScrollX();
            float base = vr.top + t.getTotalPaddingTop() + lay.getLineBaseline(0) - t.getScrollY();
            float size = t.getTextSize();
            RectF g = new RectF(x0, base - size * 0.78f, x1, base + size * 0.12f);
            g.inset(-2.5f * dp, -2f * dp);
            r.union(g);
        }
        r.left = Math.max(0f, r.left);
        r.top = Math.max(0f, r.top);
        r.right = Math.min(k.getWidth(), r.right);
        r.bottom = Math.min(k.getHeight(), r.bottom);
    }

    private static void placeHints(View k, RectF cap, float dp) {
        if (!(k instanceof ViewGroup kg) || cap == null) return;
        try {
            TextView main = mainText(k);
            ArrayList<View> all = new ArrayList<>();
            collectAll(kg, all);
            Rect vr = new Rect();
            float rad = capRadius(k, cap, dp);
            float e = 2f * dp;
            for (View v : all) {
                if (!(v instanceof TextView t) || v == main || v.getVisibility() != View.VISIBLE
                        || v.getWidth() <= 0) {
                    continue;
                }
                if (t.getText() == null || t.getText().length() == 0 || t.getLayout() == null) {
                    continue;
                }
                RectF ink = glyphBox(kg, t, vr);
                if (ink == null) continue;
                float r0 = cap.right - e;
                float t0 = cap.top + e;
                float rr = Math.max(0f, rad - e);
                float ax = (r0 - rr) + rr * 0.7071f - 0.5f * dp;
                float ay = (t0 + rr) - rr * 0.7071f + 0.5f * dp;
                float dx = ax - ink.right;
                float dy = ay - ink.top;
                t.setPivotX(ink.right - vr.left);
                t.setPivotY(ink.top - vr.top);
                if (Math.abs(t.getScaleX() - 0.75f) > 0.01f) {
                    t.setScaleX(0.75f);
                    t.setScaleY(0.75f);
                }
                if (Math.abs(t.getTranslationX() - dx) > 0.5f) t.setTranslationX(dx);
                if (Math.abs(t.getTranslationY() - dy) > 0.5f) t.setTranslationY(dy);
            }
            k.setTag(TAG_HINT_SIG, new Object[] { cap, main != null ? main.getText() : null });
        } catch (Throwable ignored) {
        }
    }

    private static boolean hintCurrent(View k, RectF cap) {
        Object o = k.getTag(TAG_HINT_SIG);
        if (!(o instanceof Object[] a) || a.length < 2) return false;
        TextView m = mainText(k);
        return a[0] == cap && a[1] == (m != null ? m.getText() : null);
    }

    private static RectF glyphBox(ViewGroup k, TextView t, Rect tmp) {
        if (t == null || t.getLayout() == null || t.getText() == null
                || t.getText().length() == 0) {
            return null;
        }
        Layout lay = t.getLayout();
        t.getDrawingRect(tmp);
        k.offsetDescendantRectToMyCoords(t, tmp);
        float ox = tmp.left + t.getTotalPaddingLeft() + lay.getLineLeft(0) - t.getScrollX();
        float base = tmp.top + t.getTotalPaddingTop() + lay.getLineBaseline(0) - t.getScrollY();
        CharSequence s = t.getText();
        int end = lay.getLineEnd(0);
        Rect ink = new Rect();
        t.getPaint().getTextBounds(
                s.toString(), 0, Math.max(1, Math.min(end, s.length())), ink);
        return new RectF(ox + ink.left, base + ink.top, ox + ink.right, base + ink.bottom);
    }

    private static float[] labelCentre(View k) {
        if (!(k instanceof ViewGroup kg)) return null;
        TextView best = null;
        ImageView icon = null;
        ArrayList<View> all = new ArrayList<>();
        collectAll(kg, all);
        for (View v : all) {
            if (v.getVisibility() != View.VISIBLE || v.getWidth() <= 0) continue;
            if (v instanceof TextView t) {
                if (t.getText() == null || t.getText().length() == 0) continue;
                if (best == null || t.getTextSize() > best.getTextSize()) best = t;
            } else if (v instanceof ImageView iv && iv.getDrawable() != null && icon == null) {
                icon = iv;
            }
        }
        Rect lr = new Rect();
        if (best != null) {
            best.getDrawingRect(lr);
            kg.offsetDescendantRectToMyCoords(best, lr);
            float top = lr.top + best.getTotalPaddingTop();
            float bottom = lr.bottom - best.getTotalPaddingBottom();
            if (bottom - top < best.getTextSize() * 0.5f) {
                top = lr.top;
                bottom = lr.bottom;
            }
            return new float[] { lr.exactCenterX(), (top + bottom) / 2f };
        }
        if (icon != null) {
            icon.getDrawingRect(lr);
            kg.offsetDescendantRectToMyCoords(icon, lr);
            return new float[] { lr.exactCenterX(), lr.exactCenterY() };
        }
        return null;
    }

    private static void detectTheme(ArrayList<View> keys) {
        int votesDark = 0, votes = 0;
        for (View k : keys) {
            TextView t = mainText(k);
            if (t == null || t.getText() == null || t.getText().length() == 0) continue;
            int col = t.getCurrentTextColor();
            double lum = (0.2126 * Color.red(col)
                    + 0.7152 * Color.green(col)
                    + 0.0722 * Color.blue(col)) / 255.0;
            if (lum > 0.5) votesDark++;
            votes++;
            if (votes >= 9) break;
        }
        if (votes == 0 || (sThemeDark != null && (votes < 3 || votesDark * 2 == votes))) return;
        boolean d = votesDark * 2 > votes;
        if (votes >= 3 && votesDark * 3 > votes && votesDark * 3 < votes * 2) return;
        if (sThemeDark == null || sThemeDark != d) {
            sThemeDark = d;
            sGeneration++;
        }
    }

    private static boolean isDark(Context c) {
        if (sThemeDark != null) return sThemeDark;
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    private static boolean isAccentKey(View k) {
        String id = idName(k);
        if (id != null && id.endsWith("ime_action")) return true;
        Object t = k.getTag();
        return t instanceof String s && s.contains("action-key");
    }

    private static boolean isCandidate(View v) {
        for (ViewParent p = v.getParent(); p instanceof View pv; p = p.getParent()) {
            String n = pv.getClass().getName();
            if (n.contains("ReadingText")) return false;
            if (n.contains("CandidatesHolder")) return true;
        }
        return false;
    }

    private static boolean inHeader(View k) {
        for (ViewParent p = k.getParent(); p instanceof View pv; p = p.getParent()) {
            if ("keyboard_header_view_holder".equals(idName(pv))) return true;
            if (pv.getTag(TAG_DONE) != null) return false;
        }
        return false;
    }

    private static boolean singleLetter(View k) {
        TextView t = mainText(k);
        CharSequence s = (t != null) ? t.getText() : null;
        return s != null && s.length() > 0 && Character.codePointCount(s, 0, s.length()) == 1;
    }

    private static TextView mainText(View v) {
        if (v instanceof TextView t) return t;
        if (!(v instanceof ViewGroup g)) return null;
        TextView best = null;
        ArrayList<View> all = new ArrayList<>();
        collectAll(g, all);
        for (View ch : all) {
            if (ch instanceof TextView t && ch.getVisibility() == View.VISIBLE
                    && t.getText() != null && t.getText().length() > 0) {
                if (best == null || t.getTextSize() > best.getTextSize()) best = t;
            }
        }
        return best;
    }

    private static TextView firstText(View v) {
        if (v instanceof TextView t) return t;
        if (v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView r = firstText(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    private static void collectAll(ViewGroup g, ArrayList<View> out) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            out.add(v);
            if (v instanceof ViewGroup sub) collectAll(sub, out);
        }
    }

    private static float winTop(View k) {
        int[] p = new int[2];
        ViewParent par = k.getParent();
        if (par instanceof View pv) {
            pv.getLocationInWindow(p);
            return p[1] + k.getTop();
        }
        k.getLocationInWindow(p);
        return p[1] - k.getTranslationY();
    }

    private static View findById(View v, String name) {
        try {
            if (v.getId() != View.NO_ID && name.equals(idName(v))) return v;
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findById(g.getChildAt(i), name);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static View findByClass(View v, String name) {
        if (v.getClass().getName().equals(name)) return v;
        if (v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findByClass(g.getChildAt(i), name);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static View findByClassSuffix(View v, String suffix) {
        if (v.getClass().getName().endsWith(suffix)) return v;
        if (v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findByClassSuffix(g.getChildAt(i), suffix);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static String idName(View v) {
        int id = v.getId();
        if (id == View.NO_ID) return "-";
        String n = sIdNames.get(id);
        if (n != null) return n;
        try {
            n = v.getResources().getResourceEntryName(id);
        } catch (Throwable t) {
            n = Integer.toHexString(id);
        }
        sIdNames.put(id, n);
        return n;
    }

    private static InputMethodService findIms(Context c) {
        while (c instanceof ContextWrapper cw) {
            if (c instanceof InputMethodService ims) return ims;
            c = cw.getBaseContext();
        }
        return null;
    }

    private static BackgroundBlurDrawable createBlur(View host, int radius, float topCorner) {
        try {
            WindowManager wm = (WindowManager) host.getContext()
                    .getSystemService(Context.WINDOW_SERVICE);
            if (wm != null && !wm.isCrossWindowBlurEnabled()) return null;
            ViewRootImpl vri = host.getViewRootImpl();
            if (vri == null) return null;
            BackgroundBlurDrawable d = vri.createBackgroundBlurDrawable();
            d.setBlurRadius(radius);
            d.setCornerRadius(topCorner, topCorner, 0f, 0f);
            return d;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void applyLens(View key, float strength, float fx, float fy) {
        if (sShaderBroken || sLensBroken) return;
        try {
            if (strength < 0.02f) {
                if (key.getTag(TAG_LENS) != null) {
                    key.setRenderEffect(null);
                    key.setTag(TAG_LENS, null);
                }
                return;
            }
            Object cached = key.getTag(TAG_LENS_SHADER);
            RuntimeShader s = (cached instanceof RuntimeShader rs)
                    ? rs : new RuntimeShader(LENS_SHADER);
            key.setTag(TAG_LENS_SHADER, s);
            s.setFloatUniform("size", Math.max(1, key.getWidth()), Math.max(1, key.getHeight()));
            s.setFloatUniform("at", fx, fy);
            float k = Math.min(1f, strength);
            Object last = key.getTag(TAG_LENS);
            if (last instanceof float[] l
                    && Math.abs(l[0] - k) < 0.03f
                    && Math.abs(l[1] - fx) < 2f
                    && Math.abs(l[2] - fy) < 2f) {
                return;
            }
            s.setFloatUniform("k", k);
            key.setRenderEffect(RenderEffect.createRuntimeShaderEffect(s, "content"));
            key.setTag(TAG_LENS, new float[] { k, fx, fy });
        } catch (Throwable t) {
            sLensBroken = true;
            try {
                key.setRenderEffect(null);
            } catch (Throwable ignored) {
            }
        }
    }

    // ---- BodyDrawable: the glass slab behind the whole keyboard ----

    private static final class BodyDrawable extends Drawable {
        final boolean dark;
        boolean flat;
        private final View host;
        private final float dp;
        private final RectF slab = new RectF();
        private BackgroundBlurDrawable blur;
        private boolean blurTried;
        private final Paint base = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sheen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();

        BodyDrawable(View host, boolean dark, float dp) {
            this.host = host;
            this.dark = dark;
            this.dp = dp;
            // Black default when blur has nothing behind the IME slab.
            base.setColor(0xFF000000);
            rim.setStyle(Paint.Style.STROKE);
            rim.setStrokeWidth(1.2f * dp);
        }

        void retryBlur() {
            if (blur == null) {
                blurTried = false;
                invalidateSelf();
            }
        }

        void setBlurVisible(boolean visible) {
            if (blur != null) {
                blur.setVisible(visible, false);
            }
        }

        void setSlab(Rect r) {
            if (slab.left == r.left && slab.top == r.top
                    && slab.right == r.right && slab.bottom == r.bottom) {
                return;
            }
            slab.set(r);
            float top = slab.top, bottom = slab.bottom;
            int t1 = dark ? 0x3A101217 : 0x55E9ECF2;
            tint.setShader(new LinearGradient(0f, top, 0f, bottom,
                    flat ? t1 : (dark ? 0x261A1D24 : 0x40F6F7FB), t1, Shader.TileMode.CLAMP));
            rim.setShader(new LinearGradient(0f, top, 0f, top + 24f * dp,
                    dark ? 0x66FFFFFF : 0xE6FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
            sheen.setShader(new LinearGradient(0f, top, 0f, top + 90f * dp,
                    dark ? 0x14FFFFFF : 0x40FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
            invalidateSelf();
        }

        @Override
        public void draw(Canvas c) {
            if (slab.isEmpty()) return;
            float r = flat ? 0f : 26f * dp;
            if (!blurTried) {
                blurTried = true;
                blur = createBlur(host, 70, r);
                // SRC hole fill: black default when blur samples nothing behind the IME.
                // Alpha keeps content visible through the glass when something is there.
                if (blur != null) blur.setColor(0xCC000000);
            }
            if (blur != null) {
                blur.setVisible(true, false);
                blur.setBounds((int) slab.left, (int) slab.top,
                        (int) slab.right, (int) slab.bottom);
                blur.draw(c);
            }
            clip.reset();
            clip.addRoundRect(slab, new float[] { r, r, r, r, 0f, 0f, 0f, 0f }, Path.Direction.CW);
            if (blur == null) {
                c.drawPath(clip, base);
            }
            c.drawPath(clip, tint);
            if (flat) return;
            c.drawPath(clip, sheen);
            RectF edge = new RectF(slab.left + 0.6f * dp, slab.top + 0.6f * dp,
                    slab.right - 0.6f * dp, slab.bottom + r);
            c.drawRoundRect(edge, r, r, rim);
        }

        @Override
        public void setAlpha(int alpha) {}

        @Override
        public void setColorFilter(ColorFilter colorFilter) {}

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    // ---- KeyDrawable: AGSL glass key cap with tilt lighting & jelly squish ----

    private static final class KeyDrawable extends Drawable {
        final boolean dark;
        int accent;
        boolean round;
        float drop;
        boolean panel;
        float panelRadius;

        private final View key;
        private final float dp;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint spec = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint lip = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glass = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Paint accentPaint;
        private Paint popupFrost;
        private RuntimeShader shader;
        private BackgroundBlurDrawable blur;
        private boolean blurTried;

        private final RectF cap = new RectF();
        private boolean pressed;
        private float press;
        private ValueAnimator anim;
        private RectF mergeRect;
        private float mergeK;
        private float mergeRadius;
        private boolean hidden;

        KeyDrawable(View key, boolean dark, float dp) {
            this.key = key;
            this.dark = dark;
            this.dp = dp;
            rim.setStyle(Paint.Style.STROKE);
            rim.setStrokeWidth(1f * dp);
            lip.setStyle(Paint.Style.STROKE);
            lip.setStrokeWidth(1.4f * dp);
        }

        void merge(RectF neighbourInCap, float k, float radius) {
            mergeRect = neighbourInCap;
            mergeK = k;
            mergeRadius = radius;
            invalidateSelf();
        }

        void hide(boolean h) {
            if (hidden == h) return;
            hidden = h;
            invalidateSelf();
        }

        RectF capRect() {
            return cap;
        }

        @Override
        public void getOutline(Outline o) {
            if (cap.isEmpty()) {
                o.setEmpty();
                return;
            }
            o.setRoundRect((int) cap.left, (int) cap.top, (int) cap.right, (int) cap.bottom,
                    panel ? panelRadius : effectiveRadius());
            o.setAlpha(0f);
        }

        float effectiveRadius() {
            return round ? cap.height() / 2f : capRadius(cap, dp);
        }

        @Override
        protected void onBoundsChange(Rect b) {
            float ix = panel ? 0f : 3f * dp;
            float iy = panel ? 0f : 5f * dp;
            cap.set(b.left + ix, b.top + iy, b.right - ix, b.bottom - iy);
            Object kc = key.getTag(TAG_CAP);
            if (!panel && !round && kc instanceof RectF r) {
                cap.set(r);
            }
            if (round) {
                float d = Math.min(b.width(), b.height()) - 10f * dp;
                cap.set(b.exactCenterX() - d / 2f, b.exactCenterY() - d / 2f + drop,
                        b.exactCenterX() + d / 2f, b.exactCenterY() + d / 2f + drop);
            }
            fill.setShader(new LinearGradient(0f, cap.top, 0f, cap.bottom,
                    dark ? 0x2EFFFFFF : 0x8CFFFFFF, dark ? 0x12FFFFFF : 0x59FFFFFF,
                    Shader.TileMode.CLAMP));
            rim.setShader(new LinearGradient(cap.left, cap.top, cap.right, cap.bottom,
                    new int[] {
                        dark ? 0x8CFFFFFF : 0xFFFFFFFF,
                        dark ? 0x1AFFFFFF : 0x66FFFFFF,
                        dark ? 0x40FFFFFF : 0xB3FFFFFF
                    },
                    new float[] { 0f, 0.55f, 1f }, Shader.TileMode.CLAMP));
            lip.setShader(new LinearGradient(0f, cap.bottom - 8f * dp, 0f, cap.bottom,
                    0x00FFFFFF, dark ? 0x33FFFFFF : 0x80FFFFFF, Shader.TileMode.CLAMP));
            float sr = Math.max(1f, Math.max(cap.width(), cap.height()) * 0.7f);
            spec.setShader(new RadialGradient(cap.left + cap.width() * 0.3f, cap.top, sr,
                    dark ? 0x30FFFFFF : 0x73FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
            glow.setShader(new RadialGradient(cap.centerX(), cap.centerY(),
                    Math.max(1f, Math.max(cap.width(), cap.height()) * 0.8f),
                    dark ? 0x40FFFFFF : 0x66FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        }

        @Override
        public void draw(Canvas c) {
            if (cap.isEmpty() || hidden) return;
            float r = panel ? panelRadius : effectiveRadius();
            if (panel && !blurTried) {
                blurTried = true;
                blur = createBlur(key, 40, r);
                if (blur != null) blur.setCornerRadius(r);
            }
            if (blur != null) {
                blur.setVisible(true, false);
                blur.setBounds((int) cap.left, (int) cap.top, (int) cap.right, (int) cap.bottom);
                blur.draw(c);
            } else if (panel) {
                if (popupFrost == null) {
                    popupFrost = new Paint(Paint.ANTI_ALIAS_FLAG);
                    popupFrost.setColor(dark ? 0xEB1C1F27 : 0xF0EEF0F4);
                }
                c.drawRoundRect(cap, r, r, popupFrost);
            }
            if (accent != 0) {
                if (accentPaint == null) accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                accentPaint.setColor(accent);
                c.drawRoundRect(cap, r, r, accentPaint);
            }
            if (!sShaderBroken) {
                int saved = -1;
                try {
                    if (shader == null) {
                        shader = new RuntimeShader(CAP_SHADER);
                        glass.setShader(shader);
                    }
                    shader.setFloatUniform("size", cap.width(), cap.height());
                    shader.setFloatUniform("radius", r);
                    shader.setFloatUniform("dark", dark ? 1f : 0f);
                    shader.setFloatUniform("light", sLightX, sLightY);
                    shader.setFloatUniform("press", Math.min(1f, Math.max(press, KeyGoo.pressOf(key))));
                    shader.setFloatUniform("dp", dp);
                    shader.setFloatUniform("density", panel ? 2.4f : 1f);
                    RectF m = mergeRect;
                    shader.setFloatUniform("merge", m != null ? 1f : 0f);
                    shader.setFloatUniform("rectB",
                            m != null ? m.left : 0f, m != null ? m.top : 0f,
                            m != null ? m.right : 0f, m != null ? m.bottom : 0f);
                    shader.setFloatUniform("radiusB", mergeRadius);
                    shader.setFloatUniform("k", mergeK);
                    saved = c.save();
                    c.translate(cap.left, cap.top);
                    if (m != null) {
                        float pad = mergeK;
                        c.drawRect(Math.min(0f, m.left) - pad, Math.min(0f, m.top) - pad,
                                Math.max(cap.width(), m.right) + pad,
                                Math.max(cap.height(), m.bottom) + pad, glass);
                    } else {
                        c.drawRect(0f, 0f, cap.width(), cap.height(), glass);
                    }
                    c.restore();
                    sShaderFailures = 0;
                    return;
                } catch (Throwable t) {
                    if (saved >= 0) {
                        try {
                            c.restoreToCount(saved);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (++sShaderFailures >= 3) sShaderBroken = true;
                }
            }
            c.drawRoundRect(cap, r, r, fill);
            c.drawRoundRect(cap, r, r, spec);
            if (press > 0.01f) {
                glow.setAlpha((int) (255 * press));
                c.drawRoundRect(cap, r, r, glow);
            }
            RectF in = new RectF(cap);
            in.inset(1.5f * dp, 1.5f * dp);
            c.drawRoundRect(in, Math.max(0f, r - 1.5f * dp), Math.max(0f, r - 1.5f * dp), lip);
            RectF e = new RectF(cap);
            e.inset(0.5f * dp, 0.5f * dp);
            c.drawRoundRect(e, r, r, rim);
        }

        @Override
        public boolean isStateful() {
            return true;
        }

        @Override
        protected boolean onStateChange(int[] state) {
            boolean p = false;
            for (int s : state) {
                if (s == android.R.attr.state_pressed) {
                    p = true;
                    break;
                }
            }
            if (p == pressed) return false;
            pressed = p;
            animatePress(p);
            return true;
        }

        private void animatePress(boolean down) {
            if (KeyGoo.owns(key)) return;
            if (anim != null) anim.cancel();
            anim = ValueAnimator.ofFloat(press, down ? 1f : 0f);
            anim.setDuration(down ? 90L : 420L);
            anim.setInterpolator(down
                    ? new PathInterpolator(0.2f, 0f, 0f, 1f)
                    : new PathInterpolator(0.34f, 1.56f, 0.64f, 1f));
            anim.addUpdateListener(a -> {
                if (KeyGoo.recentlyTouched(key)) {
                    a.cancel();
                    return;
                }
                press = (Float) a.getAnimatedValue();
                key.setScaleX(1f + 0.06f * press);
                key.setScaleY(1f - 0.08f * press);
                invalidateSelf();
            });
            anim.start();
        }

        @Override
        public void setAlpha(int alpha) {}

        @Override
        public void setColorFilter(ColorFilter colorFilter) {}

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    // ---- KeyGoo: 120 Hz Choreographer finger-tracked liquid press & neighbour fusion ----

    private static final class KeyGoo {
        private static final ArrayList<KeyGoo> sActive = new ArrayList<>();
        private static final ArrayList<WeakReference<View>> sKeys = new ArrayList<>();
        private static boolean sTicking;
        private static long sLastFrameNs;

        private final View key;
        private final Spring press = new Spring();
        private final Spring ox = new Spring();
        private final Spring oy = new Spring();
        private final Spring bridge = new Spring();
        private boolean down;
        private float lx, ly, downLx, downLy, maxMoved;
        private long downAt, lastBridgeNs;
        private View root;
        private View partner;
        private View hidden;
        private boolean connected, bridgeShown;
        private int bdirX, bdirY;

        private KeyGoo(View key) {
            this.key = key;
        }

        static void setKeys(ArrayList<View> ks) {
            sKeys.clear();
            for (View k : ks) sKeys.add(new WeakReference<>(k));
        }

        static KeyGoo of(View key) {
            Object o = key.getTag(TAG_GOO);
            if (o instanceof KeyGoo g) return g;
            KeyGoo g = new KeyGoo(key);
            key.setTag(TAG_GOO, g);
            return g;
        }

        private static KeyGoo peek(View key) {
            Object o = key.getTag(TAG_GOO);
            return (o instanceof KeyGoo g) ? g : null;
        }

        static float pressOf(View key) {
            KeyGoo g = peek(key);
            return (g == null) ? 0f : Math.max(0f, Math.min(1.2f, g.press.value));
        }

        static boolean owns(View key) {
            return peek(key) != null;
        }

        static boolean recentlyTouched(View key) {
            KeyGoo g = peek(key);
            return g != null && (SystemClock.uptimeMillis() - g.downAt) < 2000L;
        }

        static void down(View root, View key, float rx, float ry) {
            KeyGoo g = of(key);
            float[] p = local(root, key, rx, ry);
            g.downAt = SystemClock.uptimeMillis();
            g.down = true;
            g.root = root;
            g.lx = p[0];
            g.ly = p[1];
            g.downLx = p[0];
            g.downLy = p[1];
            g.maxMoved = 0f;
            g.press.target = 1f;
            g.press.velocity += 5f;
            g.setOffsetTarget();
            unclip(key, root);
            g.start();
        }

        static void move(View root, View key, float rx, float ry) {
            KeyGoo g = peek(key);
            if (g == null || !g.down) return;
            float[] p = local(root, key, rx, ry);
            g.lx = p[0];
            g.ly = p[1];
            g.maxMoved = Math.max(g.maxMoved, (float) Math.hypot(p[0] - g.downLx, p[1] - g.downLy));
            g.setOffsetTarget();
            g.start();
        }

        static void up(View key) {
            KeyGoo g = peek(key);
            if (g == null || !g.down) return;
            g.down = false;
            g.press.target = 0f;
            g.ox.target = 0f;
            g.oy.target = 0f;
            g.start();
        }

        private void setOffsetTarget() {
            float w = Math.max(1f, key.getWidth());
            float h = Math.max(1f, key.getHeight());
            float nx = (lx - w / 2f) / (w / 2f);
            float ny = (ly - h / 2f) / (h / 2f);
            ox.target = nx / (1f + Math.abs(nx) * 0.6f);
            oy.target = ny / (1f + Math.abs(ny) * 0.6f);
        }

        private void start() {
            if (!sActive.contains(this)) sActive.add(this);
            if (!sTicking) {
                sTicking = true;
                sLastFrameNs = 0L;
                Choreographer.getInstance().postFrameCallback(sFrame);
            }
        }

        private static final Choreographer.FrameCallback sFrame = new Choreographer.FrameCallback() {
            @Override
            public void doFrame(long ns) {
                float dt = (sLastFrameNs == 0L)
                        ? 1f / 120f : Math.min(0.05f, (ns - sLastFrameNs) / 1e9f);
                sLastFrameNs = ns;
                long now = SystemClock.uptimeMillis();
                for (int i = sActive.size() - 1; i >= 0; i--) {
                    KeyGoo g = sActive.get(i);
                    try {
                        if (g.down && (now - g.downAt) > 6000L) up(g.key);
                        if (!g.step(dt)) sActive.remove(i);
                    } catch (Throwable t) {
                        g.resetKey();
                        sActive.remove(i);
                    }
                }
                if (sActive.isEmpty()) {
                    sTicking = false;
                } else {
                    Choreographer.getInstance().postFrameCallback(this);
                }
            }
        };

        private boolean step(float dt) {
            float kP = down ? 680f : 420f;
            float zP = down ? 0.60f : 0.44f;
            float kO = down ? 520f : 320f;
            float zO = down ? 0.72f : 0.50f;
            float rem = dt;
            while (rem > 0f) {
                float h = Math.min(0.004f, rem);
                press.step(kP, zP, h);
                ox.step(kO, zO, h);
                oy.step(kO, zO, h);
                if (bridge.target > 0f) bridge.step(900f, 0.85f, h);
                else bridge.step(140f, 0.90f, h);
                rem -= h;
            }
            applyTransform();
            long nowNs = System.nanoTime();
            if (nowNs - lastBridgeNs > 15_000_000L) {
                lastBridgeNs = nowNs;
                updateBridge();
            }
            boolean settled = !down && press.settled() && ox.settled() && oy.settled()
                    && !bridgeShown && bridge.value < 0.02f;
            if (settled) {
                resetKey();
                return false;
            }
            return true;
        }

        private void resetKey() {
            press.reset();
            ox.reset();
            oy.reset();
            bridge.target = 0f;
            bridge.reset();
            if (bridgeShown) {
                restoreHidden();
                if (key.getBackground() instanceof KeyDrawable kd) kd.merge(null, 0f, 0f);
                bridgeShown = false;
            }
            connected = false;
            partner = null;
            key.setScaleX(1f);
            key.setScaleY(1f);
            key.setTranslationX(0f);
            key.setTranslationY(0f);
            key.setTranslationZ(0f);
            applyLens(key, 0f, 0f, 0f);
            if (key.getBackground() instanceof KeyDrawable) key.getBackground().invalidateSelf();
        }

        private void applyTransform() {
            float w = key.getWidth(), h = key.getHeight();
            float p = press.value;
            if (key.getBackground() instanceof KeyDrawable) key.getBackground().invalidateSelf();
            applyLens(key, (bridgeShown || connected) ? 0f : p,
                    Math.max(0f, Math.min(w, lx)), Math.max(0f, Math.min(h, ly)));
            float ax = Math.abs(ox.value), ay = Math.abs(oy.value);
            float swell = 1f + 0.10f * p;
            float sx = swell * (1f + 0.16f * ax - 0.07f * ay);
            float sy = swell * (1f + 0.16f * ay - 0.07f * ax);
            key.setPivotX(w / 2f);
            key.setPivotY(h / 2f);
            key.setScaleX(sx);
            key.setScaleY(sy);
            key.setTranslationX(ox.value * w * 0.16f);
            key.setTranslationY(oy.value * h * 0.12f - p * h * 0.04f);
            key.setTranslationZ(4f * key.getResources().getDisplayMetrics().density
                    * Math.max(0f, Math.min(1.2f, p)));
        }

        private void updateBridge() {
            Object capO = key.getTag(TAG_CAP);
            if (root == null || sShaderBroken || !(capO instanceof RectF cap)) {
                if (bridgeShown) {
                    restoreHidden();
                    if (key.getBackground() instanceof KeyDrawable kd) kd.merge(null, 0f, 0f);
                    bridgeShown = false;
                }
                connected = false;
                partner = null;
                bridge.target = 0f;
                return;
            }
            float dp = key.getResources().getDisplayMetrics().density;
            if (down) {
                float mx = Math.abs(ox.value), my = Math.abs(oy.value);
                int dx = 0, dy = 0;
                if (Math.max(mx, my) > 0.22f) {
                    if (mx >= my) dx = ox.value > 0 ? 1 : -1;
                    else dy = oy.value > 0 ? 1 : -1;
                }
                boolean dragging = maxMoved > 10f * dp
                        && (SystemClock.uptimeMillis() - downAt) > 90L
                        && Math.max(mx, my) > 0.30f;
                if (!connected && dragging) {
                    View n = (dx != 0 || dy != 0) ? neighbour(dx, dy) : null;
                    if (n != null) {
                        float rest = restGap(n, dx, dy);
                        float g = gap(n, dx, dy) + swellReach(cap, dx != 0);
                        if (g < rest * 0.35f) {
                            partner = n;
                            bdirX = dx;
                            bdirY = dy;
                            connected = true;
                            bridge.target = 1f;
                            bridge.velocity += 4f;
                        }
                    }
                } else if (partner != null) {
                    if (gap(partner, bdirX, bdirY) > restGap(partner, bdirX, bdirY) + 5f * dp) {
                        connected = false;
                        bridge.target = 0f;
                    }
                }
            } else if (connected) {
                connected = false;
                bridge.target = 0f;
            }

            boolean want = partner != null && bridge.value > 0.02f;
            if (want && key.getBackground() instanceof KeyDrawable kd) {
                RectF pr = layoutCap(partner);
                if (pr != null) {
                    float[] a = toLocal(pr.left, pr.top);
                    float[] b = toLocal(pr.right, pr.bottom);
                    RectF n = new RectF(Math.min(a[0], b[0]), Math.min(a[1], b[1]),
                            Math.max(a[0], b[0]), Math.max(a[1], b[1]));
                    float rb = capRadius(partner, n, dp);
                    float rest = Math.max(1f, restGap(partner, bdirX, bdirY));
                    float k = (rest * 3f + 4f * dp) * Math.max(0f, Math.min(1.15f, bridge.value));
                    n.offset(-cap.left, -cap.top);
                    kd.merge(n, k, rb);
                    if (!bridgeShown || hidden != partner) {
                        if (hidden != null && hidden != partner) restoreHidden();
                        if (partner.getBackground() instanceof KeyDrawable pkd) pkd.hide(true);
                        hidden = partner;
                    }
                    bridgeShown = true;
                    return;
                }
            }
            if (bridgeShown) {
                if (key.getBackground() instanceof KeyDrawable kd) kd.merge(null, 0f, 0f);
                restoreHidden();
                bridgeShown = false;
                if (partner != null) {
                    KeyGoo n = of(partner);
                    n.root = root;
                    n.ox.velocity += -bdirX * 3.5f;
                    n.oy.velocity += -bdirY * 3.5f;
                    n.start();
                }
                partner = null;
            }
        }

        private void restoreHidden() {
            if (hidden != null && hidden.getBackground() instanceof KeyDrawable pkd) {
                pkd.hide(false);
            }
            hidden = null;
        }

        private float swellReach(RectF cap, boolean hor) {
            float half = hor ? cap.width() / 2f : cap.height() / 2f;
            return half * 0.10f * press.value;
        }

        private View neighbour(int dx, int dy) {
            RectF me = visualCap(key);
            if (me == null) return null;
            View best = null;
            float bestGap = Float.MAX_VALUE;
            float dp = key.getResources().getDisplayMetrics().density;
            for (int i = sKeys.size() - 1; i >= 0; i--) {
                View k = sKeys.get(i).get();
                if (k == null || k == key || k.getVisibility() != View.VISIBLE
                        || !k.isAttachedToWindow()) {
                    continue;
                }
                RectF r = layoutCap(k);
                if (r == null) continue;
                if (dx > 0 && r.centerX() <= me.centerX()
                        || dx < 0 && r.centerX() >= me.centerX()) {
                    continue;
                }
                if (dy > 0 && r.centerY() <= me.centerY()
                        || dy < 0 && r.centerY() >= me.centerY()) {
                    continue;
                }
                float g;
                if (dx != 0) {
                    float ov = Math.min(me.bottom, r.bottom) - Math.max(me.top, r.top);
                    if (ov < Math.min(me.height(), r.height()) * 0.4f) continue;
                    g = dx > 0 ? r.left - me.right : me.left - r.right;
                } else {
                    float ov = Math.min(me.right, r.right) - Math.max(me.left, r.left);
                    if (ov < Math.min(me.width(), r.width()) * 0.3f) continue;
                    g = dy > 0 ? r.top - me.bottom : me.top - r.bottom;
                }
                if (g < -16f * dp || g > 40f * dp) continue;
                if (g < bestGap) {
                    bestGap = g;
                    best = k;
                }
            }
            return best;
        }

        private float gap(View n, int dx, int dy) {
            RectF me = visualCap(key), r = layoutCap(n);
            if (me == null || r == null) return Float.MAX_VALUE;
            if (dx > 0) return r.left - me.right;
            if (dx < 0) return me.left - r.right;
            if (dy > 0) return r.top - me.bottom;
            return me.top - r.bottom;
        }

        private float restGap(View n, int dx, int dy) {
            RectF me = layoutCap(key), r = layoutCap(n);
            if (me == null || r == null) return 0f;
            if (dx > 0) return r.left - me.right;
            if (dx < 0) return me.left - r.right;
            if (dy > 0) return r.top - me.bottom;
            return me.top - r.bottom;
        }

        private RectF layoutCap(View k) {
            Object c = k.getTag(TAG_CAP);
            if (!(c instanceof RectF cap) || root == null) return null;
            float[] o = local(root, k, 0f, 0f);
            RectF r = new RectF(cap);
            r.offset(-o[0], -o[1]);
            return r;
        }

        private RectF visualCap(View k) {
            Object c = k.getTag(TAG_CAP);
            if (!(c instanceof RectF cap) || root == null) return null;
            float[] o = local(root, k, 0f, 0f);
            float ox0 = -o[0], oy0 = -o[1];
            float px = k.getPivotX(), py = k.getPivotY();
            float sx = k.getScaleX(), sy = k.getScaleY();
            float tx = k.getTranslationX(), ty = k.getTranslationY();
            return new RectF(
                    ox0 + px + (cap.left - px) * sx + tx,
                    oy0 + py + (cap.top - py) * sy + ty,
                    ox0 + px + (cap.right - px) * sx + tx,
                    oy0 + py + (cap.bottom - py) * sy + ty);
        }

        private float[] toLocal(float rx, float ry) {
            float[] o = local(root, key, 0f, 0f);
            float ox0 = -o[0], oy0 = -o[1];
            float px = key.getPivotX(), py = key.getPivotY();
            float sx = Math.max(0.01f, key.getScaleX());
            float sy = Math.max(0.01f, key.getScaleY());
            return new float[] {
                px + (rx - ox0 - px - key.getTranslationX()) / sx,
                py + (ry - oy0 - py - key.getTranslationY()) / sy
            };
        }

        static float[] local(View root, View key, float rx, float ry) {
            float ox = 0f, oy = 0f;
            View v = key;
            while (v != null && v != root) {
                ViewParent par = v.getParent();
                ox += v.getLeft() - (par instanceof View pv ? pv.getScrollX() : 0);
                oy += v.getTop() - (par instanceof View pv ? pv.getScrollY() : 0);
                if (v != key) {
                    ox += v.getTranslationX();
                    oy += v.getTranslationY();
                }
                v = (par instanceof View pv) ? pv : null;
            }
            return new float[] { rx - ox, ry - oy };
        }

        private static void unclip(View key, View root) {
            ViewParent p = key.getParent();
            while (p instanceof ViewGroup g && p != root) {
                if (g.getClipChildren()) g.setClipChildren(false);
                if (g.getClipToPadding()) g.setClipToPadding(false);
                p = g.getParent();
            }
        }

        private static final class Spring {
            float value, velocity, target;

            void step(float k, float zeta, float h) {
                float c = 2f * zeta * (float) Math.sqrt(k);
                float a = k * (target - value) - c * velocity;
                velocity += a * h;
                value += velocity * h;
            }

            boolean settled() {
                return Math.abs(target - value) < 0.002f && Math.abs(velocity) < 0.02f;
            }

            void reset() {
                value = target;
                velocity = 0f;
            }
        }
    }
}
