// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.navigation.alive

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import btm.m.auraplayer.ui.LocalAdvancedMaterialEnabled
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** COUI 的弹簧口径：stiffness=(2π/response)²，dampingRatio=1-bounce。 */
internal fun <T> aliveSpringSpec(response: Float, bounce: Float, visibilityThreshold: T? = null) = spring<T>(
    stiffness = (2f * PI.toFloat() / response).let { it * it },
    dampingRatio = (1f - bounce).coerceIn(0f, 1f),
    visibilityThreshold = visibilityThreshold,
)

internal fun aliveSpring(response: Float, bounce: Float) = aliveSpringSpec<Float>(response, bounce)

internal fun aliveOffsetSpring(response: Float, bounce: Float) =
    aliveSpringSpec<Offset>(response, bounce, Offset.VisibilityThreshold)

@Immutable
internal data class AliveNode(
    val id: Any,
    val role: AliveRole,
    val elevation: AliveElevation,
    val coordinates: LayoutCoordinates,
    /** 声明的圆角（像素），解析时再按实际短边收敛。 */
    val cornerRadius: Float,
    val tint: Color,
    val affinity: Float,
    val inflate: Float,
    /** 按住时的生长比例；0 表示这个表面不做触摸形变（底栏就是 0）。 */
    val pressGrowth: Float = 0f,
    /** 橡皮筋拉伸时的跟随比例。 */
    val stretchFactor: Float = 1f,
    /** 绘制时解析出的融合域内包围盒。 */
    val bounds: Rect = Rect.Zero,
    val radius: Float = 0f,
)

@Stable
internal class AliveFusionRegistry {
    val nodes = mutableStateMapOf<Any, AliveNode>()
    var coordinates: LayoutCoordinates? by mutableStateOf(null)
        private set

    /** Bumped on geometry/tint changes so draw passes can reuse one resolved/sorted frame. */
    var geometryVersion: Long = 0L
        private set
    private var cachedVersion: Long = -1L
    private var cachedNodes: List<AliveNode> = emptyList()
    private var neckVersion: Long = -1L
    private var neckPolicyKey: Long = 0L
    private var cachedNecks: FloatArray = FloatArray(0)

    fun updateNode(id: Any, node: AliveNode) {
        nodes[id] = node
        geometryVersion++
    }

    fun removeNode(id: Any) {
        if (nodes.remove(id) != null) geometryVersion++
    }

    fun updateCoordinates(value: LayoutCoordinates?) {
        coordinates = value
        geometryVersion++
    }

    private fun resolve(node: AliveNode, scope: LayoutCoordinates): AliveNode {
        val bounds = scope.localBoundingBoxOf(node.coordinates)
        return node.copy(
            bounds = bounds,
            radius = node.cornerRadius.coerceAtMost(min(bounds.width, bounds.height) / 2f),
        )
    }

    /** 绘制顺序：容器必须是 0 号节点，其余按角色稳定排序；同一几何版本只解析/排序一次。 */
    fun renderOrder(): List<AliveNode> {
        val scope = coordinates ?: return emptyList()
        if (cachedVersion == geometryVersion && cachedNodes.isNotEmpty()) return cachedNodes
        val resolved = nodes.values
            .filter { it.role != AliveRole.Content && it.coordinates.isAttached }
            .map { resolve(it, scope) }
            .filter { it.bounds.width > 0f && it.bounds.height > 0f }
            .sortedWith(
                compareBy<AliveNode> { if (it.role == AliveRole.Container) 0 else 1 }
                    .thenBy { it.role.ordinal }
                    .thenBy { it.id.hashCode() },
            )
        cachedNodes = resolved
        cachedVersion = geometryVersion
        return resolved
    }

