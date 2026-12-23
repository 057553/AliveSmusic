// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import android.graphics.BlurMaskFilter
import android.graphics.LinearGradient
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.audio.OutputWaveform
import btm.m.auraplayer.playback.GlowProgressStyle
import com.materialkolor.palettes.CorePalettes
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/** Derives a rich saturated accent color from artwork Monet palette for glow progress bars. */
internal fun vibrantCoverGlowColor(palette: CorePalettes, isLightSurface: Boolean = false): Color {
    val raw = Color(palette.primary.tone(if (isLightSurface) 46 else 62))
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(raw.toArgb(), hsv)
    hsv[1] = hsv[1].coerceAtLeast(if (isLightSurface) 0.65f else 0.58f)
    hsv[2] = hsv[2].coerceIn(if (isLightSurface) 0.54f else 0.76f, if (isLightSurface) 0.80f else 0.96f)
    return Color(android.graphics.Color.HSVToColor(hsv))
}

@Composable
internal fun Modifier.playerScrubGesture(
    enabled: Boolean,
    displayedValue: Float,
    label: String,
    onDragStateChange: (Boolean) -> Unit,
    onChange: (Float) -> Unit,
    onFinished: () -> Unit,
    onCancelled: () -> Unit = onFinished,
): Modifier {
    // pointerInput(enabled) 只在 enabled 变化时重启协程，回调必须通过 rememberUpdatedState
    // 在协程内部读取，否则切歌后仍会调用上一首歌组合时捕获的 finish 闭包。
    val dragStateChangeState by rememberUpdatedState(onDragStateChange)
    val changeState by rememberUpdatedState(onChange)
    val finishState by rememberUpdatedState(onFinished)
    val cancelState by rememberUpdatedState(onCancelled)
    return semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(displayedValue.coerceIn(0f, 1f), 0f..1f)
        if (enabled) {
            setProgress { target ->
                val clamped = target.coerceIn(0f, 1f)
                changeState(clamped)
                finishState()
                true
            }
        } else {
            disabled()
        }
    }.pointerInput(enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            dragStateChangeState(true)
            var released = false
            try {
                changeState((down.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f))
                var pressed = true
                while (pressed) {
                    val event = awaitPointerEvent()
                    val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                    pointer.consume()
                    changeState((pointer.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f))
                    pressed = pointer.pressed
                    if (!pressed) released = true
                }
            } finally {
                dragStateChangeState(false)
                if (released) finishState() else cancelState()
            }
        }
    }
}

