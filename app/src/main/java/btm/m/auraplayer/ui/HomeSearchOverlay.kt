// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur as contentBlur
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.data.SearchMaterial
import btm.m.auraplayer.data.SearchSettingsConfig
import btm.m.auraplayer.ui.navigation.InteractiveHighlight
import btm.m.auraplayer.ui.navigation.DampedDragAnimation
import btm.m.auraplayer.ui.navigation.NavigationMaterial
import btm.m.auraplayer.ui.navigation.LocalCouiChromeBackdrop
import btm.m.auraplayer.ui.navigation.couiChromeSurface
import btm.m.auraplayer.ui.navigation.NavigationStyle
import btm.m.auraplayer.ui.navigation.HyperOsGlassSearchButton
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.drawPlainBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.runtimeShaderEffect
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow
import btm.m.auraplayer.ui.SeamlessCard as Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop as MiuixBackdrop
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.PI
import kotlin.math.sin

internal val SEARCH_GLASS_BLUR = 8.dp
internal val SEARCH_GLASS_REFRACTION = 40.dp

internal data class HomeSearchResult(
    val key: String,
    val title: String,
    val description: String,
    val scopes: String,
    val iconRes: Int? = null,
    val artwork: String = "",
    val showVipBadge: Boolean = false,
    val requiresService: Boolean = true,
    val onMore: (() -> Unit)? = null,
    val onClick: () -> Unit,
)

private data class SearchResultsState(val query: String, val searching: Boolean, val results: List<HomeSearchResult>)

internal fun searchBackgroundOpacity(opacityPercent: Int): Float {
    val defaultOpacity = .26f
    val offset = opacityPercent / 100f
    return if (offset < 0f) defaultOpacity * (1f + offset)
    else defaultOpacity + (1f - defaultOpacity) * offset
}

internal fun searchBackgroundTint(surface: Color, config: SearchSettingsConfig): Color {
    val tint = surface.copy(alpha = searchBackgroundOpacity(config.fullScreenOpacityPercent))
    return Color.Black.copy(alpha = config.fullScreenDarkenPercent / 100f).compositeOver(tint)
}

