/*
 * SPDX-FileCopyrightText: 2026 Miku-Picked UI
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.picked.bezelpop

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.UserHandle
import android.provider.Settings
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import javax.inject.Inject

/**
 * Miku-Picked UI: hosts the Bezel Pop edge overlay, listens for hardware button broadcasts
 * from PhoneWindowManager and live preview broadcasts from Picked Settings.
 */
@SysUISingleton
class BezelPopController
@Inject
constructor(
    private val context: Context,
    @Main private val mainHandler: Handler,
) : CoreStartable {

    private var view: BezelPopView? = null

    override fun start() {
        val bezel = BezelPopView(context)
        view = bezel
        loadSettings()

        val resolver = context.contentResolver
        val observer =
            object : ContentObserver(mainHandler) {
                override fun onChange(selfChange: Boolean) = loadSettings()
            }
        for (key in BezelPopView.KEYS) {
            resolver.registerContentObserver(
                Settings.Secure.getUriFor(key),
                false,
                observer,
                UserHandle.USER_ALL,
            )
        }

        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    val button = intent.getIntExtra(EXTRA_BUTTON, -1)
                    val down = intent.getBooleanExtra(EXTRA_DOWN, false)
                    bezel.onKey(button, down, isPreview = false)
                }
            },
            IntentFilter(ACTION_KEY),
            android.Manifest.permission.INJECT_EVENTS,
            mainHandler,
            Context.RECEIVER_EXPORTED,
        )

        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    loadSettings()
                    val preview = intent.getIntExtra(EXTRA_PREVIEW, -1)
                    val hold = intent.getBooleanExtra(EXTRA_HOLD, false)
                    if (preview == BezelPopView.PREVIEW_ALL || preview in 0..2) {
                        bezel.preview(preview, hold)
                    }
                }
            },
            IntentFilter(ACTION_PREVIEW),
            null,
            mainHandler,
            Context.RECEIVER_EXPORTED,
        )
    }

    private fun loadSettings() {
        val resolver = context.contentResolver
        val vals = IntArray(BezelPopView.KEYS.size)
        for (i in BezelPopView.KEYS.indices) {
            vals[i] =
                Settings.Secure.getIntForUser(
                    resolver,
                    BezelPopView.KEYS[i],
                    BezelPopView.DEFAULTS[i],
                    UserHandle.USER_CURRENT,
                )
        }
        view?.updateValues(vals)
    }

    companion object {
        const val ACTION_KEY = "com.android.systemui.picked.bezelpop.KEY"
        const val ACTION_PREVIEW = "com.android.systemui.picked.bezelpop.PREVIEW"
        const val EXTRA_BUTTON = "button"
        const val EXTRA_DOWN = "down"
        const val EXTRA_PREVIEW = "preview"
        const val EXTRA_HOLD = "hold"
    }
}
