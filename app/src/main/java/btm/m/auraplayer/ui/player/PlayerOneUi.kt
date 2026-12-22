// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import btm.m.auraplayer.ui.AuraMoreHorizontalIcon
import android.media.AudioManager
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.R
import btm.m.auraplayer.ui.LocalStaticAod
import btm.m.auraplayer.ui.pressBloom
import btm.m.auraplayer.ui.tr
import dev.pascal.oneuikit.MonetTones
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private fun <T> onePlayerSpring() = spring<T>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = Spring.StiffnessMediumLow,
)

@Immutable
internal data class PlayerOneUiColors(
    val dark: Boolean,
    val background: Color,
    val card: Color,
    val cardAlt: Color,
    val text: Color,
    val subText: Color,
    val divider: Color,
    val accent: Color,
    val accentDeep: Color,
    val onAccent: Color,
    val chip: Color,
    val onChip: Color,
    val track: Color,
)

@Composable
internal fun rememberPlayerOneUiColors(
    seed: Int,
    isDark: Boolean,
    useOklab: Boolean = false,
    paletteIndex: Int = 0,
): PlayerOneUiColors {
    val target = remember(seed, isDark, useOklab, paletteIndex) {
        if (useOklab) {
            val scheme = btm.m.auraplayer.ui.OklabThemeEngine.generateScheme(seed, isDark, paletteIndex)
            PlayerOneUiColors(
                dark = scheme.dark,
                background = scheme.oneUiBackground,
                card = scheme.oneUiCard,
                cardAlt = scheme.oneUiCardAlt,
                text = scheme.oneUiText,
                subText = scheme.oneUiSubText,
                divider = scheme.oneUiDivider,
                accent = scheme.oneUiAccent,
                accentDeep = scheme.oneUiAccentDeep,
                onAccent = scheme.oneUiOnAccent,
                chip = scheme.oneUiChip,
                onChip = scheme.oneUiOnChip,
                track = scheme.oneUiTrack,
            )
        } else {
            val monet = MonetTones.fromSeed(seed, isDark)
            PlayerOneUiColors(
                dark = isDark,
                background = Color(monet.background),
                card = Color(monet.card),
                cardAlt = Color(monet.cardAlt),
                text = Color(monet.text),
                subText = Color(monet.subText),
                divider = Color(monet.divider),
                accent = Color(monet.accent),
                accentDeep = Color(monet.accentDeep),
                onAccent = Color(monet.onAccent),
                chip = Color(monet.chip),
                onChip = Color(monet.onChip),
                track = Color(monet.track),
            )
        }
    }
    val aodStatic = LocalStaticAod.current
    val animSpec: androidx.compose.animation.core.FiniteAnimationSpec<Color> =
        if (aodStatic) snap() else tween(700, easing = FastOutSlowInEasing)
    return PlayerOneUiColors(
        dark = target.dark,
        background = animateColorAsState(target.background, animSpec, label = "oneBg").value,
        card = animateColorAsState(target.card, animSpec, label = "oneCard").value,
        cardAlt = animateColorAsState(target.cardAlt, animSpec, label = "oneCardAlt").value,
        text = animateColorAsState(target.text, animSpec, label = "oneText").value,
        subText = animateColorAsState(target.subText, animSpec, label = "oneSubText").value,
        divider = animateColorAsState(target.divider, animSpec, label = "oneDivider").value,
        accent = animateColorAsState(target.accent, animSpec, label = "oneAccent").value,
        accentDeep = animateColorAsState(target.accentDeep, animSpec, label = "oneAccentDeep").value,
        onAccent = animateColorAsState(target.onAccent, animSpec, label = "oneOnAccent").value,
        chip = animateColorAsState(target.chip, animSpec, label = "oneChip").value,
        onChip = animateColorAsState(target.onChip, animSpec, label = "oneOnChip").value,
        track = animateColorAsState(target.track, animSpec, label = "oneTrack").value,
    )
}