    /** Cached per-geometry/policy neck widths shared by shadow/mask/material passes. */
    fun necksFor(nodes: List<AliveNode>, policy: AliveFusionPolicy, density: Float): FloatArray {
        val policyKey = policy.range.value.hashCode().toLong() * 31 +
            policy.maxNeck.value.hashCode() * 17 +
            policy.contactRange.value.hashCode().toLong() * 13 +
            policy.selectionNeck.value.hashCode() * 7 +
            density.toBits().toLong()
        if (neckVersion == geometryVersion && neckPolicyKey == policyKey &&
            cachedNecks.size == nodes.size
        ) return cachedNecks
        val computed = computeNecks(nodes, policy, density)
        cachedNecks = computed
        neckVersion = geometryVersion
        neckPolicyKey = policyKey
        return computed
    }

    /** 命中优先选中胶囊与按钮，最后才落到容器。 */
    fun hitTest(position: Offset): Any? = renderOrder()
        .filter { it.bounds.contains(position) }
        .minByOrNull { when (it.role) { AliveRole.Selection -> 0; AliveRole.Action -> 1; else -> 2 } }
        ?.id
}

/** 触摸状态：按压进度、跟手光位置由弹簧驱动，光比手指慢半拍。 */
@Stable
class AliveInteractionState internal constructor() {
    var pressedId by mutableStateOf<Any?>(null)
        internal set
    var touchTarget by mutableStateOf(Offset.Zero)
        internal set
    internal var touchSnap by mutableStateOf(true)

    internal val press = Animatable(0f)
    internal val touch = Animatable(Offset.Zero, Offset.VectorConverter, Offset.VisibilityThreshold)

    /**
     * 橡皮筋拉伸量（像素，正为向右）。底栏拖拽时由速度驱动，松手用弹簧拉回；
     * 融合域内所有表面共享同一个值，所以底栏和搜索按钮会像同一块胶体一起被拽长。
     */
    internal val stretch = Animatable(0f)
}

@Composable
fun rememberAliveInteractionState(): AliveInteractionState = remember { AliveInteractionState() }

@Stable
internal class AliveFusionHandle(
    val registry: AliveFusionRegistry,
    val state: AliveInteractionState,
    val policy: AliveFusionPolicy,
    val material: AliveMaterial,
)

internal val LocalAliveFusion = staticCompositionLocalOf<AliveFusionHandle?> { null }

/** 两个矩形之间的间隙；重叠时为 0。 */
private fun rectGap(a: Rect, b: Rect): Float {
    val dx = max(0f, max(a.left - b.right, b.left - a.right))
    val dy = max(0f, max(a.top - b.bottom, b.top - a.bottom))
    return max(dx, dy)
}

/** CPU 端算两两间距与亲和度，shader 只负责并集与光学层。 */
internal fun computeNecks(nodes: List<AliveNode>, policy: AliveFusionPolicy, density: Float): FloatArray {
    val n = nodes.size
    val necks = FloatArray(n)
    val range = policy.range.value * density
    val maxNeck = policy.maxNeck.value * density
    if (range <= 0f || maxNeck <= 0f) return necks
    val contactRange = policy.contactRange.value * density
    val selectionNeck = policy.selectionNeck.value * density
    for (i in 0 until n) {
        val a = nodes[i]
        if (a.role == AliveRole.Content) continue
        var best = 0f
        for (j in 0 until n) {
            if (i == j) continue
            val b = nodes[j]
            if (b.role == AliveRole.Content || a.elevation != b.elevation) continue
            val affinity = min(a.affinity, b.affinity)
            if (affinity <= 0f) continue
            // 同角色（按钮↔按钮）按感应距离融合；跨角色（底栏↔按钮）必须真正接触才融合。
            val sameRole = a.role == b.role
            val useRange = if (sameRole) range else max(contactRange, range * 0.8f)
            if (useRange <= 0f) continue
            val gap = rectGap(a.bounds, b.bounds)
            val proximity = (1f - gap / useRange).coerceIn(0f, 1f)
            if (proximity <= 0f) continue
            // 易出形：先快速起颈，接近时再吸附收口，读起来像两团液体被拉在一起。
            val easeOut = 1f - (1f - proximity) * (1f - proximity)
            val snap = if (proximity > 0.55f) (proximity - 0.55f) / 0.45f * 0.30f else 0f
            val smooth = (easeOut + snap).coerceIn(0f, 1f)
            // 跨角色（底栏↔搜索按钮）只拉出一条细腰，不糊成一整块。
            val cap = if (sameRole) maxNeck else maxNeck * 0.22f
            best = max(best, cap * smooth * affinity)
        }
        val roleCap = if (a.role == AliveRole.Selection) selectionNeck else maxNeck
        necks[i] = min(min(best, roleCap), 0.6f * max(a.radius, 1f))
    }
    return necks
}