/**
 * Renders the user-selected glowing progress bar (`HYPER` capsule bloom or `ONE` live wave + glowing ring thumb)
 * for any Now Playing theme.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun GlowProgressSlider(
    style: GlowProgressStyle,
    value: Float,
    playing: Boolean,
    label: String,
    accentColor: Color,
    trackColor: Color,
    isLightSurface: Boolean,
    waveform: OutputWaveform? = null,
    active: Boolean = true,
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
    var phasePrimary by remember { mutableFloatStateOf(0f) }
    var phaseSecondary by remember { mutableFloatStateOf(0f) }
    val smoothedBands = remember { FloatArray(OutputWaveform.SPECTRUM_BANDS) }
    var hasSpectrum by remember { mutableStateOf(false) }
    var avgEnergy by remember { mutableFloatStateOf(0f) }

    DisposableEffect(waveform, style, active) {
        waveform?.spectrumEnabled = (style == GlowProgressStyle.ONE && active)
        onDispose { waveform?.spectrumEnabled = false }
    }

    val animateWave = style == GlowProgressStyle.ONE && active && playing && !dragging && enabled
    LaunchedEffect(style, active) {
        if (style != GlowProgressStyle.ONE || !active) {
            smoothedBands.fill(0f)
            hasSpectrum = false
            avgEnergy = 0f
        }
    }
    val wavePulseEnabled = style == GlowProgressStyle.ONE && active && (animateWave || hasSpectrum)
    var waveFrameAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(wavePulseEnabled) {
        if (!wavePulseEnabled) waveFrameAt = 0L
    }
    PlayerFrameEffect(enabled = wavePulseEnabled, fps = PLAYER_FRAME_30_FPS) { nowMs ->
        val tau = 2f * PI.toFloat()
        val last = waveFrameAt
        waveFrameAt = nowMs
        val dt = if (last != 0L) ((nowMs - last) / 1000f).coerceIn(0f, 0.05f) else 0f
        val snapshot = waveform?.snapshot
        val fresh = animateWave &&
            snapshot != null &&
            snapshot.spectrum.size == smoothedBands.size &&
            (System.nanoTime() - snapshot.updatedNanos) < 280_000_000L
        var sum = 0f
        var maxBand = 0f
        for (i in smoothedBands.indices) {
            val target = if (fresh) snapshot.spectrum[i] else 0f
            val rate = if (target > smoothedBands[i]) 0.30f else 0.12f
            smoothedBands[i] += (target - smoothedBands[i]) * rate
            if (smoothedBands[i] < 0.001f && target == 0f) smoothedBands[i] = 0f
            sum += smoothedBands[i]
            if (smoothedBands[i] > maxBand) maxBand = smoothedBands[i]
        }
        val mean = sum / smoothedBands.size
        avgEnergy = mean
        hasSpectrum = fresh || maxBand > 0.002f
        if (animateWave) {
            val flowSpeed = if (fresh) (1.35f + mean * 1.45f) else 1.75f
            phasePrimary = (phasePrimary + dt * flowSpeed) % tau
            phaseSecondary = (phaseSecondary + dt * flowSpeed * 1.65f) % tau
        }
    }

    val oneWaveScale by animateFloatAsState(
        targetValue = if (style == GlowProgressStyle.ONE && playing && enabled) 1f else 0.14f,
        animationSpec = tween(360, easing = FastOutSlowInEasing),
        label = "oneGlowWaveScale",
    )
    val hyperThickness by animateDpAsState(
        targetValue = if (dragging) 8.5.dp else 6.5.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "hyperGlowThickness",
    )
    val oneThumbRadius by animateDpAsState(
        targetValue = if (dragging) 8.5.dp else 7.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "oneGlowThumbR",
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
        when (style) {
            GlowProgressStyle.HYPER -> {
                drawHyperGlowProgress(
                    fraction = displayed,
                    dragging = dragging,
                    thicknessPx = hyperThickness.toPx().coerceAtMost(size.height),
                    accentColor = accentColor,
                    trackColor = trackColor,
                    isLightSurface = isLightSurface,
                )
                // 缓冲段：在未播放的轨道上叠一层淡强调色（画在整段填充之后，只覆盖已缓冲未播放区间）。
                val bufferedEndX = size.width * buffered.coerceIn(0f, 1f)
                val playedEndX = size.width * displayed.coerceIn(0f, 1f)
                if (bufferedEndX > playedEndX + 1f) {
                    val th = hyperThickness.toPx().coerceAtMost(size.height)
                    drawRoundRect(
                        color = accentColor.copy(alpha = if (isLightSurface) .24f else .30f),
                        topLeft = Offset(playedEndX, size.height / 2f - th / 2f),
                        size = Size(bufferedEndX - playedEndX, th),
                        cornerRadius = CornerRadius(th / 2f, th / 2f),
                    )
                }
            }
            GlowProgressStyle.ONE -> drawOneGlowProgress(
                fraction = displayed,
                phasePrimary = phasePrimary,
                phaseSecondary = phaseSecondary,
                spectrum = smoothedBands,
                hasSpectrum = hasSpectrum,
                avgEnergy = avgEnergy,
                waveScale = oneWaveScale,
                thumbRadiusPx = oneThumbRadius.toPx(),
                accentColor = accentColor,
                trackColor = trackColor,
                isLightSurface = isLightSurface,
                buffered = buffered,
            )
            GlowProgressStyle.OFF -> Unit
        }
    }
}

/**
 * Draws the same HYPER glow the song progress bar uses, on top of an existing slider,
 * while the user is dragging it (volume bars).
 */
