/*
 * Copyright (C) 2026 The PenguinOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.internal.penguin.glass;

import android.annotation.ColorInt;
import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.view.View;

/**
 *
 *
 * @hide
 */
public final class LiquidGlass {

    // QWEA0/Liquid-Glass-Android (v2.0) single-pass AGSL lens shader.
    private static final String SHADER = ""
            + "uniform shader content;\n"
            + "uniform float4 shape;\n"
            + "uniform float radius;\n"
            + "uniform float bevel;\n"
            + "uniform float refractPx;\n"
            + "uniform float falloff;\n"
            + "uniform float dispersion;\n"
            + "uniform float saturation;\n"
            + "uniform float specStrength;\n"
            + "uniform float rimBandMax;\n"
            + "uniform float2 lightDir;\n"
            + "uniform float innerShadow;\n"
            + "uniform float innerShadowWidth;\n"
            + "layout(color) uniform half4 tint;\n"
            + "\n"
            + "float sdRoundedBox(float2 p, float2 b, float r) {\n"
            + "  float2 q = abs(p) - b + r;\n"
            + "  return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;\n"
            + "}\n"
            + "\n"
            + "half4 main(float2 coord) {\n"
            + "  float2 center = (shape.xy + shape.zw) * 0.5;\n"
            + "  float2 halfSize = (shape.zw - shape.xy) * 0.5;\n"
            + "  float r = min(radius, min(halfSize.x, halfSize.y));\n"
            + "  float2 p = coord - center;\n"
            + "  float d = sdRoundedBox(p, halfSize, r);\n"
            + "  float cov = clamp(0.5 - d / 1.5, 0.0, 1.0);\n"
            + "  if (cov <= 0.004) return half4(0.0);\n"
            + "\n"
            + "  float2 n = float2(\n"
            + "      sdRoundedBox(p + float2(1.0, 0.0), halfSize, r)\n"
            + "          - sdRoundedBox(p - float2(1.0, 0.0), halfSize, r),\n"
            + "      sdRoundedBox(p + float2(0.0, 1.0), halfSize, r)\n"
            + "          - sdRoundedBox(p - float2(0.0, 1.0), halfSize, r));\n"
            + "  float nLen = length(n);\n"
            + "  n = (nLen > 0.0001) ? (n / nLen) : float2(0.0, -1.0);\n"
            + "\n"
            + "  float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);\n"
            + "  float slope;\n"
            + "  if (falloff > 0.001) {\n"
            + "    float gB = pow(5.0, -falloff);\n"
            + "    slope = (pow(1.0 + 4.0 * t, -falloff) - gB) / (1.0 - gB);\n"
            + "  } else {\n"
            + "    float edge = 1.0 - t;\n"
            + "    slope = edge * edge;\n"
            + "  }\n"
            + "\n"
            + "  float2 offset = -n * (slope * refractPx);\n"
            + "  float2 cR = coord + offset * (1.0 - dispersion * slope);\n"
            + "  float2 cG = coord + offset;\n"
            + "  float2 cB = coord + offset * (1.0 + dispersion * slope);\n"
            + "  if (halfSize.x > 1.0 && halfSize.y > 1.0) {\n"
            + "    float2 lo = shape.xy + float2(1.0);\n"
            + "    float2 hi = shape.zw - float2(1.0);\n"
            + "    cR = clamp(cR, lo, hi);\n"
            + "    cG = clamp(cG, lo, hi);\n"
            + "    cB = clamp(cB, lo, hi);\n"
            + "  }\n"
            + "\n"
            + "  float3 col;\n"
            + "  if (dispersion > 0.001 && slope > 0.001) {\n"
            + "    col = float3(content.eval(cR).r, content.eval(cG).g, content.eval(cB).b);\n"
            + "  } else {\n"
            + "    col = float3(content.eval(cG).rgb);\n"
            + "  }\n"
            + "\n"
            + "  float lum = dot(col, float3(0.2126, 0.7152, 0.0722));\n"
            + "  if (saturation <= 1.0) {\n"
            + "    col = mix(float3(lum), col, saturation);\n"
            + "  } else {\n"
            + "    float satNow = max(col.r, max(col.g, col.b)) - min(col.r, min(col.g, col.b));\n"
            + "    float room = 1.0 - smoothstep(0.2, 0.85, satNow);\n"
            + "    float hl = 1.0 - smoothstep(0.75, 0.98, lum);\n"
            + "    float amount = 1.0 + (saturation - 1.0) * mix(0.3, 1.0, room * hl);\n"
            + "    col = clamp(mix(float3(lum), col, amount), float3(0.0), float3(1.0));\n"
            + "  }\n"
            + "\n"
            + "  if (tint.a > 0.002) {\n"
            + "    col = mix(col, float3(tint.rgb), float(tint.a));\n"
            + "  } else {\n"
            + "    float lumT = dot(col, float3(0.2126, 0.7152, 0.0722));\n"
            + "    float e = smoothstep(0.35, 0.75, lumT);\n"
            + "    col = mix(col, float3(1.0 - e), 0.14 + 0.08 * e);\n"
            + "  }\n"
            + "\n"
            + "  float facing = dot(n, -lightDir);\n"
            + "  float lobeF = facing > 0.0 ? pow(facing, 4.5) : 0.0;\n"
            + "  float lobeB = facing < 0.0 ? pow(-facing, 4.5) : 0.0;\n"
            + "  float bandW = clamp(bevel * 0.3, 2.0, rimBandMax);\n"
            + "  float glowIn = clamp((-d - 1.0) / 2.0, 0.0, 1.0);\n"
            + "  float gBase = clamp(1.0 - (-d - 3.0) / bandW, 0.0, 1.0);\n"
            + "  float glow = glowIn * (gBase > 0.0 ? pow(gBase, 1.5) : 0.0) * cov;\n"
            + "  float hair = clamp(1.0 - abs(d + 1.0) / 2.0, 0.0, 1.0) * cov;\n"
            + "  float spec = (hair * 0.70 * (lobeF + lobeB) + glow * 0.10 * lobeF) * specStrength;\n"
            + "  col += float3(spec);\n"
            + "\n"
            + "  if (innerShadow > 0.001) {\n"
            + "    float inset = 1.0 - smoothstep(0.0, max(innerShadowWidth, 0.001), -d);\n"
            + "    col *= 1.0 - innerShadow * inset * inset;\n"
            + "  }\n"
            + "  col = clamp(col, float3(0.0), float3(1.0));\n"
            + "  return half4(half3(col * cov), half(cov));\n"
            + "}\n";