/** 只注册节点，不包内容。用于选中胶囊这类没有独立内容的密度区。 */
@Composable
internal fun Modifier.aliveNode(
    id: Any,
    role: AliveRole,
    cornerRadius: Dp,
    tint: Color,
    affinity: Float = 1f,
    elevation: AliveElevation = AliveElevation.Base,
    inflate: Dp = 0.dp,
    pressGrowth: Float = 0f,
    stretchFactor: Float = 1f,
): Modifier {
    val fusion = LocalAliveFusion.current ?: return this
    val density = LocalDensity.current
    DisposableEffect(id, fusion) {
        onDispose { fusion.registry.removeNode(id) }
    }
    SideEffect {
        fusion.registry.nodes[id]?.let { node ->
            fusion.registry.updateNode(id, node.copy(
                tint = tint,
                affinity = affinity,
                inflate = with(density) { inflate.toPx() },
                pressGrowth = pressGrowth,
                stretchFactor = stretchFactor,
            ))
        }
    }
    return this.onGloballyPositioned { coords ->
        fusion.registry.updateNode(id, AliveNode(
            id = id,
            role = role,
            elevation = elevation,
            coordinates = coords,
            cornerRadius = with(density) { cornerRadius.toPx() },
            tint = tint,
            affinity = affinity,
            inflate = with(density) { inflate.toPx() },
            pressGrowth = pressGrowth,
            stretchFactor = stretchFactor,
        ))
    }
}

/** 一个参与融合的 Alive 表面：材质在融合域里统一画，内容画在材质之上，永不融合。 */
@Composable
fun AliveSurface(
    id: Any,
    cornerRadius: Dp,
    tint: Color,
    role: AliveRole = AliveRole.Action,
    affinity: Float = 1f,
    elevation: AliveElevation = AliveElevation.Base,
    inflate: Dp = 0.dp,
    /** 按住时的生长比例。底栏传 0：它只做拖拽形变，不做触摸形变。 */
    pressGrowth: Float = 0f,
    /** 橡皮筋跟随比例。 */
    stretchFactor: Float = 1f,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier.aliveNode(
            id = id,
            role = role,
            cornerRadius = cornerRadius,
            tint = tint,
            affinity = affinity,
            elevation = elevation,
            inflate = inflate,
            pressGrowth = pressGrowth,
            stretchFactor = stretchFactor,
        ),
        content = content,
    )
}

/**
 * 融合域：域内所有 Alive 表面共享一张 SDF 场与一次背景采样。
 * 靠近时材质自动连成一片，拉开时自动断开；内容始终独立。
 */