@Composable
internal fun HyperGlowDragOverlay(
    fraction: Float,
    active: Boolean,
    accentColor: Color,
    isLightSurface: Boolean,
    modifier: Modifier = Modifier,
) {
    val glow by animateFloatAsState(
        targetValue = if (active) 1f else 0f,
        animationSpec = tween(160, easing = FastOutSlowInEasing),
        label = "hyperDragOverlay",
    )
    if (glow <= 0.02f) return
    Canvas(modifier) {
        drawHyperGlowProgress(
            fraction = fraction.coerceIn(0f, 1f),
            dragging = true,
            thicknessPx = 6.5.dp.toPx().coerceAtMost(size.height),
            accentColor = accentColor,
            trackColor = Color.Transparent,
            isLightSurface = isLightSurface,
        )
    }
}

private const val HYPER_GLOW_AGSL = """
uniform float2 uResolution;
uniform float uFraction;
uniform float uThickness;
uniform float uDragging;
uniform float uBlurPx;
uniform float4 uTrack;
uniform float4 uAuraStart;
uniform float4 uAuraEnd;
uniform float4 uHaloColor;
uniform float4 uCoreStart;
uniform float4 uCoreEnd;

float sdRoundRect(float2 p, float2 halfSize, float r) {
    float2 q = abs(p) - halfSize + float2(r);
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
}

float4 over(float4 src, float4 dst) {
    float a = src.a + dst.a * (1.0 - src.a);
    float3 rgb = (src.rgb * src.a + dst.rgb * dst.a * (1.0 - src.a)) / max(a, 0.0001);
    return float4(rgb, a);
}

half4 main(float2 fragCoord) {
    float2 res = max(uResolution, float2(1.0));
    float cy = res.y * 0.5;
    float th = clamp(uThickness, 1.0, res.y);
    float radius = th * 0.5;
    float4 outCol = float4(0.0);
    float dTrack = sdRoundRect(fragCoord - float2(res.x * 0.5, cy), float2(res.x * 0.5, th * 0.5), radius);
    float trackA = (1.0 - smoothstep(-0.7, 0.7, dTrack)) * uTrack.a;
    outCol = over(float4(uTrack.rgb, trackA), outCol);

    float rawFill = clamp(res.x * clamp(uFraction, 0.0, 1.0), 0.0, res.x);
    if (rawFill > 0.5) {
        float fillW = clamp(rawFill, th, res.x);
        float headX = clamp(rawFill - th * 0.25, th * 0.5, res.x);
        float drag = step(0.5, uDragging);
        float expand = th * mix(0.17, 0.235, drag);
        float dGlow = sdRoundRect(fragCoord - float2(fillW * 0.5, cy), float2(fillW * 0.5, th * 0.5 + expand), radius + expand);
        float sigma = max(uBlurPx, 1.0);
        float glowA = 1.0 - smoothstep(-sigma * 0.75, sigma * 1.85, dGlow);
        float frac = clamp(fragCoord.x / max(fillW, 1.0), 0.0, 1.0);
        float3 auraRGB = mix(uAuraStart.rgb, uAuraEnd.rgb, frac);
        float auraA = mix(uAuraStart.a, uAuraEnd.a, frac);
        outCol = over(float4(auraRGB, glowA * auraA), outCol);

        float haloRadius = max(th * mix(2.85, 3.38, drag), 1.0);
        float2 hp = float2((fragCoord.x - headX) / (haloRadius * 1.45), (fragCoord.y - cy) / (haloRadius * 0.616));
        float hd = length(hp);
        float haloAlpha = pow(clamp(1.0 - hd, 0.0, 1.0), 1.55) * mix(0.58, 0.72, drag) * uHaloColor.a;
        outCol = over(float4(uHaloColor.rgb, haloAlpha), outCol);

        float dFill = sdRoundRect(fragCoord - float2(fillW * 0.5, cy), float2(fillW * 0.5, th * 0.5), radius);
        float fillA = 1.0 - smoothstep(-0.7, 0.7, dFill);
        float3 coreRGB = mix(uCoreStart.rgb, uCoreEnd.rgb, frac);
        float coreA = mix(uCoreStart.a, uCoreEnd.a, frac);
        outCol = over(float4(coreRGB, fillA * coreA), outCol);
    }
    return half4(half3(outCol.rgb * outCol.a), half(outCol.a));
}
"""