@Composable
internal fun HomeSearchOverlay(
    expanded: Boolean,
    primaryButton: Boolean = false,
    navigationStyle: String,
    config: SearchSettingsConfig,
    interactionEnabled: Boolean = true,
    anchorInWindow: Rect,
    query: String,
    onQueryChange: (String) -> Unit,
    results: List<HomeSearchResult>,
    searching: Boolean,
    showScopeTabs: Boolean = true,
    showCategoryTabs: Boolean = true,
    autoFocus: Boolean = true,
    emptyHint: String? = null,
    searchHistory: List<String> = emptyList(),
    suggestions: List<String> = emptyList(),
    onSelectSuggestion: (String) -> Unit = {},
    onSubmitQuery: () -> Unit = {},
    onSelectHistory: (String) -> Unit = {},
    onRemoveHistory: (String) -> Unit = {},
    onClearHistory: () -> Unit = {},
    filterContent: (@Composable () -> Unit)? = null,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onClosed: () -> Unit,
    onProgress: (Float) -> Unit,
    railInset: Dp = 0.dp,
) {
    val motion = remember { Animatable(0f) }
    val latestOnClosed by rememberUpdatedState(onClosed)
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(expanded) {
        if (!expanded) { focus.clearFocus(); keyboard?.hide() }
        motion.animateTo(if (expanded) 1f else 0f, tween(480, easing = FastOutSlowInEasing))
        if (!expanded) latestOnClosed()
    }
    BackHandler(enabled = interactionEnabled) { onDismiss() }
    val pageBackdrop = LocalToolbarBackdrop.current ?: rememberLayerBackdrop()
    val density = LocalDensity.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    val searchTitle = tr("category_search_title", "搜索")
    val progress = motion.value
    SideEffect { onProgress(progress) }
    val contentAlpha = searchPhase(progress, .08f, .95f)
    val hyperGlass = usesHyperGlass()
    val resultsState = remember(query, searching, results) { SearchResultsState(query, searching, results) }
    val material = rememberModuleNavigationMaterial(navigationStyle)
    val dark = MiuixTheme.colorScheme.surface.luminance() < .5f
    val colorStyle = LocalAppInterfaceStyle.current == AppInterfaceStyle.COLOR
    val surface = MiuixTheme.colorScheme.surfaceContainer
    val tint = searchBackgroundTint(MiuixTheme.colorScheme.surface, config)
    val backgroundTint = tint.copy(alpha = tint.alpha * progress)
    val base = rememberBackdrop(pageBackdrop) { drawPage ->
        if (backgroundTint.alpha < 1f) drawPage()
        if (backgroundTint.alpha > 0f) drawRect(backgroundTint)
    }
    val resultsBackdrop = rememberLayerBackdrop()
    val foregroundBackdrop = rememberCombinedBackdrop(base, resultsBackdrop)
    val headerBlur = 7.2.dp * config.fullScreenBlurScale
    BoxWithConstraints(
        Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInWindow() }
            .semantics { paneTitle = searchTitle },
    ) {
        val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val filterRows = (if (showScopeTabs) 1 else 0) + (if (showCategoryTabs) 1 else 0)
        val hasFilters = filterContent != null && filterRows > 0
        val auraLayout = LocalAuraLayout.current
        // 平板横屏，以及手机横屏（左侧挂 Rail 时）统一成同一套宽横屏布局：
        // 第一行「搜索框 + 取消」，第二行筛选条；三者（含结果列表）统一宽度并从 Rail 右侧对齐。
        val landscapeLayout = auraLayout.landscape && (auraLayout.tablet || railInset > 0.dp) && maxWidth >= 820.dp
        val inlineFilters = hasFilters && landscapeLayout
        val fieldTop = if (landscapeLayout) topInset + 10.dp else topInset + 64.dp
        val filtersHeight = when {
            !hasFilters -> 0.dp
            landscapeLayout -> 56.dp
            filterRows == 1 -> 58.dp
            else -> 116.dp
        }
        // 横屏宽布局下筛选条独占一行，结果列表从「搜索框行 + 间距 + 筛选行 + 间距」之后开始。
        val resultsTop = if (landscapeLayout) fieldTop + 56.dp + 8.dp + filtersHeight + 12.dp
        else fieldTop + 76.dp + filtersHeight
        val resultsFadeEnd = resultsTop - 4.dp
        val source = anchorInWindow.translate(-origin)
        val buttonSize = with(density) { source.minDimension.toDp() }
        // 「取消」停在搜索框右侧的右上角：搜索框让出按钮宽度，两者同一行。
        val fieldMargin = 16.dp
        val buttonGap = 8.dp
        val contentStart = railInset + fieldMargin
        val availableWidth = maxWidth - contentStart - fieldMargin
        val rowWidth = if (landscapeLayout) minOf(availableWidth, 1080.dp) else minOf(availableWidth, 720.dp)
        val fieldHeight = 56.dp
        val targetLeft: Dp
        val fieldLeft: Dp
        val fieldWidth: Dp
        val filterLeft: Dp
        val filterWidth: Dp
        if (landscapeLayout) {
            // 第一行整行宽 rowWidth；搜索框占满除取消钮外的部分，取消钮贴右缘。
            // 筛选条与结果列表都直接用 rowWidth，三者左右边缘完全对齐。
            targetLeft = contentStart + rowWidth - buttonSize
            fieldLeft = contentStart
            fieldWidth = (rowWidth - buttonSize - buttonGap).coerceAtLeast(120.dp)
            filterLeft = contentStart
            filterWidth = rowWidth
        } else {
            // 手机竖屏保持原有布局：搜索框贴右、上限 560dp，取消钮紧跟其右。
            fieldWidth = minOf(maxWidth - fieldMargin * 2 - buttonSize - buttonGap, 560.dp)
            fieldLeft = maxWidth - fieldMargin - buttonSize - buttonGap - fieldWidth
            targetLeft = fieldLeft + fieldWidth + buttonGap
            filterLeft = 0.dp
            filterWidth = maxWidth
        }
        val filterTop = if (landscapeLayout) fieldTop + 56.dp + 8.dp else fieldTop + 64.dp
        val targetTop = fieldTop + (fieldHeight - buttonSize) / 2
        // 结果列表在单行模式下与整行（含筛选区）左对齐，宽度用满，避免右列溢出屏幕。
        val listLeft = if (landscapeLayout) contentStart else fieldLeft
        val listWidth = rowWidth
        val sourceLeft = with(density) { source.center.x.toDp() } - buttonSize / 2
        val sourceTop = with(density) { source.center.y.toDp() } - buttonSize / 2
        Box(Modifier.fillMaxSize()
            .drawBehind { drawRect(backgroundTint) }
            .clickable(enabled = interactionEnabled, interactionSource = null, indication = null, onClick = onDismiss)
            .clearAndSetSemantics {})
        // The scroll viewport starts at the screen top. Padding sets the initial position;
        // scrolling cards continue behind the header instead of hitting a hard viewport edge.
        Box(Modifier.fillMaxSize()
            .graphicsLayer {
                alpha = contentAlpha
                translationY = (1f - contentAlpha) * 18.dp.toPx()
                compositingStrategy = CompositingStrategy.Offscreen
            }
            .contentBlur(((1f - contentAlpha) * 6f).dp)
            .drawWithContent {
                drawContent()
                val start = with(density) { (fieldTop - 24.dp).toPx() } / size.height
                val end = resultsFadeEnd.toPx() / size.height
                drawRect(Brush.verticalGradient(
                    0f to Color.Transparent,
                    start.coerceIn(0f, 1f) to Color.Transparent,
                    end.coerceIn(0f, 1f) to Color.White,
                    1f to Color.White,
                ), blendMode = BlendMode.DstIn)
            }
            // Capture before the outer fade mask. Glass sees the cards as they
            // travel behind the header while the visible list fades out softly.
            .layerBackdrop(resultsBackdrop)) {
            AnimatedContent(
                targetState = resultsState,
                // Only animate real phase changes. Typing updates the same phase
                // constantly; re-running the old query+results key animated the
                // whole list on every keystroke and was the main source of lag.
                contentKey = {
                    when {
                        it.query.isBlank() -> "idle"
                        it.searching -> "searching"
                        it.results.isEmpty() -> "empty"
                        else -> "results"
                    }
                },
                modifier = Modifier.fillMaxSize(),
                transitionSpec = {
                    fadeIn(tween(170)) togetherWith fadeOut(tween(120))
                }, label = "searchResults",
            ) { snapshot ->
                val listState = rememberLazyListState()
                val resultColumns = if (LocalAuraLayout.current.tablet || landscapeLayout) 2 else 1
                WheelLazyColumn(
                    Modifier.fillMaxSize().imePadding(),
                    state = listState,
                    userScrollEnabled = expanded && contentAlpha > .98f,
                    contentPadding = if (landscapeLayout) PaddingValues(start = contentStart, end = fieldMargin,
                        top = resultsTop, bottom = 144.dp)
                    else PaddingValues(start = fieldLeft, end = fieldLeft,
                        top = resultsTop, bottom = 144.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (snapshot.query.isNotBlank() && suggestions.isNotEmpty() && !snapshot.searching) {
                        item("suggestions") {
                            SearchGlassCard(base, navigationStyle, material, dark, colorStyle) {
                                SearchSuggestionSection(
                                    suggestions = suggestions,
                                    enabled = interactionEnabled && expanded && contentAlpha > .98f,
                                    onSelect = onSelectSuggestion,
                                )
                            }
                        }
                    }
                    if (snapshot.searching && snapshot.query.isNotBlank()) {
                        item("searching") {
                            SearchGlassCard(base, navigationStyle, material, dark, colorStyle) {
                                Text(tr("searching", "正在搜索…"), modifier = Modifier.padding(20.dp), style = MiuixTheme.textStyles.body2)
                            }
                        }
                    } else if (snapshot.query.isBlank() || (!snapshot.searching && snapshot.results.isEmpty())) {
                        if (snapshot.query.isBlank() && searchHistory.isNotEmpty()) {
                            item("history") {
                                SearchGlassCard(base, navigationStyle, material, dark, colorStyle) {
                                    SearchHistorySection(
                                        history = searchHistory,
                                        enabled = interactionEnabled && expanded && contentAlpha > .98f,
                                        onSelect = onSelectHistory,
                                        onRemove = onRemoveHistory,
                                        onClear = onClearHistory,
                                    )
                                }
                            }
                        } else {
                            item("message") {
                                SearchGlassCard(base, navigationStyle, material, dark, colorStyle) {
                                    Text(
                                        when {
                                            snapshot.query.isBlank() -> emptyHint ?: tr("category_search_start", "搜索本地与网易云歌曲、歌手或专辑")
                                            else -> tr("category_search_no_results", "没有找到匹配的音乐")
                                        }, modifier = Modifier.padding(20.dp),
                                        style = MiuixTheme.textStyles.body2,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                            }
                        }
                    } else if (!snapshot.searching) {
                        // 平板宽屏：搜索结果两列；手机仍单列。
                        val resultRows = snapshot.results.chunked(resultColumns)
                        itemsIndexed(
                            resultRows,
                            key = { _, row -> row.joinToString("|") { it.key } },
                        ) { _, row ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                row.forEach { result ->
                                    Box(Modifier.weight(1f)) {
                                        SearchGlassCard(base, navigationStyle, material, dark, colorStyle, plain = true) {
                                            SearchResultPreference(
                                                result = result,
                                                enabled = interactionEnabled && (enabled || !result.requiresService) && expanded && contentAlpha > .98f && snapshot.query == query,
                                                onClick = result.onClick,
                                            )
                                        }
                                    }
                                }
                                repeat(resultColumns - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
        // Unmasked cards remain available to the field and progressive header material.
        if (LocalAdvancedMaterialEnabled.current && headerBlur > 0.dp) {
            val fadeHeight = 104.dp
            val headerHeight = if (hyperGlass) resultsFadeEnd else resultsTop + 36.dp
            val header = Modifier.fillMaxWidth().height(headerHeight).graphicsLayer {
                alpha = contentAlpha
                if (hyperGlass) compositingStrategy = CompositingStrategy.Offscreen
            }
            Box(
                if (hyperGlass) {
                    // The blur gradient changes the sampling radius. Fade the sampled layer itself
                    // before it reaches the first card so it can blend into the scrolling list.
                    header.drawWithContent {
                        drawContent()
                        drawRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(Color.White, Color.Transparent),
                                startY = (size.height - fadeHeight.toPx()).coerceAtLeast(0f),
                                endY = size.height,
                            ),
                            blendMode = BlendMode.DstIn,
                        )
                    }.hyperGlassProgressiveBlur(
                        foregroundBackdrop, headerBlur, ((headerHeight - fadeHeight) / headerHeight).coerceIn(0f, 1f),
                    )
                } else header.drawPlainBackdrop(
                        backdrop = foregroundBackdrop, shape = { RectangleShape },
                        effects = {
                            blur(headerBlur.toPx())
                            runtimeShaderEffect("search-header-fade", SearchHeaderFadeShader, "content") {
                                setFloatUniform("height", size.height)
                                setFloatUniform("fadeHeight", fadeHeight.toPx())
                            }
                        },
                    ),
            )
        }
        if (!landscapeLayout) {
            Text(searchTitle,
                modifier = Modifier.offset(y = topInset + 12.dp).fillMaxWidth().height(40.dp)
                    .searchContentMotion(contentAlpha).wrapContentSize(Alignment.Center),
                style = MiuixTheme.textStyles.title3, color = MiuixTheme.colorScheme.onSurface,
            )
        }
        NavigationAppSearchField(
            query = query, onQueryChange = onQueryChange,
            modifier = Modifier.offset(fieldLeft, fieldTop).width(fieldWidth)
                .searchContentMotion(contentAlpha),
            hint = tr("category_search_placeholder", "搜索歌曲、艺术家或专辑"),
            floating = false, drawSurface = true, surfaceBackdrop = foregroundBackdrop,
            requestFocus = autoFocus && interactionEnabled && expanded && progress > .96f,
            enabled = interactionEnabled && expanded && progress > .96f,
            onSubmit = onSubmitQuery,
        )
        if (hasFilters) Box(
            Modifier.then(
                if (inlineFilters) Modifier.offset(x = 0.dp, y = filterTop).fillMaxWidth()
                    .padding(start = filterLeft, end = fieldMargin).height(fieldHeight)
                else Modifier.offset(y = filterTop).fillMaxWidth(),
            ).searchContentMotion(contentAlpha),
            contentAlignment = if (inlineFilters) Alignment.CenterStart else Alignment.TopStart,
        ) {
            CompositionLocalProvider(LocalToolbarBackdrop provides foregroundBackdrop) { filterContent() }
        }
        // One fixed circle moves between the two anchors; it never stretches or fuses.
        // Render it last so both its background and icon stay above every card.
        val buttonMotion = searchPhase(progress, 0f, 1f)
        val transitionBlur = sin(PI.toFloat() * progress).coerceAtLeast(0f)
        val buttonLeft = sourceLeft + (targetLeft - sourceLeft) * buttonMotion
        val buttonTop = sourceTop + (targetTop - sourceTop) * buttonMotion
        // Draw the elevation at the overlay root, above the field and below the button.
        // The glass button records its own layer and can swallow a child shadow; a
        // sibling canvas keeps the falloff on screen exactly like the navigation bar.
        if (navigationStyle != NavigationStyle.SMOOTH.preferenceValue) SearchButtonShadow(buttonLeft, buttonTop, buttonSize, dark)
        SearchRoundButton(
            backdrop = foregroundBackdrop, size = buttonSize, primary = primaryButton, navigationStyle = navigationStyle,
            miuixBackdrop = if (navigationStyle == NavigationStyle.HYPER_OS.preferenceValue && config.material == SearchMaterial.FOLLOW_GLOBAL) {
                rememberMiuixBackdropFromKyant(foregroundBackdrop)
            } else null,
            useSearchMaterial = config.material != SearchMaterial.FOLLOW_GLOBAL,
            forceSoftSurface = LocalAdvancedMaterialEnabled.current,
            drawShadow = false,
            closeProgress = searchPhase(progress, .15f, .85f),
            motionAlpha = 1f - .25f * transitionBlur,
            motionBlur = (transitionBlur * 4f).dp,
            modifier = Modifier.offset(buttonLeft, buttonTop),
            enabled = interactionEnabled && expanded, onClick = onDismiss,
        )
    }
}

@Composable
private fun SearchSuggestionSection(
    suggestions: List<String>,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(
            tr("search_suggestion_title", "搜索建议"),
            modifier = Modifier.padding(start = 20.dp, end = 16.dp, bottom = 4.dp),
            style = MiuixTheme.textStyles.footnote1,
            color = colors.onSurfaceVariantSummary,
        )
        suggestions.take(8).forEach { term ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = enabled) { onSelect(term) }
                    .padding(start = 20.dp, end = 16.dp, top = 9.dp, bottom = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    MiuixIcons.Symbol.Search.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = colors.onSurfaceVariantSummary.copy(alpha = if (enabled) .8f else .38f),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    term,
                    modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurface.copy(alpha = if (enabled) 1f else .38f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SearchHistorySection(
    history: List<String>,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
    onClear: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                tr("search_history_title", "搜索历史"),
                modifier = Modifier.weight(1f),
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
            )
            Text(
                tr("clear", "清空"),
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = enabled, onClick = onClear)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = colors.primary.copy(alpha = if (enabled) 1f else .38f),
            )
        }
        history.forEach { term ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = enabled) { onSelect(term) }
                    .padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    MiuixIcons.Symbol.Search.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = colors.onSurfaceVariantSummary.copy(alpha = if (enabled) .8f else .38f),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    term,
                    modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurface.copy(alpha = if (enabled) 1f else .38f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                top.yukonga.miuix.kmp.basic.IconButton(
                    onClick = { onRemove(term) },
                    enabled = enabled,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        MiuixIcons.Symbol.Close1.toImageVector(),
                        contentDescription = tr("remove", "移除"),
                        modifier = Modifier.size(16.dp),
                        tint = colors.onSurfaceVariantSummary.copy(alpha = if (enabled) .75f else .38f),
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchResultPreference(result: HomeSearchResult, enabled: Boolean, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(start = 20.dp, top = 16.dp, end = 20.dp, bottom = 14.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            if (result.artwork.isNotBlank()) Artwork(result.artwork, Modifier.padding(end = 12.dp).size(44.dp), cornerRadius = ListArtworkCornerRadius)
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    result.title,
                    style = MiuixTheme.textStyles.body1,
                    color = colors.onSurface.copy(alpha = if (enabled) 1f else .38f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (result.description.isNotBlank() || result.showVipBadge) {
                    Row(
                        modifier = Modifier.padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (result.showVipBadge) {
                            SongVipBadge(colors.primary.copy(alpha = if (enabled) 1f else .38f))
                        }
                        if (result.description.isNotBlank()) {
                            Text(
                                result.description,
                                style = MiuixTheme.textStyles.body2,
                                color = colors.onSurfaceVariantSummary.copy(alpha = if (enabled) 1f else .38f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            result.onMore?.let { openMore ->
                top.yukonga.miuix.kmp.basic.IconButton(
                    onClick = openMore,
                    enabled = enabled,
                    modifier = Modifier.size(36.dp),
                ) {
                    androidx.compose.foundation.Image(
                        imageVector = AuraMoreHorizontalIcon,
                        contentDescription = tr("more", "更多"),
                        modifier = Modifier.size(20.dp),
                        colorFilter = ColorFilter.tint(colors.onSurfaceVariantSummary.copy(alpha = if (enabled) 1f else .38f)),
                    )
                }
            }
            result.iconRes?.let { resource ->
                androidx.compose.foundation.Image(
                    painter = painterResource(resource),
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                    colorFilter = ColorFilter.tint(colors.primary.copy(alpha = if (enabled) 1f else .38f)),
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                result.scopes,
                modifier = Modifier.weight(1f),
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary.copy(alpha = if (enabled) 1f else .38f),
            )
            androidx.compose.foundation.Image(
                imageVector = MiuixIcons.Symbol.ChevronForward.toImageVector(),
                contentDescription = null,
                modifier = Modifier.padding(start = 12.dp).size(18.dp),
                colorFilter = ColorFilter.tint(colors.onSurfaceVariantSummary.copy(alpha = if (enabled) 1f else .38f)),
            )
        }
    }
}

private fun Modifier.searchContentMotion(alpha: Float): Modifier =
    graphicsLayer { this.alpha = alpha; translationY = (1f - alpha) * 18.dp.toPx() }
        .contentBlur(((1f - alpha) * 6f).dp)

/** A real soft halo behind the action button. Compose's shadow is sometimes lost
 * inside the glass save-layer, so this paints the falloff explicitly in the
 * padded layer that already exists for unbounded blur. */
/** Gives the HyperOS/glass icon button the same padded, non-clipped shadow
 * stage as the regular search surface. */
@Composable
private fun SearchActionShadowHost(
    size: Dp,
    dark: Boolean,
    modifier: Modifier,
    drawShadow: Boolean = true,
    content: @Composable (Modifier) -> Unit,
) {
    val shadow = if (drawShadow) {
        Modifier.shadow(
            elevation = 16.dp,
            shape = CircleShape,
            clip = false,
            ambientColor = Color.Black.copy(alpha = if (dark) .42f else .20f),
            spotColor = Color.Black.copy(alpha = if (dark) .52f else .28f),
        )
    } else Modifier
    Box(modifier.requiredSize(size).then(shadow), contentAlignment = Alignment.Center) {
        content(Modifier.matchParentSize())
    }
}

/**
 * Bottom-bar-style elevation for the circular search / close button.
 *
 * Uses the exact same tight recipe as the soft navigation bar: a 2dp circular
 * shadow on a real-size sibling. The previous radial canvas halo spread far
 * beyond the button and read as a dirty grey cloud, especially over the dimmed
 * search backdrop.
 */
@Composable
internal fun SearchOrbElevation(
    left: Dp,
    top: Dp,
    size: Dp,
    dark: Boolean,
    elevation: Dp = 6.dp,
) {
    val shadowColor = Color.Black.copy(alpha = if (dark) .16f else .075f)
    val density = LocalDensity.current
    val blurPx = with(density) { (elevation * 0.52f).toPx() }
    val buttonRadiusPx = with(density) { size.toPx() / 2f }
    val offsetY = with(density) { 1.dp.toPx() }
    // A slightly larger sibling gives the falloff room to breathe; drawing it on a
    // button-sized node clips the outer edge back into a hard circle.
    val padding = (elevation * 0.9f) + 2.dp
    Box(
        Modifier
            .offset(x = left - padding, y = top - padding)
            .size(size + padding * 2)
            // Compose's coloured elevation can leave a rectangular layer edge on some
            // devices. Paint a tight circular falloff instead: it hugs the button and
            // cannot spread into the dirty cloud seen in the screenshots.
            .drawBehind {
                val c = center + Offset(0f, offsetY)
                val outer = buttonRadiusPx + blurPx
                drawCircle(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0f to shadowColor,
                            0.86f to shadowColor,
                            1f to Color.Transparent,
                        ),
                        center = c,
                        radius = outer,
                    ),
                    radius = outer,
                    center = c,
                )
            },
    )
}

/** Bottom-bar-style floating shadow, painted as a sibling above the field. */
@Composable
private fun SearchButtonShadow(left: Dp, top: Dp, size: Dp, dark: Boolean) {
    // Slightly tighter than the home orb: this sits over a dimmed backdrop.
    SearchOrbElevation(left = left, top = top, size = size, dark = dark, elevation = 4.dp)
}

/** Fixed square measurement and one circular surface for every search/close action. */
@Composable
internal fun SearchRoundButton(
    backdrop: Backdrop,
    size: Dp,
    primary: Boolean,
    closeProgress: Float,
    navigationStyle: String,
    icon: ImageVector? = null,
    iconRes: Int? = null,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    motionAlpha: Float = 1f,
    motionBlur: Dp = 0.dp,
    miuixBackdrop: MiuixBackdrop? = null,
    useSearchMaterial: Boolean = false,
    forceSoftSurface: Boolean = false,
    drawShadow: Boolean = true,
    onClick: () -> Unit,
) {
    if (!forceSoftSurface && !useSearchMaterial && navigationStyle == NavigationStyle.SMOOTH.preferenceValue) {
        // 流畅材质：纯色半透明圆钮，不做实时模糊采样、不做阴影/内晕光/图标模糊。
        val scheme = MiuixTheme.colorScheme
        val branchDark = scheme.surface.luminance() < .5f
        val fill = when {
            primary -> scheme.primary.copy(alpha = .88f)
            branchDark -> Color(0xFF1E1E1E).copy(alpha = .86f)
            else -> Color(0xFFF7F7F7).copy(alpha = .90f)
        }
        val ink = if (primary) scheme.onPrimary else scheme.onSurface
        Box(
            modifier
                .requiredSize(size)
                .graphicsLayer { alpha = motionAlpha }
                .clip(CircleShape)
                .background(fill, CircleShape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = enabled,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (iconRes != null) {
                androidx.compose.foundation.Image(
                    painterResource(iconRes), tr("next_track", "下一曲"),
                    Modifier.size(24.dp).graphicsLayer { alpha = 1f - closeProgress },
                    colorFilter = ColorFilter.tint(ink),
                )
            } else {
                Icon(
                    icon ?: MiuixIcons.Symbol.Search.toImageVector(),
                    if (closeProgress < .5f) tr("category_search_open", "搜索音乐") else null,
                    Modifier.size(24.dp).graphicsLayer { alpha = 1f - closeProgress }, tint = ink,
                )
            }
            Icon(
                MiuixIcons.Symbol.Close1.toImageVector(),
                if (closeProgress >= .5f) tr("category_search_close", "关闭搜索") else null,
                Modifier.size(24.dp).graphicsLayer { alpha = closeProgress }, tint = ink,
            )
        }
        return
    }
    if (!forceSoftSurface && !useSearchMaterial && navigationStyle == NavigationStyle.HYPER_OS.preferenceValue) {
        val hostDark = MiuixTheme.colorScheme.surface.luminance() < .5f
        SearchActionShadowHost(size, hostDark, modifier, drawShadow) { buttonModifier ->
            HyperOsGlassSearchButton(
                backdrop = miuixBackdrop,
                size = size,
                closeProgress = closeProgress,
                modifier = buttonModifier,
                enabled = enabled,
                motionAlpha = motionAlpha,
                motionBlur = motionBlur,
                onClick = onClick,
            )
        }
        return
    }
    val chromeStyle = resolveBottomBarChromeUiStyle(navigationStyle)
    val branchDark = MiuixTheme.colorScheme.surface.luminance() < .5f
    if (!forceSoftSurface && !useSearchMaterial && iconRes == null && chromeStyle == AppUiStyle.ONE) {
        SearchActionShadowHost(size, branchDark, modifier, drawShadow) { buttonModifier ->
            OneUiSearchButton(
                size = size,
                primary = primary,
                closeProgress = closeProgress,
                icon = icon,
                modifier = buttonModifier,
                enabled = enabled,
                motionAlpha = motionAlpha,
                onClick = onClick,
            )
        }
        return
    }
    if (!forceSoftSurface && !useSearchMaterial && iconRes == null && chromeStyle == AppUiStyle.MATERIAL) {
        SearchActionShadowHost(size, branchDark, modifier, drawShadow) { buttonModifier ->
            MaterialExpressiveSearchButton(
                size = size,
                primary = primary,
                closeProgress = closeProgress,
                icon = icon,
                modifier = buttonModifier,
                enabled = enabled,
                motionAlpha = motionAlpha,
                onClick = onClick,
            )
        }
        return
    }
    val material = rememberModuleNavigationMaterial(navigationStyle)
    val dark = MiuixTheme.colorScheme.surface.luminance() < .5f
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val press by animateFloatAsState(if (pressed) 1f else 0f, tween(120), label = "searchActionHighlight")
    val style = NavigationStyle.fromPreference(navigationStyle)
    val highlightAlpha = material.light(when (style.layoutStyle) {
        NavigationStyle.LIQUID_GLASS -> Highlight.Default.alpha
        NavigationStyle.HARMONY_OS_FLOATING -> (if (dark) .78f else .96f) * (.72f + .28f * press)
        NavigationStyle.HYPER_OS_FLOATING -> if (dark) .78f else .96f
        else -> .70f
    })
    val scope = rememberCoroutineScope()
    val drag = remember(scope) {
        DampedDragAnimation(scope, 0f, -1f..1f, .001f, 1f, 1.1f,
            onDragStopped = { animateToValue(0f) },
            onDrag = { size, amount -> updateValue((targetValue + amount.x / size.width.coerceAtLeast(1)).coerceIn(-1f, 1f)) })
    }
    val highlight = remember(scope) { InteractiveHighlight(scope) { size, offset ->
        Offset(offset.x.coerceIn(0f, size.width), offset.y.coerceIn(0f, size.height))
    } }
    val liquid = style == NavigationStyle.LIQUID_GLASS
    val harmony = style == NavigationStyle.HARMONY_OS_FLOATING
    val floating = harmony || style.layoutStyle == NavigationStyle.HYPER_OS_FLOATING
    val useEffects = LocalAdvancedMaterialEnabled.current && isRuntimeShaderSupported()
    // Match CustomNavigation's container, including the material preference multipliers.
    // Search fields/cards deliberately keep their own searchGlass recipe.
    val baseTint = when {
        primary -> MiuixTheme.colorScheme.primary.copy(alpha = if (useEffects) .42f else 1f)
        !useEffects -> if (dark) Color(0xFF242424) else Color(0xFFF5F5F5)
        liquid -> (if (dark) Color(0xFF121212) else Color(0xFFFAFAFA)).copy(alpha = .4f)
        else -> (if (dark) Color.Black else Color(0xFFF5F5F5))
            .copy(alpha = if (harmony) { if (dark) .36f else .48f } else { if (dark) .30f else .42f })
    }
    val couiChrome = LocalCouiChromeBackdrop.current != null && android.os.Build.VERSION.SDK_INT >= 34
    val surfaceTransform: GraphicsLayerScope.() -> Unit = {
        scaleX = drag.scaleX
        scaleY = drag.scaleY
        translationX = drag.value * 5.dp.toPx()
    }
    @Composable
    fun buttonSurface(glassBackdrop: Backdrop): Modifier = if (couiChrome) {
        Modifier.couiChromeSurface(CircleShape, dark, interactive = true)
    } else if (forceSoftSurface && LocalAdvancedMaterialEnabled.current && isRuntimeShaderSupported()) {
        Modifier.graphicsLayer(surfaceTransform).searchGlass(
            backdrop, CircleShape,
            if (primary) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.surfaceContainer,
            navigationStyle, material, dark,
            LocalAppInterfaceStyle.current == AppInterfaceStyle.COLOR,
            shadow = null,
        )
    } else if (useSearchMaterial) {
        Modifier.graphicsLayer(surfaceTransform).searchGlass(
            backdrop, CircleShape, MiuixTheme.colorScheme.surfaceContainer, navigationStyle, material, dark,
            LocalAppInterfaceStyle.current == AppInterfaceStyle.COLOR,
            shadow = if (drawShadow) {
                { SearchMaterialTokens.shadow(SearchMaterialTokens.Button, dark) }
            } else {
                null
            },
        )
    } else if (useEffects) Modifier.drawLiquidGlassBackdrop(
        backdrop = glassBackdrop, shape = { CircleShape },
        followAppGlassMaterial = false,
        useMochi = style.followsLiquidGlassVersion,
        effects = {
            vibrancy()
            val baseBlur = if (liquid) 3f * 8f / 18f else 18f * if (harmony) .29f else .24f
            blur(baseBlur.dp.toPx() * material.blur / 100f)
            val boost = if (harmony) 1f + .3f * press * material.pressBoost / 100f else 1f
            lens((if (liquid) 24.dp else 16.dp).toPx() * boost * material.thickness / 100f,
                (if (liquid) 24.dp else 32.dp).toPx() * boost * material.refraction / 100f,
                depthEffect = !liquid, chromaticAberration = material.dispersion ?: false)
        },
        highlight = { Highlight.Default.copy(alpha = highlightAlpha) },
        shadow = if (drawShadow) ({ Shadow.Default }) else null, innerShadow = null,
        layerBlock = surfaceTransform,
        onDrawSurface = { drawRect(baseTint.copy(alpha = material.alpha(baseTint.alpha))) },
    ) else Modifier.background(baseTint, CircleShape)
    // The explicit halo above is the single source of the button shadow. Keeping a
    // second Modifier.shadow here produced an almost invisible rectangular edge.
    val outerShadow = Modifier
    val iconColor = if (primary) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface
    val iconBlur = sin(PI.toFloat() * closeProgress).coerceAtLeast(0f) * 5f
    // Unbounded blur still records its input within the layer's rectangular bounds.
    // Reserve space BEFORE that recording for Shadow.Default (24dp blur, 4dp offset)
    // and the animated blur. Keep the measured anchor and interactive circle unchanged.
    val shadowSpace = 64.dp
    // Draw a real circular elevation on the measured 48-52dp node. Applying
    // Modifier.shadow to the padded/blurred layer turns its square bounds into
    // a large rectangular smear, which was the visible bug on the home bar.
    val buttonShadow = if (drawShadow) {
        Modifier.shadow(
            elevation = 16.dp,
            shape = CircleShape,
            clip = false,
            ambientColor = Color.Black.copy(alpha = if (dark) .42f else .20f),
            spotColor = Color.Black.copy(alpha = if (dark) .52f else .28f),
        )
    } else Modifier
    Box(modifier.requiredSize(size).then(buttonShadow)) {
        val glassBackdrop = if (!useSearchMaterial && liquid && usesMochiGlass(followAppGlassMaterial = false)) {
            NavigationBlurredBackdrop(backdrop, material.blur, size, size, Modifier.matchParentSize())
        } else backdrop
        Box(
            Modifier.matchParentSize().wrapContentSize(Alignment.Center, unbounded = true)
                .requiredSize(size + shadowSpace * 2)
                .graphicsLayer { alpha = motionAlpha }
                .contentBlur(motionBlur, edgeTreatment = BlurredEdgeTreatment.Unbounded)
                .padding(shadowSpace)
                .then(outerShadow).then(buttonSurface(glassBackdrop))
                .clip(CircleShape).then(drag.modifier).then(highlight.gestureModifier).then(highlight.modifier)
                .clickable(enabled = enabled, interactionSource = interactions, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (iconRes != null) {
                androidx.compose.foundation.Image(painterResource(iconRes), tr("next_track", "下一曲"),
                    Modifier.size(24.dp).graphicsLayer { alpha = 1f - closeProgress }.contentBlur(iconBlur.dp),
                    colorFilter = ColorFilter.tint(iconColor))
            } else {
                Icon(icon ?: MiuixIcons.Symbol.Search.toImageVector(), if (closeProgress < .5f) tr("category_search_open", "搜索音乐") else null,
                    Modifier.size(24.dp).graphicsLayer { alpha = 1f - closeProgress }.contentBlur(iconBlur.dp), tint = iconColor)
            }
            Icon(MiuixIcons.Symbol.Close1.toImageVector(), if (closeProgress >= .5f) tr("category_search_close", "关闭搜索") else null,
                Modifier.size(24.dp).graphicsLayer { alpha = closeProgress }.contentBlur(iconBlur.dp), tint = iconColor)
        }
    }
}

@Composable
private fun Modifier.searchGlass(
    backdrop: Backdrop,
    shape: Shape,
    surfaceColor: Color,
    navigationStyle: String,
    material: NavigationMaterial,
    dark: Boolean,
    colorStyle: Boolean,
    shadow: (() -> Shadow?)? = { SearchMaterialTokens.shadow(SearchMaterialTokens.Card, dark) },
): Modifier {
    // 流畅材质：纯色半透明表面，无实时模糊采样、无阴影/内晕光。
    if (navigationStyle == NavigationStyle.SMOOTH.preferenceValue) {
        return background(surfaceColor.copy(alpha = if (dark) .86f else .90f), shape)
    }
    if (LocalAdvancedMaterialEnabled.current && isRuntimeShaderSupported()) {
        return softGlassSurface(
            backdrop = backdrop,
            shape = shape,
            fill = surfaceColor,
            dark = dark,
            navigationMaterial = material,
            shadow = shadow,
        )
    }
    Modifier.aliveAwareGlassSurface(backdrop, shape, surfaceColor)?.let { return it }
    if (usesHyperGlass()) return hyperGlassSurface(backdrop, shape)
    if (usesSoftGlass()) return softGlassSurface(backdrop, shape, fill = surfaceColor, dark = dark)
    if (navigationStyle == "material") {
        val tone = if (dark) Color(0xFF282430) else Color(0xFFECE6F0)
        return shadow(6.dp, shape, clip = false, ambientColor = Color.Black.copy(alpha = if (dark) .4f else .15f), spotColor = Color.Black.copy(alpha = if (dark) .4f else .15f))
            .background(tone, shape)
    }
    if (!LocalAdvancedMaterialEnabled.current) {
        val solidTone = if (dark) Color(0xFF242424) else Color(0xFFF5F5F5)
        return background(solidTone, shape)
    }
    val spec = resolveFloatingGlassMaterialSpec(navigationStyle, material, dark, colorStyle)
    val tint = surfaceColor.copy(alpha = spec.surfaceAlpha)
    return if (isRuntimeShaderSupported()) drawLiquidGlassBackdrop(
        backdrop = backdrop, shape = { shape },
        effects = {
            vibrancy()
            blur(spec.blurRadius.toPx())
            lens(
                spec.refractionHeight.toPx(),
                spec.refractionAmount.toPx(),
                depthEffect = spec.depthEffect,
                chromaticAberration = spec.chromaticAberration,
            )
        },
        highlight = { Highlight.Default.copy(alpha = spec.highlightAlpha) },
        shadow = { Shadow.Default.copy(radius = 8.dp, alpha = .12f) }, innerShadow = null,
        onDrawSurface = { drawRect(tint) },
    ) else background(tint, shape)
}

@Composable
private fun SearchGlassCard(
    backdrop: Backdrop,
    navigationStyle: String,
    material: NavigationMaterial,
    dark: Boolean,
    colorStyle: Boolean,
    plain: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val smoothCard = navigationStyle == NavigationStyle.SMOOTH.preferenceValue
    if (plain) {
        val shape = RoundedCornerShape(18.dp)
        Card(
            modifier = Modifier.fillMaxWidth()
                .then(if (smoothCard) Modifier else Modifier.materialSurfaceShadow(
                    shape,
                    SearchMaterialTokens.shadow(SearchMaterialTokens.Card, dark),
                    material.shadowScale(),
                ))
                .border(0.8.dp, MiuixTheme.colorScheme.outline.copy(alpha = .12f), shape),
            cornerRadius = 18.dp,
            colors = CardDefaults.defaultColors(
                color = MiuixTheme.colorScheme.surfaceContainer.copy(alpha = if (dark) .86f else .92f),
            ),
            content = content,
        )
        return
    }
    val useUiStyle = !LocalAdvancedMaterialEnabled.current && !usesHyperGlass() && !usesSoftGlass()
    if (useUiStyle && (navigationStyle == "one" || LocalAppUiStyle.current == AppUiStyle.ONE)) {
        val palette = rememberActiveOneUiPalette()
        val oneShape = RoundedCornerShape(OneUiCardRadius)
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (smoothCard) Modifier else Modifier.materialSurfaceShadow(
                    oneShape,
                    SearchMaterialTokens.shadow(SearchMaterialTokens.Card, dark),
                    material.shadowScale(),
                ))
                .border(BorderStroke(0.75.dp, Color(palette.divider)), oneShape),
            cornerRadius = OneUiCardRadius,
            colors = CardDefaults.defaultColors(color = Color(palette.card)),
            content = content,
        )
        return
    }
    if (useUiStyle && (navigationStyle == "material" || LocalAppUiStyle.current == AppUiStyle.MATERIAL)) {
        val scheme = rememberActiveExpressiveScheme()
        val m3Shape = RoundedCornerShape(24.dp)
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (smoothCard) Modifier else Modifier.materialSurfaceShadow(
                    m3Shape,
                    SearchMaterialTokens.shadow(SearchMaterialTokens.Card, dark),
                    material.shadowScale(),
                ))
                .border(BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = .28f)), m3Shape),
            cornerRadius = 24.dp,
            colors = CardDefaults.defaultColors(color = scheme.surfaceContainerLow),
            content = content,
        )
        return
    }
    val shape = RoundedCornerShape(22.5.dp)
    val scope = rememberCoroutineScope()
    val highlight = remember(scope) { InteractiveHighlight(scope) { size, offset ->
        Offset(offset.x.coerceIn(0f, size.width), offset.y.coerceIn(0f, size.height))
    } }
    val surface = MiuixTheme.colorScheme.surfaceContainer
    Card(modifier = Modifier.fillMaxWidth()
        .then(if (smoothCard) Modifier else Modifier.materialSurfaceShadow(
            shape,
            SearchMaterialTokens.shadow(SearchMaterialTokens.Card, dark),
            material.shadowScale(),
        ))
        .searchGlass(backdrop, shape, surface, navigationStyle, material, dark, colorStyle, shadow = null)
        .clip(shape).then(highlight.gestureModifier).then(highlight.modifier),
        cornerRadius = 22.5.dp, colors = CardDefaults.defaultColors(color = Color.Transparent), content = content)
}

private const val SearchHeaderFadeShader = """
uniform shader content;
uniform float height;
uniform float fadeHeight;
half4 main(float2 coord) {
    return content.eval(coord) * half(smoothstep(height, height - fadeHeight, coord.y));
}
"""

internal fun searchPhase(value: Float, start: Float, end: Float): Float {
    val t = ((value - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}