@Composable
fun AliveFusionScope(
    backdrop: Backdrop?,
    modifier: Modifier = Modifier,
    material: AliveMaterial = AliveMaterial.Default,
    policy: AliveFusionPolicy = AliveFusionPolicy.Default,
    state: AliveInteractionState = rememberAliveInteractionState(),
    dark: Boolean = MiuixTheme.colorScheme.surface.luminance() < .5f,
    accent: Color = MiuixTheme.colorScheme.primary,
    content: @Composable BoxScope.() -> Unit,
) {
    val registry = remember { AliveFusionRegistry() }
    val handle = remember(registry, state, policy, material) {
        AliveFusionHandle(registry, state, policy, material)
    }
    val density = LocalDensity.current
    val advanced = LocalAdvancedMaterialEnabled.current && isRuntimeShaderSupported()
    val binding = remember { AliveShaderBinding() }
    val glowColor = remember { aliveGlowColor() }
    val lightColor = remember(dark) { aliveLightColor(dark) }
    val rimColor = remember(dark) { aliveRimColor(dark) }

    LaunchedEffect(state.pressedId) {
        val pressed = state.pressedId != null
        state.press.animateTo(
            if (pressed) 1f else 0f,
            aliveSpring(if (pressed) 0.18f else 0.42f, if (pressed) 0.20f else 0.25f),
        )
    }
    LaunchedEffect(state) {
        snapshotFlow { state.touchTarget }.collect { target ->
            if (state.touchSnap) {
                state.touch.snapTo(target)
                state.touchSnap = false
            } else {
                state.touch.animateTo(target, aliveOffsetSpring(0.35f, 0.20f))
            }
        }
    }
    // 呼吸在绘制期读取；以约 20fps 更新相位即可（4s 周期），避免 120Hz 永久无效重绘。
    val breathPhase = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(material.breathing) {
        if (!material.breathing) {
            breathPhase.floatValue = 0f
            return@LaunchedEffect
        }
        val startedAt = android.os.SystemClock.elapsedRealtime()
        while (isActive) {
            val elapsed = (android.os.SystemClock.elapsedRealtime() - startedAt) / 4000f
            breathPhase.floatValue = elapsed - kotlin.math.floor(elapsed)
            delay(48L)
        }
    }

    val blurPx = with(density) { material.blur.toPx() }
    val glowWidthPx = with(density) { material.glowWidth.toPx() }
    val lightRadiusPx = with(density) { material.lightRadius.toPx() }
    val rimWidthPx = with(density) { material.rimWidth.toPx() }
    val warpPx = with(density) { material.warp.toPx() }
    val warpSigmaPx = with(density) { material.warpSigma.toPx() }
    val shadowSoftPx = with(density) { material.shadowSoft.toPx() }
    val shadowOffsetPx = with(density) { material.shadowOffsetY.toPx() }
    val featherPx = with(density) { 1.5.dp.toPx() }

    fun DrawScope.prepare(mode: Int) {
        val nodes = registry.renderOrder().take(AliveShader.MAX_NODES)
        if (nodes.isEmpty()) return
        val necks = registry.necksFor(nodes, policy, density.density)
        binding.begin(mode)
        binding.setNodeCount(nodes.size)
        val pressValue = state.press.value
        val stretch = state.stretch.value
        nodes.forEachIndexed { index, node ->
            // 触摸形变 = 变大。底栏 pressGrowth=0，所以它按住时纹丝不动。
            val pressed = if (state.pressedId == node.id) pressValue else 0f
            val grow = 1f + node.pressGrowth * pressed
            // 橡皮筋 = 沿拖拽方向把前缘拉出去，后缘几乎不动。
            val pull = stretch * node.stretchFactor
            var halfW = node.bounds.width / 2f + node.inflate
            var centerX = node.bounds.center.x
            if (pull != 0f) {
                centerX += pull * 0.5f
                halfW += kotlin.math.abs(pull) * 0.5f
            }
            val halfH = node.bounds.height / 2f + node.inflate
            binding.setNode(
                index = index,
                center = Offset(centerX, node.bounds.center.y),
                halfSize = Offset(halfW * grow, halfH * grow),
                radius = (node.radius + node.inflate) * grow,
                neck = necks[index],
                tint = node.tint,
            )
        }
        val press = pressValue
        val touch = state.touch.value
        val breath = if (material.breathing) sin(breathPhase.floatValue * 2f * PI.toFloat()) * 0.015f else 0f
        val glowAlpha = (material.glowAlpha + breath * (1f - press))
            .coerceAtLeast(0f)
            .let { resting -> resting + (material.glowPressedAlpha - resting) * press }
        binding.setOptics(
            glowColor = glowColor,
            glowAlpha = glowAlpha,
            glowWidth = glowWidthPx * (1f + 0.4f * press),
            glowFalloff = material.glowFalloff,
            lightColor = lightColor,
            lightRadius = lightRadiusPx * (0.8f + 0.2f * press),
            lightIntensity = material.lightIntensity * press,
            rimColor = rimColor,
            rimAlpha = material.rimAlpha,
            rimWidth = rimWidthPx,
            rimDirectionBoost = material.rimDirectionBoost,
            chipFeather = featherPx,
            touch = touch,
        )
        // 触摸形变改由节点自身生长完成（见上），shader 的凹陷位移停用。
        binding.setWarp(touch, 0f, warpSigmaPx)
        // 按下时阴影收紧、变实：表面像被压近。
        binding.setShadow(
            offset = Offset(0f, shadowOffsetPx * (1f - 0.5f * press)),
            soft = shadowSoftPx * (1f - 0.2f * press),
            alpha = (0.06f + 0.07f * (1f - press)) * material.shadowAlpha,
        )
        binding.setDither(material.dither)
    }

    fun DrawScope.drawSolidFallback() {
        registry.renderOrder().forEach { node ->
            drawRoundRect(
                color = node.tint,
                topLeft = node.bounds.topLeft,
                size = node.bounds.size,
                cornerRadius = CornerRadius(node.radius, node.radius),
            )
        }
    }

    CompositionLocalProvider(LocalAliveFusion provides handle) {
        Box(
            modifier
                .fillMaxSize()
                .onGloballyPositioned { registry.updateCoordinates(it) }
                .pointerInput(registry, state) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        state.touchSnap = true
                        state.touchTarget = down.position
                        state.pressedId = registry.hitTest(down.position)
                        var pointerId = down.id
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            state.touchTarget = change.position
                            if (!change.pressed) break
                            pointerId = change.id
                        }
                        state.pressedId = null
                    }
                }
                .drawBehind {
                    if (!binding.supported) return@drawBehind
                    val nodes = registry.renderOrder()
                    if (nodes.isEmpty()) return@drawBehind
                    prepare(AliveShader.MODE_SHADOW)
                    binding.brushOrNull()?.let { drawRect(it, blendMode = BlendMode.SrcOver) }
                },
        ) {
            if (backdrop != null && advanced && binding.supported) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                        .drawBackdrop(
                            backdrop = backdrop,
                            shape = { RectangleShape },
                            effects = {
                                colorControls(saturation = material.vibrancy)
                                blur(blurPx)
                            },
                            highlight = null,
                            shadow = null,
                        )
                        .drawWithContent {
                            drawContent()
                            val nodes = registry.renderOrder()
                            if (nodes.isNotEmpty()) {
                                val brush = binding.brushOrNull()
                                if (brush != null) {
                                    prepare(AliveShader.MODE_MASK)
                                    drawRect(brush, blendMode = BlendMode.DstIn)
                                    binding.selectMode(
                                        AliveShader.MODE_MATERIAL,
                                        nodes.size.coerceAtMost(AliveShader.MAX_NODES),
                                    )
                                    drawRect(brush, blendMode = BlendMode.SrcOver)
                                }
                            }
                        },
                )
            } else {
                Box(Modifier.fillMaxSize().drawBehind { drawSolidFallback() })
            }
            content()
        }
    }
}

