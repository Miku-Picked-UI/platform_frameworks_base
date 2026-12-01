/*
 * SPDX-FileCopyrightText: 2026 Miku-Picked UI
 * SPDX-License-Identifier: Apache-2.0
 *
 * Native SystemUI port of Bezel Pop (reverse-engineered from BezelPop 2.2 by dev.flexy):
 * draws a spring-animated black bezel bulge on the screen edge next to the pressed hardware
 * button (Volume Up, Volume Down, Side Key) using tangent convex/concave circular arcs and
 * smooth-max merging.
 */

package com.android.systemui.picked.bezelpop

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.View
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class BezelPopView(context: Context) : View(context) {

    private val main = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(WindowManager::class.java)!!
    private val displayManager = context.getSystemService(DisplayManager::class.java)!!

    private var values = DEFAULTS.copyOf()
    private val pops = arrayOf(Pop(0), Pop(1), Pop(2))
    private val shapes = arrayOf(Shape(), Shape(), Shape())

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val path = Path()
    private val rotationMatrix = Matrix()
    private val natural = Point()

    private var added = false
    private var animating = false
    private var lastFrame = 0L

    private val frame = Runnable { onFrame() }
    private val endPreviewAll = Runnable {
        for (pop in pops) {
            pop.release(0L)
        }
    }

    fun updateValues(newValues: IntArray) {
        values = clamp(newValues)
        if (animating) invalidate()
    }

    fun preview(button: Int, hold: Boolean) {
        if (button == PREVIEW_ALL) {
            main.removeCallbacks(endPreviewAll)
            for (pop in pops) {
                if (values[onIndex(pop.button)] != 0) {
                    onKey(pop.button, down = true, isPreview = true)
                }
            }
            main.postDelayed(endPreviewAll, PREVIEW_ALL_MS)
        } else if (button in 0..2) {
            onKey(button, down = true, isPreview = true)
            if (!hold) {
                onKey(button, down = false, isPreview = true)
            }
        }
        go()
    }

    fun onKey(button: Int, down: Boolean, isPreview: Boolean) {
        if (button !in 0..2) return
        val pop = pops[button]
        if (down) {
            if ((isPreview || (values[ENABLED] != 0 && values[onIndex(button)] != 0)) && ensureWindow()) {
                pop.press()
            }
            return
        }
        val linger = max(values[LINGER], if (isPreview) 400 else 0).toLong()
        pop.release(linger)
    }

    private fun dp(): Float = resources.displayMetrics.density

    private fun pos(button: Int): Float = (naturalSize().y * values[posIndex(button)]) / 1000f

    private fun naturalSize(): Point {
        val display = displayManager.getDisplay(0) ?: return natural
        @Suppress("DEPRECATION")
        display.getRealSize(natural)
        val rot = display.rotation
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            val tmp = natural.x
            natural.x = natural.y
            natural.y = tmp
        }
        return natural
    }

    private fun ensureWindow(): Boolean {
        if (added) return true
        return try {
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_NAVIGATION_BAR_PANEL,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                title = "BezelPop"
                setTrustedOverlay()
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            visibility = INVISIBLE
            wm.addView(this, lp)
            added = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "failed to add BezelPop window", t)
            false
        }
    }

    private fun go() {
        if (!added) return
        visibility = VISIBLE
        if (!animating) {
            animating = true
            lastFrame = System.nanoTime()
            postOnAnimation(frame)
        }
    }

    private fun onFrame() {
        val now = System.nanoTime()
        val dt = min(0.033333335f, (now - lastFrame) / 1.0e9f)
        lastFrame = now

        val speed = values[SPEED] / 100f
        val stiffness = STIFFNESS * speed * speed
        val damping = 1f - (values[BOUNCE] / 100f) * 0.75f
        val squeeze = values[SQUEEZE] / 100f
        val baseDepth = values[DEPTH] * dp()

        var allIdle = true
        for (pop in pops) {
            if (pop.pressed) {
                pop.depth.target = baseDepth * (0.5f * squeeze + 1f)
            }
            pop.length.target =
                if (pop.depth.target > 0f) {
                    (if (pop.pressed) 0.12f * squeeze + 1f else 1f) * pop.len()
                } else {
                    pop.len() * 0.6f
                }
            pop.depth.step(dt, stiffness, damping)
            pop.length.step(dt, stiffness, min(1f, damping + 0.15f))
            if (!pop.idle()) allIdle = false
        }

        invalidate()
        if (allIdle) {
            animating = false
            visibility = INVISIBLE
        } else {
            postOnAnimation(frame)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val nat = naturalSize()
        val display = displayManager.getDisplay(0)
        when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 ->
                rotationMatrix.setValues(floatArrayOf(0f, 1f, 0f, -1f, 0f, nat.x.toFloat(), 0f, 0f, 1f))
            Surface.ROTATION_180 ->
                rotationMatrix.setValues(floatArrayOf(-1f, 0f, nat.x.toFloat(), 0f, -1f, nat.y.toFloat(), 0f, 0f, 1f))
            Surface.ROTATION_270 ->
                rotationMatrix.setValues(floatArrayOf(0f, -1f, nat.y.toFloat(), 1f, 0f, 0f, 0f, 0f, 1f))
            else -> rotationMatrix.reset()
        }
        canvas.save()
        canvas.concat(rotationMatrix)
        if (buildEdgePath(rightEdge = false, screenWidth = nat.x)) {
            canvas.drawPath(path, fill)
        }
        if (buildEdgePath(rightEdge = true, screenWidth = nat.x)) {
            canvas.drawPath(path, fill)
        }
        canvas.restore()
    }

    private fun buildEdgePath(rightEdge: Boolean, screenWidth: Int): Boolean {
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (pop in pops) {
            val s = computeShape(pop, rightEdge)
            if (s != null) {
                minY = min(minY, s.center - s.outer)
                maxY = max(maxY, s.center + s.outer)
            }
        }
        if (minY >= maxY) return false

        path.rewind()
        val steps = min(900, max(48, ((maxY - minY) / 1.5f).roundToInt()))
        path.moveTo(edgeX(-2f, rightEdge, screenWidth), minY)
        for (i in 0..steps) {
            val y = minY + ((maxY - minY) * i) / steps
            var depth = 0f
            for (s in shapes) {
                if (s.on) {
                    depth = smoothMax(depth, s.at(y), s.depth * 0.6f)
                }
            }
            path.lineTo(edgeX(depth, rightEdge, screenWidth), y)
        }
        path.lineTo(edgeX(-2f, rightEdge, screenWidth), maxY)
        path.close()
        return true
    }

    private fun computeShape(pop: Pop, rightEdge: Boolean): Shape? {
        val s = shapes[pop.button]
        val d = pop.depth.value
        val len = pop.length.value
        val onRight = values[edgeIndex(pop.button)] != 0
        s.on = d > 0.3f && len > 0f && onRight == rightEdge
        if (!s.on) return null

        val ramp = (1.5f + (values[ROUND] / 100f) * 2.5f) * d
        val footRatio = 0.8f - (0.6f * values[FOOT] / 100f)
        val radius = (ramp * ramp + d * d) / (2f * d)
        s.depth = d
        s.convex = radius * footRatio
        s.concave = radius - s.convex
        s.ramp = ramp
        s.turn = footRatio * ramp
        s.flat = max(0f, len / 2f - ramp / 2f)
        s.outer = s.flat + ramp
        s.center = pos(pop.button)
        return s
    }

    private inner class Pop(val button: Int) {
        val depth = Spring()
        val length = Spring()
        var pressed = false
        val retract = Runnable {
            pressed = false
            depth.target = 0f
            go()
        }

        fun press() {
            main.removeCallbacks(retract)
            if (depth.value < 0.5f && depth.target <= 0f) {
                depth.reset(0f)
                length.reset(len() * 0.6f)
            }
            pressed = true
            go()
        }

        fun release(lingerMs: Long) {
            if (!pressed) return
            main.removeCallbacks(retract)
            if (lingerMs > 0L) {
                pressed = false
                depth.target = values[DEPTH] * dp()
                main.postDelayed(retract, lingerMs)
                go()
                return
            }
            retract.run()
        }

        fun len(): Float = values[lenIndex(button)] * dp()

        fun idle(): Boolean =
            !pressed && depth.target <= 0f && depth.value < 0.3f && abs(depth.velocity) < 3f
    }

    private class Shape {
        var on = false
        var center = 0f
        var depth = 0f
        var convex = 0f
        var concave = 0f
        var ramp = 0f
        var turn = 0f
        var flat = 0f
        var outer = 0f

        fun at(y: Float): Float {
            val a = abs(y - center) - flat
            if (a <= 0f) return depth
            if (a >= ramp) return 0f
            if (a <= turn) {
                return sqrt(max(0f, convex * convex - a * a)) + (depth - convex)
            }
            val b = ramp - a
            return concave - sqrt(max(0f, concave * concave - b * b))
        }
    }

    private class Spring {
        var value = 0f
        var target = 0f
        var velocity = 0f

        fun reset(v: Float) {
            value = v
            target = v
            velocity = 0f
        }

        fun step(dt: Float, stiffness: Float, damping: Float) {
            val step = 1f / 480f
            val c = 2f * damping * sqrt(stiffness)
            var t = 0f
            while (t < dt) {
                velocity += (-stiffness * (value - target) - c * velocity) * step
                value += velocity * step
                t += step
            }
        }
    }

    companion object {
        private const val TAG = "BezelPopView"
        private const val PREVIEW_ALL_MS = 2500L
        private const val STIFFNESS = 420f

        const val PREVIEW_ALL = -2

        const val ENABLED = 0
        const val DEPTH = 13
        const val BOUNCE = 14
        const val SPEED = 15
        const val SQUEEZE = 16
        const val LINGER = 17
        const val ROUND = 18
        const val HIDE_PANEL = 19
        const val FOOT = 20

        val KEYS = arrayOf(
            "picked_bezel_pop",
            "picked_bezel_pop_up_on",
            "picked_bezel_pop_up_edge",
            "picked_bezel_pop_up_pos",
            "picked_bezel_pop_up_len",
            "picked_bezel_pop_down_on",
            "picked_bezel_pop_down_edge",
            "picked_bezel_pop_down_pos",
            "picked_bezel_pop_down_len",
            "picked_bezel_pop_side_on",
            "picked_bezel_pop_side_edge",
            "picked_bezel_pop_side_pos",
            "picked_bezel_pop_side_len",
            "picked_bezel_pop_depth",
            "picked_bezel_pop_bounce",
            "picked_bezel_pop_speed",
            "picked_bezel_pop_squeeze",
            "picked_bezel_pop_linger",
            "picked_bezel_pop_round",
            "picked_bezel_pop_hide_panel",
            "picked_bezel_pop_foot",
        )

        val DEFAULTS = intArrayOf(
            0,
            1, 1, 230, 56,
            1, 1, 330, 56,
            1, 1, 460, 80,
            6, 45, 100, 30, 120, 200, 1, 50,
        )

        val MIN = intArrayOf(
            0,
            0, 0, 0, 20,
            0, 0, 0, 20,
            0, 0, 0, 20,
            2, 0, 30, 0, 0, 0, 0, 0,
        )

        val MAX = intArrayOf(
            1,
            1, 1, 1000, 250,
            1, 1, 1000, 250,
            1, 1, 1000, 250,
            24, 100, 250, 100, 1500, 400, 1, 100,
        )

        fun onIndex(button: Int): Int = button * 4 + 1
        fun edgeIndex(button: Int): Int = button * 4 + 2
        fun posIndex(button: Int): Int = button * 4 + 3
        fun lenIndex(button: Int): Int = button * 4 + 4

        fun clamp(input: IntArray): IntArray {
            val out = DEFAULTS.copyOf()
            val n = min(out.size, input.size)
            for (i in 0 until n) {
                out[i] = input[i].coerceIn(MIN[i], MAX[i])
            }
            return out
        }

        private fun smoothMax(a: Float, b: Float, k: Float): Float {
            val m = min(k, 2f * min(a, b))
            if (m <= 0f) return max(a, b)
            val h = max(m - abs(a - b), 0f) / m
            return m * h * h * 0.25f + max(a, b)
        }

        private fun edgeX(depth: Float, rightEdge: Boolean, screenWidth: Int): Float =
            if (rightEdge) screenWidth - depth else depth
    }
}
