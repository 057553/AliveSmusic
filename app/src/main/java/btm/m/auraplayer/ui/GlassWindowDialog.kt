// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.auraplayer.ui

import android.os.Build
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.captionBarPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.anim.DecelerateEasing
import top.yukonga.miuix.kmp.basic.ButtonColors
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.glass.GlassDialogDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixPopupUtils.Companion.DialogLayout

/**
 * MIUIX dialog rendered in the current Compose tree.
 *
 * The moving surface and drawBackdrop share this content layer. An Android
 * Dialog would sample the backdrop from a different window and visibly lag.
 */
@Composable
fun WindowDialog(
    show: Boolean,
    modifier: Modifier = Modifier,
    title: String? = null,
    titleColor: Color = DialogDefaults.titleColor(),
    summary: String? = null,
    summaryColor: Color = DialogDefaults.summaryColor(),
    backgroundColor: Color = DialogDefaults.backgroundColor(),
    enableWindowDim: Boolean = true,
    onDismissRequest: (() -> Unit)? = null,
    onDismissFinished: (() -> Unit)? = null,
    outsideMargin: DpSize = DialogDefaults.outsideMargin,
    insideMargin: DpSize = DialogDefaults.insideMargin,
    defaultWindowInsetsPadding: Boolean = true,
    includeImePadding: Boolean = true,
    imeBottomSafetyFraction: Float = 0f,
    titleTextAlign: TextAlign = TextAlign.Center,
    summaryTextAlign: TextAlign = TextAlign.Center,
    content: @Composable () -> Unit,
) {
    val backdrop = LocalDialogBackdrop.current
    val activeBackdrop = if (Build.VERSION.SDK_INT >= 33) backdrop else null
    val windowSize = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val windowHeight = with(density) { windowSize.height.toDp() }
    val isLargeScreen = windowHeight >= 480.dp && with(density) { windowSize.width.toDp() } >= 840.dp
    val animationProgress = remember { Animatable(0f, visibilityThreshold = 0.0001f) }
    val dimProgress = remember { Animatable(0f) }
    val internalVisible = remember { mutableStateOf(false) }
    val currentOnDismissFinished by rememberUpdatedState(onDismissFinished)
    val imeInsets = WindowInsets.ime

    LaunchedEffect(show) {
        if (show) {
            internalVisible.value = true
            if (enableWindowDim) {
                launch { dimProgress.animateTo(1f, tween(340, easing = DecelerateEasing(1.5f))) }
            }
            animationProgress.animateTo(
                1f,
                if (isLargeScreen) {
                    spring(dampingRatio = 0.9f, stiffness = 438.6f, visibilityThreshold = 0.0001f)
                } else {
                    spring(dampingRatio = 0.88f, stiffness = 450f, visibilityThreshold = 0.0001f)
                },
            )
        } else {
            if (!internalVisible.value) return@LaunchedEffect
            if (imeInsets.getBottom(density) > 0) keyboardController?.hide()
            if (enableWindowDim) {
                launch { dimProgress.animateTo(0f, tween(340, easing = DecelerateEasing(1.5f))) }
            }
            animationProgress.animateTo(0f, tween(340, easing = DecelerateEasing(1.5f)))
            dimProgress.snapTo(0f)
            internalVisible.value = false
            currentOnDismissFinished?.invoke()
        }
    }

    if (!show && !internalVisible.value) return

    val coroutineScope = rememberCoroutineScope()
    val dimAlpha = remember { Animatable(1f) }
    val dialogHeightPx = remember { mutableIntStateOf(0) }
    val backProgress = remember { Animatable(0f) }
    val dialogOffsetPx = with(density) { 6.dp.toPx() }
    val navigationBottomInsetPx = with(density) {
        WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding().toPx()
    }
    val currentOnDismissRequest by rememberUpdatedState(onDismissRequest)
    val requestDismiss: () -> Unit = remember {
        { currentOnDismissRequest?.invoke() }
    }
    val resetGesture: suspend () -> Unit = remember {
        {
            backProgress.animateTo(0f, tween(150))
            dimAlpha.animateTo(1f, tween(150))
        }
    }

    DialogLayout(
        visible = internalVisible,
        enableWindowDim = false,
        enterTransition = EnterTransition.None,
        exitTransition = ExitTransition.None,
        enableAutoLargeScreen = false,
    ) {
        val navigationEventState = rememberNavigationEventState(currentInfo = NavigationEventInfo.None)
        NavigationBackHandler(
            state = navigationEventState,
            isBackEnabled = show,
            onBackCancelled = { coroutineScope.launch { resetGesture() } },
            onBackCompleted = requestDismiss,
        )
        LaunchedEffect(Unit) {
            snapshotFlow { navigationEventState.transitionState }.collect { transitionState ->
                if (
                    transitionState is NavigationEventTransitionState.InProgress &&
                    transitionState.direction == NavigationEventTransitionState.TRANSITIONING_BACK
                ) {
                    val progress = transitionState.latestEvent.progress
                    backProgress.snapTo(progress)
                    dimAlpha.snapTo(1f - progress)
                }
            }
        }

        if (enableWindowDim) {
            val baseColor = MiuixTheme.colorScheme.windowDimming
            Box(
                Modifier
                    .fillMaxSize()
                    .drawBehind {
                        drawRect(baseColor.copy(alpha = baseColor.alpha * 0.28f * dimAlpha.value * dimProgress.value))
                    },
            )
        }

        val topInset = maxOf(
            WindowInsets.statusBars.asPaddingValues().calculateTopPadding(),
            WindowInsets.captionBar.asPaddingValues().calculateTopPadding(),
            WindowInsets.displayCutout.asPaddingValues().calculateTopPadding(),
        )
        val uiStyle = LocalAppUiStyle.current
        val materialUi = uiStyle == AppUiStyle.MATERIAL
        val oneUi = uiStyle == AppUiStyle.ONE
        val expressiveScheme = if (materialUi) rememberActiveExpressiveScheme() else null
        val onePalette = if (oneUi) rememberActiveOneUiPalette() else null
        val dialogShape = RoundedCornerShape(
            when {
                oneUi -> 26.dp
                materialUi -> 28.dp
                else -> 40.dp
            }
        )
        val contentAlignment = if (isLargeScreen || materialUi) Alignment.Center else Alignment.BottomCenter
        val imeBottomSafetyOffsetPx = if (imeInsets.getBottom(density) > 0) {
            windowSize.height * imeBottomSafetyFraction.coerceIn(0f, 1f)
        } else {
            0f
        }
        val contentModifier = modifier
            .widthIn(max = DialogDefaults.MaxWidth)
            .heightIn(
                max = if (isLargeScreen || materialUi) windowHeight * (2f / 3f)
                else androidx.compose.ui.unit.Dp.Unspecified,
            )
            .onGloballyPositioned { dialogHeightPx.intValue = it.size.height }
            .graphicsLayer {
                val progress = animationProgress.value
                if (isLargeScreen || materialUi) {
                    val scale = (if (materialUi) 0.90f else 0.8f) + (if (materialUi) 0.10f else 0.2f) * progress
                    scaleX = scale
                    scaleY = scale
                    alpha = progress
                    val backScale = 1f - backProgress.value * 0.2f
                    scaleX *= backScale
                    scaleY *= backScale
                    translationY = dialogOffsetPx
                } else {
                    val maxOffset = if (dialogHeightPx.intValue > 0) {
                        dialogHeightPx.intValue.toFloat() + with(density) {
                            navigationBottomInsetPx + outsideMargin.height.toPx()
                        }
                    } else {
                        windowSize.height.toFloat()
                    }
                    translationY = (1f - progress) * windowSize.height +
                        backProgress.value * maxOffset + dialogOffsetPx + imeBottomSafetyOffsetPx
                }
            }
            .pointerInput(Unit) { detectTapGestures { /* Consume taps inside the dialog. */ } }
            .then(
                Modifier.aliveAwareGlassSurface(activeBackdrop, dialogShape, backgroundColor)
                    ?: if (usesHyperGlass()) {
                        Modifier.hyperGlassSurface(
                            activeBackdrop, dialogShape,
                            material = GlassDialogDefaults.material(),
                            stroke = GlassDialogDefaults.stroke(),
                            fill = GlassDialogDefaults.containerColor(),
                        )
                    } else if (usesSoftGlass()) {
                        Modifier.softGlassSurface(activeBackdrop, dialogShape, fill = backgroundColor, thick = true)
                    } else if (usesSolidGlass()) {
                        Modifier
                            .shadow(16.dp, dialogShape, clip = false)
                            .clip(dialogShape)
                            .background(MiuixTheme.colorScheme.surfaceContainer, dialogShape)
                    } else if (materialUi && expressiveScheme != null) {
                        Modifier
                            .shadow(16.dp, dialogShape, clip = false)
                            .clip(dialogShape)
                            .background(expressiveScheme.surfaceContainerHigh, dialogShape)
                    } else if (oneUi && onePalette != null) {
                        Modifier
                            .shadow(14.dp, dialogShape, clip = false)
                            .clip(dialogShape)
                            .background(Color(onePalette.card), dialogShape)
                    } else {
                        val advancedMaterial = LocalAdvancedMaterialEnabled.current
                        val mochi = activeBackdrop != null && usesMochiGlass()
                        Modifier
                            .clip(dialogShape)
                            .then(
                                if (advancedMaterial && activeBackdrop != null) {
                                    Modifier.drawLiquidGlassBackdrop(
                                        backdrop = activeBackdrop,
                                        shape = { dialogShape },
                                        effects = {
                                            vibrancy()
                                            blur(8.dp.toPx())
                                            lens(16.dp.toPx(), 16.dp.toPx(), chromaticAberration = true)
                                        },
                                        highlight = {
                                            Highlight.Default.copy(alpha = .70f)
                                        },
                                        thick = true,
                                    )
                                } else Modifier
                            )
                            .background(
                                color = backgroundColor.copy(alpha = when {
                                    mochi -> .30f
                                    advancedMaterial -> .87f
                                    else -> 1f
                                }),
                                shape = dialogShape,
                            )
                    }
            )
            .padding(horizontal = insideMargin.width, vertical = insideMargin.height)

        Box(
            Modifier
                .then(
                    if (defaultWindowInsetsPadding) {
                        Modifier
                            .then(if (includeImePadding) Modifier.imePadding() else Modifier)
                            .navigationBarsPadding()
                            .captionBarPadding()
                    } else Modifier
                )
                .fillMaxSize()
                .pointerInput(Unit) { detectTapGestures(onTap = { requestDismiss() }) }
                .semantics {
                    onClick {
                        requestDismiss()
                        true
                    }
                }
                .padding(horizontal = outsideMargin.width)
                .padding(top = topInset, bottom = outsideMargin.height),
        ) {
            Column(modifier = contentModifier.align(contentAlignment)) {
                title?.let {
                    Text(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        text = it,
                        fontSize = MiuixTheme.textStyles.title4.fontSize,
                        fontWeight = FontWeight.Medium,
                        textAlign = titleTextAlign,
                        color = titleColor,
                    )
                }
                summary?.let {
                    Text(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        text = it,
                        fontSize = MiuixTheme.textStyles.body1.fontSize,
                        textAlign = summaryTextAlign,
                        color = summaryColor,
                    )
                }
                CompositionLocalProvider(LocalDismissState provides requestDismiss) { content() }
            }
        }
    }
}

@Composable
fun GlassDialogButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    when (LocalAppUiStyle.current) {
        AppUiStyle.MATERIAL -> {
            val isPrimary = colors == ButtonDefaults.buttonColorsPrimary()
            MaterialExpressiveButton(
                onClick = onClick,
                modifier = modifier,
                enabled = enabled,
                primary = isPrimary,
                colors = if (isPrimary || colors == ButtonDefaults.buttonColors()) null else colors,
                content = content,
            )
            return
        }
        AppUiStyle.ONE -> {
            val isPrimary = colors == ButtonDefaults.buttonColorsPrimary()
            OneUiButton(
                onClick = onClick,
                modifier = modifier,
                enabled = enabled,
                primary = isPrimary,
                colors = if (isPrimary || colors == ButtonDefaults.buttonColors()) null else colors,
                content = content,
            )
            return
        }
        AppUiStyle.HYPER -> Unit
    }
    top.yukonga.miuix.kmp.basic.Button(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        cornerRadius = 999.dp,
        colors = colors,
        content = content,
    )
}