@Composable
internal fun OneUiPlayerProgressSlider(
    value: Float,
    label: String,
    colors: PlayerOneUiColors,
    modifier: Modifier = Modifier,
    onChange: (Float) -> Unit,
    onFinished: () -> Unit,
    onCancelled: () -> Unit = onFinished,
    enabled: Boolean = true,
    buffered: Float = 0f,
) {
    val valueState by rememberUpdatedState(value.coerceIn(0f, 1f))
    val haptics = LocalHapticFeedback.current
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }

    val aodStatic = LocalStaticAod.current
    val trackThickness by animateDpAsState(
        targetValue = if (dragging) 11.dp else 9.dp,
        animationSpec = if (aodStatic) snap() else onePlayerSpring(),
        label = "oneSliderTrack",
    )
    val thumbOuterRadius by animateDpAsState(
        targetValue = if (dragging) 10.dp else 8.5.dp,
        animationSpec = if (aodStatic) snap() else onePlayerSpring(),
        label = "oneSliderThumb",
    )

    val displayed = if (dragging) dragFraction else valueState

    Canvas(
        modifier = modifier.playerScrubGesture(
            enabled = enabled,
            displayedValue = displayed,
            label = label,
            onDragStateChange = { isDown ->
                if (isDown && !dragging) {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                dragging = isDown
            },
            onChange = { next ->
                dragFraction = next
                onChange(next)
            },
            onFinished = onFinished,
            onCancelled = onCancelled,
        ),
    ) {
        val trackPx = trackThickness.toPx().coerceAtMost(size.height * 0.7f)
        val radiusPx = thumbOuterRadius.toPx().coerceAtMost(size.height / 2f)
        val strokePx = 3.dp.toPx()
        val cy = size.height / 2f
        val minX = radiusPx
        val maxX = (size.width - radiusPx).coerceAtLeast(minX)
        val thumbX = minX + (maxX - minX) * displayed

        drawRoundRect(
            color = colors.track,
            topLeft = Offset(0f, cy - trackPx / 2f),
            size = Size(size.width, trackPx),
            cornerRadius = CornerRadius(trackPx / 2f, trackPx / 2f),
        )
        // 缓冲段：轨道之上、播放填充之下的一层淡强调色。
        val bufferedX = (minX + (maxX - minX) * buffered.coerceIn(0f, 1f)).coerceAtLeast(thumbX)
        if (bufferedX > thumbX + 1f) {
            drawRoundRect(
                color = colors.accentDeep.copy(alpha = 0.34f),
                topLeft = Offset(0f, cy - trackPx / 2f),
                size = Size(bufferedX, trackPx),
                cornerRadius = CornerRadius(trackPx / 2f, trackPx / 2f),
            )
        }
        if (thumbX > 1f) {
            drawRoundRect(
                color = colors.accentDeep,
                topLeft = Offset(0f, cy - trackPx / 2f),
                size = Size(thumbX.coerceAtLeast(trackPx), trackPx),
                cornerRadius = CornerRadius(trackPx / 2f, trackPx / 2f),
            )
        }
        drawCircle(
            color = colors.accentDeep,
            radius = radiusPx,
            center = Offset(thumbX, cy),
        )
        drawCircle(
            color = colors.background,
            radius = (radiusPx - strokePx).coerceAtLeast(2.dp.toPx()),
            center = Offset(thumbX, cy),
        )
    }
}

@Composable
internal fun OneUiPlayerPlayPauseButton(
    playing: Boolean,
    label: String,
    colors: PlayerOneUiColors,
    touchSize: Dp,
    iconSize: Dp,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val aodStatic = LocalStaticAod.current
    val pressed by interactionSource.collectIsPressedAsState()
    val corner by animateDpAsState(
        targetValue = if (pressed && !aodStatic) 18.dp else if (playing) touchSize / 2f else 24.dp,
        animationSpec = if (aodStatic) snap() else onePlayerSpring(),
        label = "onePlayCorner",
    )
    Box(
        modifier = Modifier
            .size(touchSize)
            
            .playerHyperPress(interactionSource, colors.accent)
            .clip(RoundedCornerShape(corner))
            .background(colors.accentDeep)
            .clickable(interactionSource = interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(if (playing) R.drawable.ic_player_pause else R.drawable.ic_player_play),
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            colorFilter = ColorFilter.tint(colors.onAccent),
        )
    }
}

@Composable
internal fun OneUiPlayerTransportButton(
    icon: Int,
    label: String,
    colors: PlayerOneUiColors,
    touchSize: Dp,
    iconSize: Dp,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    Box(
        modifier = Modifier
            .size(touchSize)
            
            .playerHyperPress(interactionSource, colors.accent)
            .clip(CircleShape)
            .background(colors.cardAlt)
            .border(0.75.dp, colors.divider, CircleShape)
            .clickable(interactionSource = interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            colorFilter = ColorFilter.tint(colors.text),
        )
    }
}