private object HyperGlowShaderRenderer {
    private val shader = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching { RuntimeShader(HYPER_GLOW_AGSL) }.getOrNull()
    } else {
        null
    }
    private val paint = shader?.let { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.DITHER_FLAG).apply { this.shader = it } }

    fun draw(
        scope: DrawScope,
        fraction: Float,
        dragging: Boolean,
        thicknessPx: Float,
        blurPx: Float,
        track: Color,
        auraStart: Color,
        auraEnd: Color,
        halo: Color,
        coreStart: Color,
        coreEnd: Color,
    ): Boolean {
        val activeShader = shader ?: return false
        val activePaint = paint ?: return false
        val w = scope.size.width.coerceAtLeast(1f)
        val h = scope.size.height.coerceAtLeast(1f)
        // RuntimeShader 只能在硬件加速 Canvas 上使用；任何 uniform/编译异常都回退旧 Canvas 实现。
        if (scope.drawContext.canvas.nativeCanvas.isHardwareAccelerated.not()) return false
        return runCatching {
            activeShader.setFloatUniform("uResolution", w, h)
            activeShader.setFloatUniform("uFraction", fraction.coerceIn(0f, 1f))
            activeShader.setFloatUniform("uThickness", thicknessPx.coerceAtLeast(1f))
            activeShader.setFloatUniform("uDragging", if (dragging) 1f else 0f)
            activeShader.setFloatUniform("uBlurPx", blurPx.coerceAtLeast(1f))
            activeShader.setFloatUniform("uTrack", track.red, track.green, track.blue, track.alpha)
            activeShader.setFloatUniform("uAuraStart", auraStart.red, auraStart.green, auraStart.blue, auraStart.alpha)
            activeShader.setFloatUniform("uAuraEnd", auraEnd.red, auraEnd.green, auraEnd.blue, auraEnd.alpha)
            activeShader.setFloatUniform("uHaloColor", halo.red, halo.green, halo.blue, halo.alpha)
            activeShader.setFloatUniform("uCoreStart", coreStart.red, coreStart.green, coreStart.blue, coreStart.alpha)
            activeShader.setFloatUniform("uCoreEnd", coreEnd.red, coreEnd.green, coreEnd.blue, coreEnd.alpha)
            scope.drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRect(0f, 0f, w, h, activePaint)
            }
            true
        }.getOrDefault(false)
    }
}

internal fun DrawScope.drawHyperGlowProgress(    fraction: Float,
    dragging: Boolean,
    thicknessPx: Float,
    accentColor: Color,
    trackColor: Color,
    isLightSurface: Boolean,
) {
    val cy = size.height / 2f
    val top = cy - thicknessPx / 2f
    val corner = CornerRadius(thicknessPx / 2f, thicknessPx / 2f)

    drawRoundRect(
        color = trackColor,
        topLeft = Offset(0f, top),
        size = Size(size.width, thicknessPx),
        cornerRadius = corner,
    )

    val rawFill = (size.width * fraction).coerceIn(0f, size.width)
    if (rawFill <= 0.5f) return

    val fillWidth = max(rawFill, thicknessPx).coerceAtMost(size.width)
    val headX = (rawFill - thicknessPx * 0.25f).coerceIn(thicknessPx * 0.5f, size.width)
    val expandY = (if (dragging) 1.55.dp else 1.1.dp).toPx()
    val maxBlurExtent = (cy - thicknessPx / 2f - expandY - 0.5.dp.toPx()).coerceAtLeast(1f)
    val blurPx = (if (dragging) 7.4.dp else 5.9.dp).toPx().coerceAtMost(maxBlurExtent * 0.72f)

    val auraStart = if (isLightSurface) accentColor.copy(alpha = 0.28f) else lerp(Color.White, accentColor, 0.35f).copy(alpha = 0.22f)
    val auraEnd = if (isLightSurface) accentColor.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.72f)
    val haloColor = if (isLightSurface) accentColor else Color.White
    val coreStart = if (isLightSurface) lerp(accentColor, Color.White, 0.16f) else lerp(Color.White, accentColor, 0.18f).copy(alpha = 0.86f)
    val coreEnd = if (isLightSurface) lerp(accentColor, Color.White, 0.62f) else Color.White
    if (HyperGlowShaderRenderer.draw(
            scope = this,
            fraction = fraction,
            dragging = dragging,
            thicknessPx = thicknessPx,
            blurPx = blurPx,
            track = trackColor,
            auraStart = auraStart,
            auraEnd = auraEnd,
            halo = haloColor,
            coreStart = coreStart,
            coreEnd = coreEnd,
        )
    ) return

    drawIntoCanvas { canvas ->
        val glowPaint = android.graphics.Paint().apply {
            isAntiAlias = true
            maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL)
            shader = LinearGradient(
                0f, cy, fillWidth.coerceAtLeast(1f), cy,
                intArrayOf(auraStart.toArgb(), auraEnd.toArgb()),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.nativeCanvas.drawRoundRect(
            0f,
            top - expandY,
            fillWidth,
            top + thicknessPx + expandY,
            (thicknessPx + expandY * 2f) / 2f,
            (thicknessPx + expandY * 2f) / 2f,
            glowPaint,
        )
    }

    val haloRadius = (if (dragging) 22.dp else 18.5.dp).toPx()
    val maxVerticalScale = ((cy - 0.5.dp.toPx()).coerceAtLeast(1f) / haloRadius).coerceIn(0.2f, 1f)
    val haloScaleY = minOf(0.616f, maxVerticalScale)
    withTransform({
        translate(headX, cy)
        scale(1.45f, haloScaleY, pivot = Offset.Zero)
    }) {
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    haloColor.copy(alpha = if (dragging) 0.72f else 0.58f),
                    lerp(haloColor, accentColor, 0.45f).copy(alpha = 0.20f),
                    Color.Transparent,
                ),
                center = Offset.Zero,
                radius = haloRadius,
            ),
            radius = haloRadius,
            center = Offset.Zero,
        )
    }

    drawRoundRect(
        brush = Brush.horizontalGradient(
            colors = listOf(coreStart, coreEnd),
            startX = 0f,
            endX = fillWidth.coerceAtLeast(1f),
        ),
        topLeft = Offset(0f, top),
        size = Size(fillWidth, thicknessPx),
        cornerRadius = corner,
    )
}

