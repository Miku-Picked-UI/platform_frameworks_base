/*
 * SPDX-FileCopyrightText: 2026 DrDisagree, Miku-Picked UI
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Ported from Glass Layer (github.com/Mahmud0808/GlassLayer, GPL-3.0): LiquidGlassShader and
 * LiquidGlassRenderer.drawSource, in Java. Refracts a small RenderNode (what lies under a glass
 * thumb) through a rounded lens with a lit rim, a soft inner shadow and chromatic dispersion.
 */

package com.android.internal.graphics.picked;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.RecordingCanvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;

/**
 * A Liquid Glass lens drawn from a source RenderNode, with no screen capture.
 *
 * @hide
 */
final class GlassLens {

    // QWEA0/Liquid-Glass-Android (v2.0) defaults.
    private static final float BEVEL_WIDTH_PX = 48f;
    private static final float REFRACT_HEIGHT_PX = 160f;
    private static final float FALLOFF = 2.0f;
    private static final float DISPERSION = 0.10f;
    private static final float SATURATION = 1.40f;
    private static final float RIM_BAND_MAX_PX = 6.0f;
    private static final float ADAPTIVE_REF_PX = 330f; // 110dp at ~3x density

    // QWEA0/Liquid-Glass-Android default light direction (top-left, pointing down-right).
    private static final float LIGHT_X = 0.866f;
    private static final float LIGHT_Y = 0.5f;

    private static final String SOURCE = ""
            + "uniform shader image;\n"
            + "uniform float2 origin;\n"
            + "uniform float2 size;\n"
            + "uniform float4 radii;\n"
            + "uniform float bevel;\n"
            + "uniform float refractPx;\n"
            + "uniform float falloff;\n"
            + "uniform float dispersion;\n"
            + "uniform float specStrength;\n"
            + "uniform float rimBandMax;\n"
            + "uniform float saturation;\n"
            + "uniform float2 lightDir;\n"
            + "float sdRoundedBox4(float2 p, float2 b, float4 r) {\n"
            + "    float rx = (p.x > 0.0) ? ((p.y > 0.0) ? r.z : r.y) : ((p.y > 0.0) ? r.w : r.x);\n"
            + "    float2 q = abs(p) - b + rx;\n"
            + "    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - rx;\n"
            + "}\n"
            + "half4 main(float2 coord) {\n"
            + "    float2 halfSize = size * 0.5;\n"
            + "    float2 p = coord - (origin + halfSize);\n"
            + "    float d = sdRoundedBox4(p, halfSize, radii);\n"
            + "    float cov = clamp(0.5 - d / 1.5, 0.0, 1.0);\n"
            + "    if (cov <= 0.004) return half4(0.0);\n"
            + "    float2 n = float2(\n"
            + "        sdRoundedBox4(p + float2(1.0, 0.0), halfSize, radii)\n"
            + "            - sdRoundedBox4(p - float2(1.0, 0.0), halfSize, radii),\n"
            + "        sdRoundedBox4(p + float2(0.0, 1.0), halfSize, radii)\n"
            + "            - sdRoundedBox4(p - float2(0.0, 1.0), halfSize, radii));\n"
            + "    float nLen = length(n);\n"
            + "    n = (nLen > 0.0001) ? (n / nLen) : float2(0.0, -1.0);\n"
            + "    float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);\n"
            + "    float slope;\n"
            + "    if (falloff > 0.001) {\n"
            + "        float gB = pow(5.0, -falloff);\n"
            + "        slope = (pow(1.0 + 4.0 * t, -falloff) - gB) / (1.0 - gB);\n"
            + "    } else {\n"
            + "        float edge = 1.0 - t;\n"
            + "        slope = edge * edge;\n"
            + "    }\n"
            + "    float2 offset = -n * (slope * refractPx);\n"
            + "    float2 lo = origin + float2(1.0);\n"
            + "    float2 hi = origin + size - float2(1.0);\n"
            + "    float2 cR = clamp(coord + offset * (1.0 - dispersion * slope), lo, hi);\n"
            + "    float2 cG = clamp(coord + offset, lo, hi);\n"
            + "    float2 cB = clamp(coord + offset * (1.0 + dispersion * slope), lo, hi);\n"
            + "    half4 gSample = image.eval(cG);\n"
            + "    float a = float(gSample.a);\n"
            + "    float3 col = float3(image.eval(cR).r, gSample.g, image.eval(cB).b);\n"
            + "    if (a > 0.001) col = clamp(col / a, float3(0.0), float3(1.0));\n"
            + "    float lum = dot(col, float3(0.2126, 0.7152, 0.0722));\n"
            + "    if (saturation <= 1.0) {\n"
            + "        col = mix(float3(lum), col, saturation);\n"
            + "    } else {\n"
            + "        float satNow = max(col.r, max(col.g, col.b)) - min(col.r, min(col.g, col.b));\n"
            + "        float room = 1.0 - smoothstep(0.2, 0.85, satNow);\n"
            + "        float hl = 1.0 - smoothstep(0.75, 0.98, lum);\n"
            + "        float amount = 1.0 + (saturation - 1.0) * mix(0.3, 1.0, room * hl);\n"
            + "        col = clamp(mix(float3(lum), col, amount), float3(0.0), float3(1.0));\n"
            + "    }\n"
            + "    float facing = dot(n, -lightDir);\n"
            + "    float lobeF = facing > 0.0 ? pow(facing, 4.5) : 0.0;\n"
            + "    float lobeB = facing < 0.0 ? pow(-facing, 4.5) : 0.0;\n"
            + "    float bandW = clamp(bevel * 0.3, 2.0, rimBandMax);\n"
            + "    float glowIn = clamp((-d - 1.0) / 2.0, 0.0, 1.0);\n"
            + "    float gBase = clamp(1.0 - (-d - 3.0) / bandW, 0.0, 1.0);\n"
            + "    float glow = glowIn * (gBase > 0.0 ? pow(gBase, 1.5) : 0.0) * cov;\n"
            + "    float hair = clamp(1.0 - abs(d + 1.0) / 2.0, 0.0, 1.0) * cov;\n"
            + "    float spec = (hair * 0.70 * (lobeF + lobeB) + glow * 0.10 * lobeF) * specStrength;\n"
            + "    float outA = clamp(max(a, spec), 0.0, 1.0) * cov;\n"
            + "    if (outA < 0.02) return half4(0.0);\n"
            + "    float3 premul = clamp(col * a + float3(spec), float3(0.0), float3(1.0)) * cov;\n"
            + "    return half4(half3(min(premul, float3(outA))), half(outA));\n"
            + "}\n";

