/*
 * SPDX-FileCopyrightText: 2026 Miku-Picked UI
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.picked

import com.android.systemui.CoreStartable
import com.android.systemui.edgeaurora.EdgeAuroraController
import com.android.systemui.penguin.VolumePanelLooks
import com.android.systemui.picked.refreshrate.PickedRefreshRateController
import com.android.systemui.picked.charging.ChargingAnimationController
import com.android.systemui.picked.oneuisland.OneUislandHost
import com.android.systemui.picked.perfoverlay.PerfOverlayController
import com.android.systemui.picked.bezelpop.BezelPopController
import com.android.systemui.picked.sidebar.GlassSidebarController
import com.android.systemui.picked.tether.TetherLteController
import com.android.systemui.qs.QsEventLogger
import com.android.systemui.qs.pipeline.shared.TileSpec
import com.android.systemui.qs.shared.model.TileCategory
import com.android.systemui.qs.tileimpl.QSTileImpl
import com.android.systemui.qs.tiles.AutoBrightnessTile
import com.android.systemui.qs.tiles.PowerShareTile
import com.android.systemui.qs.tiles.SleepModeTile
import com.android.systemui.qs.tiles.ClipboardHistoryTile
import com.android.systemui.qs.tiles.base.shared.model.QSTileConfig
import com.android.systemui.qs.tiles.base.shared.model.QSTileUIConfig
import com.android.systemui.res.R
import com.android.systemui.volume.StyledVolumePanelLooks
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.multibindings.ClassKey
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey

/**
 * Dagger bindings for features picked from Infinity X, AxionOS, uwuAOSP, Evolution X and
 * OneUisland that do not belong to an existing SystemUI module.
 */
@Module
interface PickedModule {

    /** [uwuAOSP] Inject AutoBrightnessTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(AutoBrightnessTile.TILE_SPEC)
    fun bindAutoBrightnessTile(autoBrightnessTile: AutoBrightnessTile): QSTileImpl<*>

    /** [Miku-Picked UI] Clipboard history tile */
    @Binds
    @IntoMap
    @StringKey(ClipboardHistoryTile.TILE_SPEC)
    fun bindClipboardHistoryTile(tile: ClipboardHistoryTile): QSTileImpl<*>

    /** [Evolution X] Inject SleepModeTile into tileMap in QSModule */
    @Binds
    @IntoMap
    @StringKey(SleepModeTile.TILE_SPEC)
    fun bindSleepModeTile(sleepModeTile: SleepModeTile): QSTileImpl<*>

    /** [Miku-Picked UI] Wireless PowerShare (reverse wireless charging) tile */
    @Binds
    @IntoMap
    @StringKey(PowerShareTile.TILE_SPEC)
    fun bindPowerShareTile(powerShareTile: PowerShareTile): QSTileImpl<*>

    /** [PenguinOS] Volume panel styles (Settings.Secure volume_panel_style) */
    @Binds fun bindVolumePanelLooks(looks: StyledVolumePanelLooks): VolumePanelLooks

    /** [OneUisland] Dynamic island */
    @Binds
    @IntoMap
    @ClassKey(OneUislandHost::class)
    fun bindOneUislandHost(host: OneUislandHost): CoreStartable

    /** [Miku-Picked UI] LTE only while tethering */
    @Binds
    @IntoMap
    @ClassKey(TetherLteController::class)
    fun bindTetherLteController(controller: TetherLteController): CoreStartable

    /** [Lunaris AOSP] Edge Aurora notification lighting */
    @Binds
    @IntoMap
    @ClassKey(EdgeAuroraController::class)
    fun bindEdgeAuroraController(controller: EdgeAuroraController): CoreStartable

    /** [Miku-Picked UI] Per-app refresh rate for battery */
    @Binds
    @IntoMap
    @ClassKey(PickedRefreshRateController::class)
    fun bindPickedRefreshRateController(controller: PickedRefreshRateController): CoreStartable