private fun DrawScope.drawOneGlowProgress(
    fraction: Float,
    phasePrimary: Float,
    phaseSecondary: Float,
    spectrum: FloatArray,
    hasSpectrum: Boolean,
    avgEnergy: Float,
    waveScale: Float,
    thumbRadiusPx: Float,
    accentColor: Color,
    trackColor: Color,
    isLightSurface: Boolean,
    buffered: Float = 0f,
) {
    val trackStroke = 4.5.dp.toPx().coerceAtMost(size.height * 0.3f)
    val trackY = (size.height * 0.72f).coerceIn(thumbRadiusPx + 2.dp.toPx(), (size.height - thumbRadiusPx).coerceAtLeast(size.height * 0.5f))
    val minX = thumbRadiusPx
    val maxX = (size.width - thumbRadiusPx).coerceAtLeast(minX)
    val thumbX = minX + (maxX - minX) * fraction.coerceIn(0f, 1f)

    // Inactive baseline track from thumb to right edge.
    drawLine(
        color = trackColor,
        start = Offset(thumbX, trackY),
        end = Offset(size.width, trackY),
        strokeWidth = trackStroke,
        cap = StrokeCap.Round,
    )
    // 缓冲段：未播放轨道上已缓冲到的部分叠一层淡强调色。
    val bufferedX = minX + (maxX - minX) * buffered.coerceIn(0f, 1f)
    if (bufferedX > thumbX + 1f) {
        drawLine(
            color = accentColor.copy(alpha = 0.30f),
            start = Offset(thumbX, trackY),
            end = Offset(bufferedX, trackY),
            strokeWidth = trackStroke,
            cap = StrokeCap.Round,
        )
    }

    // Glowing hill/wave silhouette driven by live post-DSP spectrum above the active track.
    val waveStart = 1.5.dp.toPx()
    val waveEnd = (thumbX - thumbRadiusPx * 0.5f).coerceAtLeast(waveStart)
    val span = waveEnd - waveStart
    val maxWaveH = (trackY - 2.5.dp.toPx()).coerceAtMost(21.6.dp.toPx()).coerceAtLeast(6.dp.toPx())
    val lenFade = (span / 32.dp.toPx()).coerceIn(0f, 1f)

    if (span > 4.dp.toPx() && lenFade > 0.01f) {
        val stepPx = 2.dp.toPx()
        val steps = ceil(span / stepPx).toInt().coerceAtLeast(16)
        val crestPath = Path()
        val fillPath = Path()
        fillPath.moveTo(waveStart, trackY)

        val bandLast = (spectrum.size - 1).coerceAtLeast(1)
        for (i in 0..steps) {
            val u = i.toFloat() / steps
            val x = waveStart + span * u
            val edge = sin(PI * u).toFloat().coerceAtLeast(0f).pow(0.85f)

            val bandPos = u * bandLast
            val idx0 = bandPos.toInt().coerceIn(0, bandLast)
            val idx1 = (idx0 + 1).coerceIn(0, bandLast)
            val frac = bandPos - idx0
            val cosWeight = (1f - cos(frac * PI.toFloat())) * 0.5f
            val bandLevel = spectrum[idx0] + (spectrum[idx1] - spectrum[idx0]) * cosWeight

            val w1 = 0.5f + 0.5f * sin(u * 2f * PI.toFloat() - phasePrimary)
            val w2 = 0.5f + 0.5f * sin(u * 4f * PI.toFloat() - phaseSecondary + 0.8f)
            val flowMotion = 0.65f * w1 + 0.35f * w2

            val dome = if (hasSpectrum) {
                (0.10f + 0.96f * bandLevel + 0.36f * (0.25f + 0.75f * avgEnergy) * flowMotion).coerceIn(0f, 1.14f)
            } else {
                0.24f + 0.56f * flowMotion
            }
            val y = trackY - maxWaveH * waveScale * lenFade * edge * dome
            if (i == 0) {
                crestPath.moveTo(x, y)
            } else {
                crestPath.lineTo(x, y)
            }
            fillPath.lineTo(x, y)
        }
        fillPath.lineTo(waveEnd, trackY)
        fillPath.close()

        val crestGlowTop = lerp(accentColor, Color.White, 0.55f).copy(alpha = 0.80f)
        val crestGlowBase = accentColor.copy(alpha = 0.30f)
        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(crestGlowTop, crestGlowBase),
                startY = trackY - maxWaveH,
                endY = trackY,
            ),
        )

        val blurPx = 4.dp.toPx()
        drawIntoCanvas { canvas ->
            val bloomPaint = android.graphics.Paint().apply {
                isAntiAlias = true
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 3.2.dp.toPx()
                strokeCap = android.graphics.Paint.Cap.ROUND
                strokeJoin = android.graphics.Paint.Join.ROUND
                color = lerp(accentColor, Color.White, 0.45f).copy(alpha = 0.56f).toArgb()
                maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL)
            }
            canvas.nativeCanvas.drawPath(crestPath.asAndroidPath(), bloomPaint)
        }

        drawPath(
            path = crestPath,
            color = lerp(accentColor, Color.White, 0.76f).copy(alpha = 0.92f),
            style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }

    // Active baseline track up to the thumb center.
    drawLine(
        color = accentColor,
        start = Offset(0f, trackY),
        end = Offset(thumbX, trackY),
        strokeWidth = trackStroke,
        cap = StrokeCap.Round,
    )

    // Glowing One UI thumb ring.
    val haloBase = if (isLightSurface) accentColor else Color.White
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                haloBase.copy(alpha = 0.48f),
                accentColor.copy(alpha = 0.22f),
                Color.Transparent,
            ),
            center = Offset(thumbX, trackY),
            radius = thumbRadiusPx * 2.2f,
        ),
        radius = thumbRadiusPx * 2.2f,
        center = Offset(thumbX, trackY),
    )

    if (isLightSurface) {
        drawCircle(
            color = accentColor.copy(alpha = 0.36f),
            radius = thumbRadiusPx + 0.75.dp.toPx(),
            center = Offset(thumbX, trackY),
        )
    }

    drawCircle(
        color = Color.White,
        radius = thumbRadiusPx,
        center = Offset(thumbX, trackY),
    )
    drawCircle(
        color = accentColor,
        radius = (thumbRadiusPx - 2.3.dp.toPx()).coerceAtLeast(2.dp.toPx()),
        center = Offset(thumbX, trackY),
    )
}