/** 单表面版本：给应用内其它玻璃组件用，不参与跨组件融合。 */
@Composable
internal fun Modifier.aliveSurface(
    backdrop: Backdrop?,
    shape: Shape,
    radius: (Size) -> Float,
    dark: Boolean,
    accent: Color,
    material: AliveMaterial = AliveMaterial.Default,
    tint: Color = aliveContainerTint(dark, accent, material.tintScale),
    fallback: Color = MiuixTheme.colorScheme.surfaceContainer,
): Modifier {
    val density = LocalDensity.current
    val advanced = LocalAdvancedMaterialEnabled.current && isRuntimeShaderSupported()
    val binding = remember { AliveShaderBinding() }
    val state = remember { AliveInteractionState() }
    val glowColor = remember { aliveGlowColor() }
    val lightColor = remember(dark) { aliveLightColor(dark) }
    val rimColor = remember(dark) { aliveRimColor(dark) }
    val blurPx = with(density) { material.blur.toPx() }
    val glowWidthPx = with(density) { material.glowWidth.toPx() }
    val lightRadiusPx = with(density) { material.lightRadius.toPx() }
    val rimWidthPx = with(density) { material.rimWidth.toPx() }
    val warpPx = with(density) { material.warp.toPx() }
    val warpSigmaPx = with(density) { material.warpSigma.toPx() }
    val shadowSoftPx = with(density) { material.shadowSoft.toPx() }
    val shadowOffsetPx = with(density) { material.shadowOffsetY.toPx() }
    val featherPx = with(density) { 1.5.dp.toPx() }

    LaunchedEffect(state.pressedId) {
        val pressed = state.pressedId != null
        state.press.animateTo(
            if (pressed) 1f else 0f,
            aliveSpring(if (pressed) 0.18f else 0.42f, if (pressed) 0.20f else 0.25f),
        )
    }
    LaunchedEffect(state) {
        snapshotFlow { state.touchTarget }.collect { target ->
            if (state.touchSnap) {
                state.touch.snapTo(target)
                state.touchSnap = false
            } else {
                state.touch.animateTo(target, aliveOffsetSpring(0.35f, 0.20f))
            }
        }
    }

    fun DrawScope.prepare(mode: Int) {
        if (!binding.supported) return
        binding.begin(mode)
        binding.setNodeCount(1)
        binding.setNode(
            index = 0,
            center = Offset(size.width / 2f, size.height / 2f),
            halfSize = Offset(size.width / 2f, size.height / 2f),
            radius = radius(size).coerceAtMost(min(size.width, size.height) / 2f),
            neck = 0f,
            tint = tint,
        )
        val press = state.press.value
        val touch = state.touch.value
        val glowAlpha = material.glowAlpha + (material.glowPressedAlpha - material.glowAlpha) * press
        binding.setOptics(
            glowColor = glowColor,
            glowAlpha = glowAlpha,
            glowWidth = glowWidthPx * (1f + 0.4f * press),
            glowFalloff = material.glowFalloff,
            lightColor = lightColor,
            lightRadius = lightRadiusPx * (0.8f + 0.2f * press),
            lightIntensity = material.lightIntensity * press,
            rimColor = rimColor,
            rimAlpha = material.rimAlpha,
            rimWidth = rimWidthPx,
            rimDirectionBoost = material.rimDirectionBoost,
            chipFeather = featherPx,
            touch = touch,
        )
        binding.setWarp(touch, warpPx * press, warpSigmaPx)
        binding.setShadow(
            offset = Offset(0f, shadowOffsetPx * (1f - 0.5f * press)),
            soft = shadowSoftPx * (1f - 0.2f * press),
            alpha = (0.06f + 0.07f * (1f - press)) * material.shadowAlpha,
        )
        binding.setDither(material.dither)
    }

    val glass = backdrop != null && advanced && binding.supported
    return this
        .pointerInput(state) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                state.touchSnap = true
                state.touchTarget = down.position
                state.pressedId = "self"
                var pointerId = down.id
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                    state.touchTarget = change.position
                    if (!change.pressed) break
                    pointerId = change.id
                }
                state.pressedId = null
            }
        }
        .drawBehind {
            if (!glass) return@drawBehind
            prepare(AliveShader.MODE_SHADOW)
            binding.brushOrNull()?.let { drawRect(it, blendMode = BlendMode.SrcOver) }
        }
        .then(
            if (glass) Modifier.drawBackdrop(
                backdrop = backdrop!!,
                shape = { shape },
                effects = {
                    colorControls(saturation = material.vibrancy)
                    blur(blurPx)
                },
                highlight = null,
                shadow = null,
            ) else Modifier.background(fallback, shape),
        )
        .drawWithContent {
            if (glass) {
                prepare(AliveShader.MODE_MATERIAL)
                binding.brushOrNull()?.let { drawRect(it, blendMode = BlendMode.SrcOver) }
            }
            drawContent()
        }
}

/** 供外部判断某个间距下的融合强度（0–1），用于动效与调试。 */
internal fun aliveProximity(gapPx: Float, rangePx: Float): Float {
    if (rangePx <= 0f) return 0f
    val p = (1f - abs(gapPx) / rangePx).coerceIn(0f, 1f)
    return p * p * (3f - 2f * p)
}
