/*
 * Copyright (C) 2024 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.volume.dialog.ui.binder

import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.os.UserHandle
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityEvent
import androidx.compose.ui.util.lerp
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.doOnLayout
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.android.app.tracing.coroutines.launchInTraced
import com.android.app.tracing.coroutines.launchTraced
import com.android.systemui.Flags
import com.android.systemui.common.ui.view.onApplyWindowInsets
import com.android.systemui.common.ui.view.updateMargin
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.res.R
import com.android.systemui.util.kotlin.awaitCancellationThenDispose
import com.android.systemui.util.view.listenToComputeInternalInsets
import com.android.systemui.volume.dialog.captions.ui.viewmodel.VolumeDialogCaptionsButtonViewModel
import com.android.systemui.volume.dialog.dagger.scope.VolumeDialog
import com.android.systemui.volume.dialog.dagger.scope.VolumeDialogScope
import com.android.systemui.volume.dialog.domain.interactor.VolumeDialogExpansionInteractor
import com.android.systemui.volume.dialog.shared.model.VolumeDialogVisibilityModel
import com.android.systemui.volume.dialog.ui.utils.JankListenerFactory
import com.android.systemui.volume.dialog.ui.utils.suspendAnimate
import com.android.systemui.volume.dialog.ui.viewmodel.VolumeDialogViewModel
import com.android.systemui.volume.dialog.utils.VolumeTracer
import javax.inject.Inject
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.scan

private const val SPRING_STIFFNESS = 700f
private const val SPRING_DAMPING_RATIO = 0.9f

private const val FRACTION_HIDE = 0f
private const val FRACTION_SHOW = 1f
private const val ANIMATION_MINIMUM_VISIBLE_CHANGE = 0.01f

/** Binds the root view of the Volume Dialog. */
@OptIn(ExperimentalCoroutinesApi::class)
@VolumeDialogScope
class VolumeDialogViewBinder
@Inject
constructor(
    @Application context: Context,
    private val viewModel: VolumeDialogViewModel,
    private val captionsButtonViewModel: VolumeDialogCaptionsButtonViewModel,
    private val jankListenerFactory: JankListenerFactory,
    private val tracer: VolumeTracer,
    private val expansionInteractor: VolumeDialogExpansionInteractor,
    @VolumeDialog private val viewBinders: List<@JvmSuppressWildcards ViewBinder>,
) {

    // [PenguinOS] One UI / MyUI: the dialog is a floating card (VolumeDialog's cardLayout).
    private val isCard: Boolean
        get() = expansionInteractor.look?.cardLayout != null

    private val halfOpenedOffsetPx: Float =
        context.resources.getDimensionPixelSize(R.dimen.volume_dialog_half_opened_offset).toFloat()
    private val mainSliderVerticalMargin: Int by lazy {
        context.resources.getDimensionPixelSize(R.dimen.volume_dialog_slider_vertical_margin)
    }

    private val mainSliderWithCaptionsToggleVerticalMargin: Int by lazy {
        context.resources.getDimensionPixelSize(
            R.dimen.volume_dialog_slider_vertical_margin_with_captions_toggle
        )
    }

    fun CoroutineScope.bind(dialog: Dialog, isVolumeDialogVertical: Boolean = true) {
        // Root view of the Volume Dialog.
        val root: ViewGroup = dialog.requireViewById(R.id.volume_dialog)
        val mainSliderContainer: View? = root.findViewById(R.id.volume_dialog_main_slider_container)
        // Miku-Picked UI: Glass Layer volume dialog, for the stock look only (PenguinOS' styles
        // bring their own glass).
        if (expansionInteractor.look == null) {
            com.android.systemui.picked.glasslayer.GlassLayerUi.volume(root)
        }
        if (isCard) {
            // Expanded, the card moves to the middle of the screen, like One UI's.
            // Collapsed in portrait, align it right next to the physical volume buttons.
            launchTraced("VDVB#cardGravity") {
                expansionInteractor.isExpanded.collect { isExpanded ->
                    val window = dialog.window ?: return@collect
                    val isPortrait =
                        root.resources.configuration.orientation ==
                            Configuration.ORIENTATION_PORTRAIT
                    if (isExpanded) {
                        window.setGravity(Gravity.CENTER)
                        window.attributes = window.attributes.apply { y = 0 }
                    } else if (isPortrait) {
                        val screenH = root.resources.displayMetrics.heightPixels
                        val cardH =
                            root.height.takeIf { it > 0 }
                                ?: (248f * root.resources.displayMetrics.density).toInt()
                        val targetY =
                            (screenH * volumeButtonMidFraction(root.context) - cardH / 2f)
                                .toInt()
                                .coerceAtLeast(0)
                        window.setGravity(Gravity.END or Gravity.TOP)
                        window.attributes = window.attributes.apply { y = targetY }
                    } else {
                        window.setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
                        window.attributes = window.attributes.apply { y = 0 }
                    }
                }
            }
        }
        root.accessibilityDelegate = Accessibility(viewModel)
        root.setOnHoverListener { _, event ->
            viewModel.onHover(
                event.actionMasked == MotionEvent.ACTION_HOVER_ENTER ||
                    event.actionMasked == MotionEvent.ACTION_HOVER_MOVE
            )
            true
        }
        animateVisibility(root, dialog, viewModel.dialogVisibilityModel)

        viewModel.dialogTitle
            .filter { it.isNotEmpty() }
            .onEach { dialog.window?.setTitle(it) }
            .launchInTraced("VDVB#dialogTitle", this)
        viewModel.isHalfOpened
            .scan<Boolean, Boolean?>(null) { acc, isHalfOpened ->
                // don't animate the initial state
                root.applyVerticalOffset(
                    offsetPx = if (isHalfOpened) halfOpenedOffsetPx else 0f,
                    shouldAnimate = acc != null,
                )
                isHalfOpened
            }
            .launchInTraced("VDVB#isHalfOpened", this)

        launchTraced("VDVB#viewTreeObserver") {
            root.viewTreeObserver.listenToComputeInternalInsets {
                viewModel.fillTouchableBounds(this)
            }
        }

        launchTraced("VDVB#insets") {
            root
                .onApplyWindowInsets { view, newInsets ->
                    val insetsValues =
                        newInsets.getInsets(
                            WindowInsets.Type.displayCutout() or
                                WindowInsets.Type.navigationBars() or
                                WindowInsets.Type.statusBars()
                        )
                    if (isCard) {
                        // A floating card: the system bars don't reach it.
                        return@onApplyWindowInsets WindowInsets.CONSUMED
                    }
                    view.updatePadding(
                        left = insetsValues.left,
                        top = insetsValues.top,
                        right = insetsValues.right,
                        bottom = insetsValues.bottom,
                    )
                    if (isVolumeDialogVertical) {
                        mainSliderContainer?.let { alignSliderToVolumeButtons(view, it) }
                    } else {
                        mainSliderContainer?.updateMargin(
                            left = getSliderVerticalMargin() - view.paddingLeft,
                            right = getSliderVerticalMargin() - view.paddingRight,
                        )
                    }
                    WindowInsets.CONSUMED
                }
                .awaitCancellationThenDispose()
        }

        for (viewBinder in viewBinders) {
            with(viewBinder) { bind(root) }
        }

        if (isVolumeDialogVertical && !isCard && mainSliderContainer != null) {
            alignSliderToVolumeButtons(root, mainSliderContainer)
            root.doOnLayout { alignSliderToVolumeButtons(root, mainSliderContainer) }
        }
    }

    private fun CoroutineScope.animateVisibility(
        view: View,
        dialog: Dialog,
        visibilityModel: Flow<VolumeDialogVisibilityModel>,
    ) {
        view.applyAnimationProgress(FRACTION_HIDE)
        val animationValueHolder = FloatValueHolder(FRACTION_HIDE)
        val animation: SpringAnimation =
            SpringAnimation(animationValueHolder)
                .setSpring(
                    SpringForce()
                        .setStiffness(SPRING_STIFFNESS)
                        .setDampingRatio(SPRING_DAMPING_RATIO)
                )
                .setMinimumVisibleChange(ANIMATION_MINIMUM_VISIBLE_CHANGE)
                .addUpdateListener { _, value, _ -> view.applyAnimationProgress(value) }
        var junkListener: DynamicAnimation.OnAnimationUpdateListener? = null

        visibilityModel
            .conflate()
            .onEach {
                when (it) {
                    is VolumeDialogVisibilityModel.Visible -> {
                        tracer.traceVisibilityEnd(it)
                        junkListener?.let(animation::removeUpdateListener)
                        junkListener =
                            jankListenerFactory.show(view).also(animation::addUpdateListener)
                        animation.suspendAnimate(FRACTION_SHOW)
                    }

                    is VolumeDialogVisibilityModel.Dismissed -> {
                        tracer.traceVisibilityEnd(it)
                        junkListener?.let(animation::removeUpdateListener)
                        junkListener =
                            jankListenerFactory.dismiss(view).also(animation::addUpdateListener)
                        animation.suspendAnimate(FRACTION_HIDE)
                        dialog.dismiss()
                    }

                    is VolumeDialogVisibilityModel.Invisible -> {
                        // do nothing
                    }
                }
            }
            .launchInTraced("VDVB#visibilityModel", this)
    }

    /**
     * @param fraction in range [0, 1]. 0 corresponds to the dialog being hidden and 1 - visible.
     */
    private fun View.applyAnimationProgress(fraction: Float) {
        if (isCard) {
            // A card fades in place instead of sliding in from the edge.
            alpha = fraction
            return
        }
        alpha = ceil(fraction)
        translationX = lerp(width, 0, fraction).toFloat()
    }

    private suspend fun View.applyVerticalOffset(offsetPx: Float, shouldAnimate: Boolean) {
        if (!shouldAnimate) {
            translationY = offsetPx
            return
        }
        animate().setDuration(150).translationY(offsetPx).suspendAnimate()
    }

    private fun getSliderVerticalMargin(): Int =
        if (Flags.captionsToggleInVolumeDialogV1() && captionsButtonViewModel.isVisible.value) {
            mainSliderWithCaptionsToggleVerticalMargin
        } else {
            mainSliderVerticalMargin
        }

    /**
     * Miku-Picked UI: aligns the vertical volume slider right next to the physical volume buttons
     * (using Bezel Pop's volume-up / volume-down coordinates) so the bezel bulge animation flows
     * seamlessly into the slider edge.
     */
    private fun alignSliderToVolumeButtons(root: View, mainSliderContainer: View) {
        val isPortrait =
            root.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val baseMargin = getSliderVerticalMargin()
        val bottomMargin = (baseMargin - root.paddingBottom).coerceAtLeast(0)
        if (!isPortrait) {
            val topMargin = (baseMargin - root.paddingTop).coerceAtLeast(0)
            mainSliderContainer.updateMargin(top = topMargin, bottom = bottomMargin)
            (mainSliderContainer.layoutParams as? ConstraintLayout.LayoutParams)?.let { lp ->
                if (lp.verticalBias != 0.5f) {
                    mainSliderContainer.updateLayoutParams<ConstraintLayout.LayoutParams> {
                        verticalBias = 0.5f
                    }
                }
            }
            return
        }

        val density = root.resources.displayMetrics.density
        val screenH = root.height.takeIf { it > 0 } ?: root.resources.displayMetrics.heightPixels
        val sliderH =
            mainSliderContainer.height.takeIf { it > 0 }
                ?: mainSliderContainer.layoutParams.height.takeIf { it > 0 }
                ?: root.resources.getDimensionPixelSize(R.dimen.volume_dialog_slider_height)
        val targetCenterY = screenH * volumeButtonMidFraction(root.context)
        val minTopClearance = root.paddingTop + (68f * density).toInt()
        val desiredTop = (targetCenterY - sliderH / 2f).toInt()
        val topClearance = minOf(baseMargin, maxOf(minTopClearance, desiredTop))
        val topMargin = (topClearance - root.paddingTop).coerceAtLeast(0)
        val effTop = root.paddingTop + topMargin
        val effBottom = root.paddingBottom + bottomMargin
        val span = (screenH - effTop - effBottom - sliderH).coerceAtLeast(1)
        val bias = ((targetCenterY - effTop - sliderH / 2f) / span).coerceIn(0f, 1f)
        val edgeMargin = (10f * density).toInt()

        mainSliderContainer.updateLayoutParams<ConstraintLayout.LayoutParams> {
            this.topMargin = topMargin
            this.bottomMargin = bottomMargin
            this.marginEnd = edgeMargin
            this.verticalBias = bias
        }
    }

    private fun volumeButtonMidFraction(context: Context): Float {
        val cr = context.contentResolver
        val up =
            Settings.Secure.getIntForUser(
                cr,
                "picked_bezel_pop_up_pos",
                230,
                UserHandle.USER_CURRENT,
            )
        val down =
            Settings.Secure.getIntForUser(
                cr,
                "picked_bezel_pop_down_pos",
                330,
                UserHandle.USER_CURRENT,
            )
        return ((up + down) / 2000f).coerceIn(0.08f, 0.92f)
    }

    private class Accessibility(private val viewModel: VolumeDialogViewModel) :
        View.AccessibilityDelegate() {

        override fun dispatchPopulateAccessibilityEvent(
            host: View,
            event: AccessibilityEvent,
        ): Boolean {
            // Activities populate their title here. Follow that example.
            val title = viewModel.dialogTitle.value
            if (title.isNotEmpty()) {
                event.text.add(title)
            }
            return true
        }

        override fun onRequestSendAccessibilityEvent(
            host: ViewGroup,
            child: View,
            event: AccessibilityEvent,
        ): Boolean {
            viewModel.resetDialogTimeout()
            return super.onRequestSendAccessibilityEvent(host, child, event)
        }
    }
}