    /** [crDroid / Evolution X / Lunaris] FPS and CPU/GPU info overlay */
    @Binds
    @IntoMap
    @ClassKey(PerfOverlayController::class)
    fun bindPerfOverlayController(controller: PerfOverlayController): CoreStartable

    /** [Miku-Picked UI] Lockscreen charging animation */
    @Binds
    @IntoMap
    @ClassKey(ChargingAnimationController::class)
    fun bindChargingAnimationController(controller: ChargingAnimationController): CoreStartable

    /** [Miku-Picked UI] Glass Sidebar edge panel for freeform apps */
    @Binds
    @IntoMap
    @ClassKey(GlassSidebarController::class)
    fun bindGlassSidebarController(controller: GlassSidebarController): CoreStartable

    /** [Miku-Picked UI] Bezel Pop hardware button edge bulge overlay */
    @Binds
    @IntoMap
    @ClassKey(BezelPopController::class)
    fun bindBezelPopController(controller: BezelPopController): CoreStartable

    companion object {
        /** [Miku-Picked UI] Wireless PowerShare tile config */
        @Provides
        @IntoMap
        @StringKey(PowerShareTile.TILE_SPEC)
        fun providePowerShareTileConfig(uiEventLogger: QsEventLogger): QSTileConfig =
            QSTileConfig(
                tileSpec = TileSpec.create(PowerShareTile.TILE_SPEC),
                uiConfig =
                    QSTileUIConfig.Resource(
                        iconRes = R.drawable.ic_qs_powershare,
                        labelRes = R.string.quick_settings_powershare_label,
                    ),
                instanceId = uiEventLogger.getNewInstanceId(),
                category = TileCategory.UTILITIES,
            )

        /** [uwuAOSP] Auto brightness tile config */
        @Provides
        @IntoMap
        @StringKey(AutoBrightnessTile.TILE_SPEC)
        fun provideAutoBrightnessTileConfig(uiEventLogger: QsEventLogger): QSTileConfig =
            QSTileConfig(
                tileSpec = TileSpec.create(AutoBrightnessTile.TILE_SPEC),
                uiConfig =
                    QSTileUIConfig.Resource(
                        iconRes = R.drawable.ic_qs_autobrightness,
                        labelRes = R.string.quick_settings_autobrightness_label,
                    ),
                instanceId = uiEventLogger.getNewInstanceId(),
                category = TileCategory.DISPLAY,
            )

        /** [Miku-Picked UI] Clipboard history tile config */
        @Provides
        @IntoMap
        @StringKey(ClipboardHistoryTile.TILE_SPEC)
        fun provideClipboardHistoryTileConfig(uiEventLogger: QsEventLogger): QSTileConfig =
            QSTileConfig(
                tileSpec = TileSpec.create(ClipboardHistoryTile.TILE_SPEC),
                uiConfig =
                    QSTileUIConfig.Resource(
                        iconRes = R.drawable.ic_qs_clipboard_history,
                        labelRes = R.string.picked_clipboard_title,
                    ),
                instanceId = uiEventLogger.getNewInstanceId(),
                category = TileCategory.UTILITIES,
            )

        /** [Evolution X] Sleep Mode tile config */
        @Provides
        @IntoMap
        @StringKey(SleepModeTile.TILE_SPEC)
        fun provideSleepModeTileConfig(uiEventLogger: QsEventLogger): QSTileConfig =
            QSTileConfig(
                tileSpec = TileSpec.create(SleepModeTile.TILE_SPEC),
                uiConfig =
                    QSTileUIConfig.Resource(
                        iconRes = com.android.internal.R.drawable.ic_sleep,
                        labelRes = R.string.quick_settings_sleep_mode_label,
                    ),
                instanceId = uiEventLogger.getNewInstanceId(),
                category = TileCategory.UTILITIES,
            )
    }
}