    private final RuntimeShader mShader = new RuntimeShader(SOURCE);
    private final RenderNode mNode = new RenderNode("GlassLayerLens");
    private final Matrix mMatrix = new Matrix();
    private final float mRefraction;
    private final float mRim;

    GlassLens(float refraction, float reflection, float rim, float shadow) {
        mRefraction = refraction;
        mRim = rim;
    }

    /**
     * Draws {@code source}, mapped by {@code sourceMatrix}, through a lens of the given size and
     * corner radius at the canvas origin, clipped to {@code clip}.
     */
    void drawSource(Canvas canvas, Path clip, RenderNode source, Matrix sourceMatrix,
            float width, float height, float radius, float alpha) {
        if (!canvas.isHardwareAccelerated() || width <= 0f || height <= 0f || alpha <= 0f) return;
        int pad = (int) Math.ceil(Math.min(width, height) * 0.25f);
        int nodeWidth = (int) Math.ceil(width + pad * 2);
        int nodeHeight = (int) Math.ceil(height + pad * 2);

        mNode.setPosition(0, 0, nodeWidth, nodeHeight);
        RecordingCanvas recording = mNode.beginRecording(nodeWidth, nodeHeight);
        try {
            mMatrix.set(sourceMatrix);
            mMatrix.postTranslate(pad, pad);
            recording.concat(mMatrix);
            recording.drawRenderNode(source);
        } finally {
            mNode.endRecording();
        }

        float minDim = Math.min(width, height);
        float r = Math.min(radius, minDim / 2f);
        float bevelEff = Math.max(Math.min(BEVEL_WIDTH_PX, minDim * 0.3f), 2f);
        float refractCap = 0.7f * minDim * Math.min(1f, minDim / ADAPTIVE_REF_PX);
        float refractEff = Math.min(REFRACT_HEIGHT_PX * mRefraction * 0.5f, refractCap);
        float rimBandMax = Math.max(Math.min(RIM_BAND_MAX_PX, minDim * 0.05f), 2f);

        mShader.setFloatUniform("lightDir", LIGHT_X, LIGHT_Y);
        mShader.setFloatUniform("origin", pad, pad);
        mShader.setFloatUniform("size", width, height);
        mShader.setFloatUniform("radii", r, r, r, r);
        mShader.setFloatUniform("bevel", bevelEff);
        mShader.setFloatUniform("refractPx", refractEff);
        mShader.setFloatUniform("falloff", FALLOFF);
        mShader.setFloatUniform("dispersion", DISPERSION);
        mShader.setFloatUniform("specStrength", mRim);
        mShader.setFloatUniform("rimBandMax", rimBandMax);
        mShader.setFloatUniform("saturation", SATURATION);
        mNode.setRenderEffect(RenderEffect.createRuntimeShaderEffect(mShader, "image"));
        mNode.setAlpha(alpha);

        int count = canvas.save();
        canvas.clipPath(clip);
        canvas.translate(-pad, -pad);
        canvas.drawRenderNode(mNode);
        canvas.restoreToCount(count);
    }
}