    private static final float DEFAULT_FALLOFF = 2.0f;
    private static final float DEFAULT_DISPERSION = 0.10f;
    private static final float DEFAULT_LIGHT_X = 0.866f;
    private static final float DEFAULT_LIGHT_Y = 0.5f;
    private static final float RIM_BAND_MAX_PX = 6.0f;

    private final RuntimeShader mShader = new RuntimeShader(SHADER);
    private float mMinDim = 0f;
    private float mBevel = 48f;
    private float mRefract = 0f;

    {
        mShader.setFloatUniform("falloff", DEFAULT_FALLOFF);
        mShader.setFloatUniform("lightDir", DEFAULT_LIGHT_X, DEFAULT_LIGHT_Y);
        mShader.setFloatUniform("rimBandMax", RIM_BAND_MAX_PX);
        mShader.setFloatUniform("innerShadow", 0f);
        mShader.setFloatUniform("innerShadowWidth", 1f);
    }

    public LiquidGlass setInnerShadow(float width, float strength) {
        mShader.setFloatUniform("innerShadowWidth", Math.max(width, 0.001f));
        mShader.setFloatUniform("innerShadow", strength);
        return this;
    }
    private float mBlurRadius;

    public static final @ColorInt int TINT_LIGHT = 0x99F2F2F7;
    public static final @ColorInt int TINT_DARK = 0x991C1C1E;

    public LiquidGlass setShape(float left, float top, float right, float bottom, float radius) {
        mMinDim = Math.max(0f, Math.min(right - left, bottom - top));
        mShader.setFloatUniform("shape", left, top, right, bottom);
        mShader.setFloatUniform("radius", radius);
        applyAdaptiveLens();
        return this;
    }

    public LiquidGlass setLens(float height, float amount, float dispersion) {
        mBevel = Math.max(height, 2f);
        mRefract = Math.max(amount, 0f);
        float disp;
        if (mRefract <= 0.001f) {
            disp = 0f;
        } else if (dispersion <= 0f) {
            disp = DEFAULT_DISPERSION;
        } else {
            disp = Math.min(0.35f, Math.max(DEFAULT_DISPERSION, dispersion / Math.max(mRefract, 1f)));
        }
        mShader.setFloatUniform("dispersion", disp);
        applyAdaptiveLens();
        return this;
    }

    private void applyAdaptiveLens() {
        float bevelEff = mMinDim > 0f
                ? Math.max(Math.min(mBevel, mMinDim * 0.30f), 2f)
                : Math.max(mBevel, 2f);
        float refractEff = mMinDim > 0f
                ? Math.min(Math.min(mRefract, 22f), mMinDim * 0.16f)
                : Math.min(mRefract, 22f);
        float rimBandMax = mMinDim > 0f
                ? Math.max(Math.min(RIM_BAND_MAX_PX, mMinDim * 0.05f), 2f)
                : RIM_BAND_MAX_PX;
        mShader.setFloatUniform("bevel", bevelEff);
        mShader.setFloatUniform("refractPx", refractEff);
        mShader.setFloatUniform("rimBandMax", rimBandMax);
    }

    public LiquidGlass setLook(float blurRadius, float saturation, float rim, @ColorInt int tint) {
        mBlurRadius = blurRadius;
        mShader.setFloatUniform("saturation", saturation);
        mShader.setFloatUniform("specStrength", Math.max(rim, 0f));
        mShader.setColorUniform("tint", tint);
        return this;
    }

    public RenderEffect build() {
        RenderEffect lens = RenderEffect.createRuntimeShaderEffect(mShader, "content");
        if (mBlurRadius > 0f) {
            lens = RenderEffect.createChainEffect(lens,
                    RenderEffect.createBlurEffect(mBlurRadius, mBlurRadius, Shader.TileMode.CLAMP));
        }
        return lens;
    }

    public void applyTo(View view) {
        view.setBackdropRenderEffect(build());
    }

    public static void removeFrom(View view) {
        view.setBackdropRenderEffect(null);
    }
}