@Composable
internal fun OneUiPlayerBottomButton(
    icon: Int,
    label: String,
    selected: Boolean,
    colors: PlayerOneUiColors,
    touchSize: Dp,
    iconSize: Dp,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val bg = if (selected) colors.chip else colors.cardAlt
    val fg = if (selected) colors.onChip else colors.subText

    Box(
        modifier = Modifier
            .size(touchSize)
            
            .playerHyperPress(interactionSource, colors.accent)
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .clickable(interactionSource = interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            colorFilter = ColorFilter.tint(fg),
        )
    }
}

@Composable
internal fun OneUiPlayerMoreButton(
    label: String,
    colors: PlayerOneUiColors,
    buttonSize: Dp,
    iconSize: Dp,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val aodStatic = LocalStaticAod.current
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && !aodStatic) 0.90f else 1f,
        animationSpec = if (aodStatic) snap() else onePlayerSpring(),
        label = "oneMoreScale",
    )

    Box(
        modifier = Modifier
            .size(buttonSize)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(CircleShape)
            .background(colors.cardAlt)
            .border(0.75.dp, colors.divider, CircleShape)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            imageVector = AuraMoreHorizontalIcon,
            contentDescription = label,
            modifier = Modifier.size(iconSize),
            colorFilter = ColorFilter.tint(colors.text),
        )
    }
}

@Composable
internal fun OneUiPlayerVolumeSlider(
    colors: PlayerOneUiColors,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val effects = remember(context) { (context.applicationContext as btm.m.auraplayer.AuraApplication).effects }
    val usbStatus by effects.usbStatus.collectAsState()
    val effectsState by effects.state.collectAsState()
    val usbActive = usbStatus is btm.m.auraplayer.audio.usb.UsbExclusiveStatus.Active
    val volumeController = rememberMediaVolumeController()
    var dragValue by remember { mutableFloatStateOf(volumeController.systemFraction) }
    var dragging by remember { mutableStateOf(false) }
    val displayedValue = when {
        usbActive -> if (dragging) dragValue else effectsState.usbVolume
        dragging -> dragValue
        else -> volumeController.systemFraction
    }
    val sliderEnabled = usbActive || !volumeController.isVolumeFixed
    val volumeDownInteraction = remember { MutableInteractionSource() }
    val volumeUpInteraction = remember { MutableInteractionSource() }
    val volumeButtonShape = RoundedCornerShape(10.dp)
    val aodStatic = LocalStaticAod.current

    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(30.dp)
                .pressBloom(volumeDownInteraction, volumeButtonShape, colors.accent, .30f, 1.12f)
                .clip(volumeButtonShape)
                .background(colors.cardAlt)
                .clickable(
                    interactionSource = volumeDownInteraction,
                    indication = null,
                    enabled = sliderEnabled,
                    role = Role.Button,
                ) {
                    dragValue = if (usbActive) effects.stepUsbVolume(increase = false, showHud = false)
                    else volumeController.step(increase = false)
                },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_player_volume_muted),
                contentDescription = tr("volume_down", "减小音量"),
                modifier = Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(colors.subText),
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f).fillMaxHeight()) {
            OneUiPlayerProgressSlider(
                value = displayedValue,
                label = tr("media_volume", "媒体音量"),
                colors = colors,
                modifier = Modifier.fillMaxSize(),
                onChange = { next ->
                    dragging = true
                    dragValue = next
                    if (usbActive) {
                        effects.setUsbVolume(next, showHud = false)
                    } else {
                        volumeController.set(next)
                    }
                },
                onFinished = {
                    dragging = false
                    if (!usbActive) volumeController.refresh()
                },
                enabled = sliderEnabled,
            )
            HyperGlowDragOverlay(
                fraction = displayedValue,
                active = dragging && sliderEnabled && !aodStatic,
                accentColor = colors.accent,
                isLightSurface = !colors.dark,
                modifier = Modifier.matchParentSize(),
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier
                .size(30.dp)
                .pressBloom(volumeUpInteraction, volumeButtonShape, colors.accent, .30f, 1.12f)
                .clip(volumeButtonShape)
                .background(colors.cardAlt)
                .clickable(
                    interactionSource = volumeUpInteraction,
                    indication = null,
                    enabled = sliderEnabled,
                    role = Role.Button,
                ) {
                    dragValue = if (usbActive) effects.stepUsbVolume(increase = true, showHud = false)
                    else volumeController.step(increase = true)
                },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_player_volume_full),
                contentDescription = tr("volume_up", "增大音量"),
                modifier = Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(colors.accentDeep),
            )
        }
    }
}
