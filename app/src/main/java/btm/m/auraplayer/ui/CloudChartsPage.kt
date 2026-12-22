// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.R
import btm.m.auraplayer.data.NeteaseChartCatalog
import btm.m.auraplayer.data.NeteaseChartGroup
import btm.m.auraplayer.data.NeteaseChartItem
import btm.m.auraplayer.data.NeteaseChartTrackPreview
import btm.m.auraplayer.data.KugouChart
import btm.m.auraplayer.data.QqChart
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.effects.blur as backdropBlur
import com.kyant.backdrop.effects.vibrancy
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun chartGroupTitle(group: NeteaseChartGroup): String = when (group) {
    NeteaseChartGroup.FEATURED -> tr("charts_group_featured", "精选榜")
    NeteaseChartGroup.GENRE -> tr("charts_group_genre", "曲风榜")
    NeteaseChartGroup.GLOBAL -> tr("charts_group_global", "全球榜")
    NeteaseChartGroup.LANGUAGE -> tr("charts_group_language", "语种榜")
}

@Composable
internal fun qqChartGroupTitle(title: String): String = when (title) {
    "巅峰榜" -> tr("qq_charts_peak", "巅峰榜")
    "地区榜" -> tr("qq_charts_regional", "地区榜")
    "特色榜" -> tr("qq_charts_featured", "特色榜")
    "全球榜" -> tr("charts_group_global", "全球榜")
    else -> title
}

@Composable
internal fun chartItemTitle(item: NeteaseChartItem): String =
    tr(item.spec.titleKey, item.spec.defaultTitle)

@Composable
private fun chartFrequencyText(raw: String): String = when (raw.trim()) {
    "实时热门" -> tr("chart_freq_realtime_hot", "实时热门")
    "实时更新" -> tr("chart_freq_realtime", "实时更新")
    else -> raw.trim()
}


internal data class CloudChartCard(
    val stableKey: String,
    val title: String,
    val artwork: String,
    val updateFrequency: String,
    val tracks: List<NeteaseChartTrackPreview>,
    val accentHex: Long,
    val open: () -> Unit,
    val play: () -> Unit,
    val styleBadge: String = "",
    val topSongArtwork: String = "",
    val usesTopSongCover: Boolean = false,
)

@Composable
internal fun NeteaseChartItem.toChartCard(model: AuraViewModel): CloudChartCard {
    val title = chartItemTitle(this)
    return CloudChartCard(
        stableKey, title, artwork, updateFrequency.ifBlank { spec.defaultFrequency }, tracks, spec.accentHex,
        open = { model.openCloudChart(this, title) }, play = { model.playCloudChart(this, title) },
        styleBadge = spec.styleBadge, topSongArtwork = topSongArtwork,
        usesTopSongCover = NeteaseChartCatalog.usesTopSongCoverCard(spec),
    )
}

internal fun QqChart.toChartCard(model: AuraViewModel) = CloudChartCard(
    playlist.id.toString(), playlist.name, playlist.artwork, frequency, tracks, accentHex,
    open = { model.openQqChart(this) }, play = { model.playQqChart(this) },
)

internal fun KugouChart.toChartCard(model: AuraViewModel) = CloudChartCard(
    id, name, artwork, updateText, tracks, 0xFF269C74,
    open = { model.openKugouChart(this) }, play = { model.playKugouChart(this) },
)

private data class CloudChartGroup(
    val key: String,
    val title: String,
    val charts: List<CloudChartCard>,
    val featured: Boolean = false,
)

@Composable
internal fun CloudHomeChartsRow(
    charts: List<CloudChartCard>,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    bannerTheme: HomeBannerTheme? = null,
    isBlurBg: Boolean = false,
) {
    LazyRow(
        contentPadding = contentPadding,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(charts, key = { it.stableKey }) { chart ->
            CloudHomeChartCard(
                chart = chart,
                bannerTheme = bannerTheme,
                isBlurBg = isBlurBg,
            )
        }
    }
}

@Composable
private fun CloudHomeChartCard(
    chart: CloudChartCard,
    bannerTheme: HomeBannerTheme? = null,
    isBlurBg: Boolean = false,
) {
    val title = chart.title
    val frequency = chartFrequencyText(chart.updateFrequency)
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val customTheme = bannerTheme?.takeIf { it.isCustom }
    val artworkTheme = if (customTheme == null && chart.artwork.isNotBlank()) {
        rememberHomeBannerTheme(chart.artwork).takeIf { it.isCustom }
    } else null
    val accentColor = customTheme?.accent
        ?: artworkTheme?.accent
        ?: Color(chart.accentHex)
    val baseSurface = when {
        customTheme != null -> if (isBlurBg) {
            customTheme.cardContainer.copy(alpha = if (dark) 0.72f else 0.78f)
        } else {
            customTheme.cardContainer
        }
        LocalAppUiStyle.current == AppUiStyle.MATERIAL -> rememberActiveExpressiveScheme().surfaceContainerLow
        LocalAppUiStyle.current == AppUiStyle.ONE -> Color(rememberActiveOneUiPalette().card)
        else -> MiuixTheme.colorScheme.surfaceContainer
    }
    val tintedSurface = if (customTheme != null) {
        baseSurface
    } else {
        lerp(baseSurface, accentColor, if (dark) 0.09f else 0.055f)
    }
    val playBg = customTheme?.accent ?: accentColor
    val playFg = customTheme?.onAccent ?: if (playBg.luminance() > 0.56f) Color.Black else Color.White
    val summaryColor = customTheme?.mutedInk ?: MiuixTheme.colorScheme.onSurfaceVariantSummary
    val rankMuted = summaryColor.copy(alpha = 0.72f)

    val seamlessSource = rememberSeamlessCardSource(
        cornerRadius = 22.dp,
        containerColor = tintedSurface,
    )
    SeamlessCard(
        modifier = Modifier.width(264.dp).then(seamlessSource?.modifier ?: Modifier),
        cornerRadius = 22.dp,
        insideMargin = PaddingValues(13.dp),
        colors = CardDefaults.defaultColors(color = tintedSurface),
        showIndication = true,
        onClick = { seamlessSource.runClick(chart.open) },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            CloudChartArtwork(
                chart = chart,
                title = title,
                artworkUri = chart.artwork,
                modifier = Modifier.size(56.dp),
                cornerRadius = 14.dp,
                showEditorialOverlay = false,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = title,
                    color = MiuixTheme.colorScheme.onSurface,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (frequency.isNotBlank()) {
                    Text(
                        text = frequency,
                        color = summaryColor,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .height(30.dp)
                    .clip(CircleShape)
                    .background(playBg)
                    .clickable(onClick = chart.play),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_player_play),
                    contentDescription = tr("play", "播放"),
                    modifier = Modifier.size(12.dp),
                    colorFilter = ColorFilter.tint(playFg),
                )
            }
        }
        Spacer(Modifier.height(11.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (chart.tracks.isNotEmpty()) {
                chart.tracks.take(3).forEachIndexed { idx, track ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${idx + 1}",
                            modifier = Modifier.width(14.dp),
                            color = if (idx == 0) accentColor else rankMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = track.title,
                            modifier = Modifier.weight(1f, fill = false),
                            color = MiuixTheme.colorScheme.onSurface,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (track.artist.isNotBlank()) {
                            Text(
                                text = "· ${track.artist}",
                                color = summaryColor,
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            } else {
                repeat(3) { idx ->
                    val barFraction = when (idx) {
                        0 -> 0.86f
                        1 -> 0.72f
                        else -> 0.60f
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${idx + 1}",
                            modifier = Modifier.width(14.dp),
                            color = if (idx == 0) accentColor.copy(alpha = 0.75f) else rankMuted.copy(alpha = 0.5f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Box(
                            Modifier
                                .fillMaxWidth(barFraction)
                                .height(10.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(MiuixTheme.colorScheme.onSurface.copy(alpha = if (dark) 0.09f else 0.065f)),
                        )
                    }
                }
            }
        }
    }
}


@Composable
internal fun CloudChartsPage(
    model: AuraViewModel,
    padding: PaddingValues,
    selectedTab: Int,
    isQq: Boolean = false,
    isKugou: Boolean = false,
) {
    val qqGroups = model.qqCharts
    val groups = when {
        isKugou -> listOf(
            CloudChartGroup("kugou_0", tr("charts", "排行榜"), model.kugouCharts.map { it.toChartCard(model) }, featured = true),
        )
        isQq -> qqGroups.mapIndexed { index, group ->
            CloudChartGroup("qq_$index", qqChartGroupTitle(group.title), group.charts.map { it.toChartCard(model) }, featured = index == 0)
        }
        else -> NeteaseChartGroup.entries.map { group ->
            val charts = model.cloudChartsByGroup[group] ?: NeteaseChartCatalog.specsByGroup[group].orEmpty().map { NeteaseChartItem(it) }
            CloudChartGroup(group.name, chartGroupTitle(group), charts.map { it.toChartCard(model) }, group == NeteaseChartGroup.FEATURED)
        }
    }
    val failed = when {
        isKugou -> model.kugouChartsFailed
        isQq -> model.qqChartsFailed
        else -> model.cloudChartsFailed
    }
    val loading = when {
        isKugou -> model.kugouChartsLoading
        isQq -> model.qqChartsLoading
        else -> model.cloudChartsLoading
    }
    val userId = when {
        isKugou -> model.kugouAccount?.userId
        isQq -> model.qqAccount?.userId
        else -> model.account?.userId
    }
    fun refresh(force: Boolean) {
        when {
            isKugou -> model.refreshKugouCharts(force)
            isQq -> model.refreshQqCharts(force)
            else -> model.refreshCloudCharts(force)
        }
    }
    LaunchedEffect(isQq, isKugou, userId, model.app.qqEndpoint) { refresh(false) }

    val pullToRefreshState = rememberPullToRefreshState()
    var isRefreshing by remember { mutableStateOf(false) }
    LaunchedEffect(isRefreshing) {
        if (!isRefreshing) return@LaunchedEffect
        val start = System.currentTimeMillis()
        try {
            refresh(true)
            snapshotFlow { loading }.first { !it }
            val elapsed = System.currentTimeMillis() - start
            if (elapsed < 320L) delay(320L - elapsed)
        } finally {
            isRefreshing = false
        }
    }
    val visibleGroups = groups.getOrNull(selectedTab.coerceAtMost(groups.size) - 1)?.let { listOf(it) } ?: groups

    PullToRefresh(
        isRefreshing = isRefreshing,
        onRefresh = { isRefreshing = true },
        modifier = Modifier.fillMaxSize(),
        pullToRefreshState = pullToRefreshState,
        contentPadding = padding,
        topAppBarScrollBehavior = LocalPageScroll.current,
        color = MiuixTheme.colorScheme.primary,
        refreshTexts = listOf(
            tr("pull_to_refresh", "下拉刷新"),
            tr("release_to_refresh", "松开刷新"),
            tr("refreshing", "正在刷新…"),
            tr("refresh_completed", "刷新完成"),
        ),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val columns = if (maxWidth >= 640.dp) 3 else 2
            WheelLazyColumn(
                modifier = pageContentModifier(),
                contentPadding = padding,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (groups.isEmpty() && loading || failed && groups.none { group -> group.charts.any { it.artwork.isNotBlank() } }) {
                    item("charts_error") {
                        CloudPagingFooter(loading, failed) { refresh(true) }
                    }
                }
                visibleGroups.forEachIndexed { groupIndex, group ->
                    val charts = group.charts
                    item("header_${group.key}") {
                        CloudChartGroupHeader(
                            title = group.title,
                            count = charts.size,
                            topSpacing = if (groupIndex == 0) 2.dp else 8.dp,
                        )
                    }
                    if (group.featured) {
                        val flagship = charts.take(4)
                        val secondary = charts.drop(4)
                        items(flagship, key = { "flagship_${it.stableKey}" }) { chart ->
                            CloudChartFeaturedCard(chart = chart)
                        }
                        if (secondary.isNotEmpty()) {
                            val rows = secondary.chunked(columns)
                            items(rows.indices.toList(), key = { "featured_grid_$it" }) { rowIndex ->
                                CloudChartGridRow(
                                    items = rows[rowIndex],
                                    columns = columns,
                                )
                            }
                        }
                    } else {
                        val rows = charts.chunked(columns)
                        items(rows.indices.toList(), key = { "${group.key}_grid_$it" }) { rowIndex ->
                            CloudChartGridRow(
                                items = rows[rowIndex],
                                columns = columns,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudChartGroupHeader(
    title: String,
    count: Int,
    topSpacing: Dp = 0.dp,
) {
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val pillBg = when (LocalAppUiStyle.current) {
        AppUiStyle.MATERIAL -> rememberActiveExpressiveScheme().secondaryContainer
        AppUiStyle.ONE -> Color(rememberActiveOneUiPalette().chip)
        else -> MiuixTheme.colorScheme.primary.copy(alpha = if (dark) 0.18f else 0.11f)
    }
    val pillFg = when (LocalAppUiStyle.current) {
        AppUiStyle.MATERIAL -> rememberActiveExpressiveScheme().onSecondaryContainer
        AppUiStyle.ONE -> Color(rememberActiveOneUiPalette().onChip)
        else -> MiuixTheme.colorScheme.primary
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = topSpacing, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.title3,
            fontWeight = FontWeight.Bold,
            color = MiuixTheme.colorScheme.onSurface,
        )
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(pillBg)
                .padding(horizontal = 8.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "$count",
                color = pillFg,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun CloudChartFeaturedCard(
    chart: CloudChartCard,
) {
    val title = chart.title
    val frequency = chartFrequencyText(chart.updateFrequency)
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    // Do not extract a palette from every chart cover while scrolling; the API already
    // supplies a stable accent and this was the main source of chart-list jank.
    val accentColor = Color(chart.accentHex)
    val baseSurface = when (LocalAppUiStyle.current) {
        AppUiStyle.MATERIAL -> rememberActiveExpressiveScheme().surfaceContainerLow
        AppUiStyle.ONE -> Color(rememberActiveOneUiPalette().card)
        else -> MiuixTheme.colorScheme.surfaceContainer
    }
    val cardColor = lerp(baseSurface, accentColor, if (dark) 0.09f else 0.05f)
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary

    val seamlessSource = rememberSeamlessCardSource(
        cornerRadius = 22.dp,
        containerColor = cardColor,
    )
    SeamlessCard(
        modifier = Modifier.fillMaxWidth().then(seamlessSource?.modifier ?: Modifier),
        cornerRadius = 22.dp,
        insideMargin = PaddingValues(13.dp),
        colors = CardDefaults.defaultColors(color = cardColor),
        showIndication = true,
        onClick = { seamlessSource.runClick(chart.open) },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(13.dp),
        ) {
            Box(Modifier.size(84.dp)) {
                CloudChartArtwork(
                    chart = chart,
                    title = title,
                    artworkUri = chart.artwork,
                    modifier = Modifier.fillMaxSize(),
                    cornerRadius = 16.dp,
                    showEditorialOverlay = false,
                )
                val playShape = SmoothRoundedCornerShape(10.dp)
                // Static scrim instead of a nested backdrop blur: chart lists can have
                // dozens of cards and each extra sample layer shows up as scroll jank.
                val playBg = Modifier.background(Color.Black.copy(alpha = 0.42f), playShape)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(6.dp)
                        .size(28.dp)
                        .clip(playShape)
                        .then(playBg)
                        .clickable(onClick = chart.play),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_player_play),
                        contentDescription = tr("play", "播放"),
                        modifier = Modifier.size(11.dp),
                        colorFilter = ColorFilter.tint(Color.White),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = title,
                        modifier = Modifier.weight(1f, fill = false),
                        color = MiuixTheme.colorScheme.onSurface,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (frequency.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(accentColor.copy(alpha = if (dark) 0.22f else 0.13f))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = frequency,
                                color = if (dark) lerp(accentColor, Color.White, 0.35f) else accentColor,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (chart.tracks.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        chart.tracks.take(3).forEachIndexed { idx, track ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "${idx + 1}",
                                    modifier = Modifier.width(12.dp),
                                    color = if (idx == 0) accentColor else summaryColor.copy(alpha = 0.72f),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = if (track.artist.isNotBlank()) "${track.title} - ${track.artist}" else track.title,
                                    color = if (idx == 0) MiuixTheme.colorScheme.onSurface else summaryColor,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (idx == 0) FontWeight.Medium else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        text = tr("charts_open_hint", "点击查看完整榜单"),
                        color = summaryColor,
                        fontSize = 12.5.sp,
                        maxLines = 1,
                    )
                }
            }
            Image(
                imageVector = MiuixIcons.Symbol.ChevronForward.toImageVector(),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                colorFilter = ColorFilter.tint(summaryColor.copy(alpha = 0.65f)),
            )
        }
    }
}

@Composable
private fun CloudChartGridRow(
    items: List<CloudChartCard>,
    columns: Int,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items.forEach { chart ->
            CloudChartGridCard(
                chart = chart,

                modifier = Modifier.weight(1f),
            )
        }
        repeat((columns - items.size).coerceAtLeast(0)) {
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun CloudChartGridCard(
    chart: CloudChartCard,
    modifier: Modifier = Modifier,
) {
    val title = chart.title
    val frequency = chartFrequencyText(chart.updateFrequency)
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val accentColor = Color(chart.accentHex)
    val baseSurface = when (LocalAppUiStyle.current) {
        AppUiStyle.MATERIAL -> rememberActiveExpressiveScheme().surfaceContainerLow
        AppUiStyle.ONE -> Color(rememberActiveOneUiPalette().card)
        else -> MiuixTheme.colorScheme.surfaceContainer
    }
    val cardColor = lerp(baseSurface, accentColor, if (dark) 0.06f else 0.035f)
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val usesTopSongCover = chart.usesTopSongCover
    val coverUri = if (usesTopSongCover) {
        chart.topSongArtwork.ifBlank { chart.artwork }
    } else {
        chart.artwork
    }
    val firstTrack = chart.tracks.firstOrNull()
    val subtitle = when {
        firstTrack != null && firstTrack.artist.isNotBlank() -> "#1 ${firstTrack.title} · ${firstTrack.artist}"
        firstTrack != null -> "#1 ${firstTrack.title}"
        else -> frequency
    }

    val seamlessSource = rememberSeamlessCardSource(
        cornerRadius = 20.dp,
        containerColor = cardColor,
    )
    SeamlessCard(
        modifier = modifier.then(seamlessSource?.modifier ?: Modifier),
        cornerRadius = 20.dp,
        insideMargin = PaddingValues(10.dp),
        colors = CardDefaults.defaultColors(color = cardColor),
        showIndication = true,
        onClick = { seamlessSource.runClick(chart.open) },
    ) {
        val coverShape = SmoothRoundedCornerShape(14.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(coverShape),
        ) {
            CloudChartArtwork(
                chart = chart,
                title = title,
                artworkUri = coverUri,
                modifier = Modifier.fillMaxSize(),
                cornerRadius = 14.dp,
                showEditorialOverlay = usesTopSongCover,
            )
            if (frequency.isNotBlank()) {
                val pillShape = RoundedCornerShape(999.dp)
                val pillBg = Modifier.background(Color.Black.copy(alpha = 0.40f), pillShape)
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .clip(pillShape)
                        .then(pillBg)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = frequency,
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
            val playShape = SmoothRoundedCornerShape(12.dp)
            val playBg = Modifier.background(Color.Black.copy(alpha = 0.42f), playShape)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp)
                    .size(34.dp)
                    .clip(playShape)
                    .then(playBg)
                    .clickable(onClick = chart.play),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_player_play),
                    contentDescription = tr("play", "播放"),
                    modifier = Modifier.size(12.dp),
                    colorFilter = ColorFilter.tint(Color.White),
                )
            }
        }
        Spacer(Modifier.height(9.dp))
        Column(
            modifier = Modifier.padding(horizontal = 2.dp, vertical = 1.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                color = MiuixTheme.colorScheme.onSurface,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    color = summaryColor,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun CloudChartArtwork(
    chart: CloudChartCard,
    title: String,
    artworkUri: String,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 14.dp,
    showEditorialOverlay: Boolean = false,
) {
    val accent = Color(chart.accentHex)
    val deep = lerp(accent, Color(0xFF0E1118), 0.52f)
    val bright = lerp(accent, Color.White, 0.16f)
    val shape = SmoothRoundedCornerShape(cornerRadius)
    Box(
        modifier = modifier
            .clip(shape)
            .background(Brush.linearGradient(listOf(bright, accent, deep))),
    ) {
        if (artworkUri.isNotBlank()) {
            Artwork(
                uri = artworkUri,
                modifier = Modifier.fillMaxSize(),
                cornerRadius = cornerRadius,
                adaptIrregular = false,
                shape = shape,
            )
            if (showEditorialOverlay) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.Transparent,
                                    accent.copy(alpha = 0.20f),
                                    deep.copy(alpha = 0.78f),
                                ),
                            ),
                        ),
                )
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 10.dp, end = 48.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    if (chart.styleBadge.isNotBlank()) {
                        Text(
                            text = chart.styleBadge,
                            color = Color.White.copy(alpha = 0.84f),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = title,
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (chart.styleBadge.isNotBlank()) {
                    Text(
                        text = chart.styleBadge,
                        color = Color.White.copy(alpha = 0.78f),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp,
                        maxLines = 1,
                    )
                }
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Continuous iOS-style squircle rectangle using Figma's 60% corner smoothing geometry.
 */
private data class SmoothRoundedCornerShape(
    val cornerRadius: Dp,
    val smoothing: Float = 0.6f,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return Outline.Rectangle(Rect.Zero)

        val maxEdge = min(w, h) * 0.5f
        val r = with(density) { cornerRadius.toPx() }.coerceIn(0f, maxEdge)
        if (r <= 0f) return Outline.Rectangle(Rect(0f, 0f, w, h))

        val s = smoothing.coerceIn(0f, 1f)
        val p = min((1f + s) * r, maxEdge)
        val ratio = if (r > maxEdge * 0.5f) {
            val pct = (r - maxEdge * 0.5f) / (maxEdge * 0.5f)
            1f - s * (1f - pct)
        } else {
            1f - s
        }
        val betaDeg = 90f * ratio
        val alphaDeg = (90f - betaDeg) * 0.5f
        val alphaRad = alphaDeg.toDouble() * PI / 180.0
        val betaRad = betaDeg.toDouble() * PI / 180.0

        val p3ToP4 = r.toDouble() * tan(alphaRad * 0.5)
        val arcProj = sin(betaRad * 0.5) * r.toDouble() * sqrt(2.0)
        val c = (p3ToP4 * cos(alphaRad)).toFloat()
        val d = (p3ToP4 * sin(alphaRad)).toFloat()
        val b = ((p.toDouble() - arcProj - c - d) / 3.0).coerceAtLeast(0.0).toFloat()
        val a = 2f * b
        val bezierSpan = p - a - b - c
        val diam = 2f * r

        val path = Path().apply {
            moveTo(p, 0f)
            lineTo(w - p, 0f)

            // Top-right corner
            cubicTo(w - (p - a), 0f, w - (p - a - b), 0f, w - bezierSpan, d)
            arcTo(Rect(w - diam, 0f, w, diam), 270f + alphaDeg, betaDeg, forceMoveTo = false)
            cubicTo(w, p - a - b, w, p - a, w, p)

            lineTo(w, h - p)

            // Bottom-right corner
            cubicTo(w, h - (p - a), w, h - (p - a - b), w - d, h - bezierSpan)
            arcTo(Rect(w - diam, h - diam, w, h), alphaDeg, betaDeg, forceMoveTo = false)
            cubicTo(w - (p - a - b), h, w - (p - a), h, w - p, h)

            lineTo(p, h)

            // Bottom-left corner
            cubicTo(p - a, h, p - a - b, h, bezierSpan, h - d)
            arcTo(Rect(0f, h - diam, diam, h), 90f + alphaDeg, betaDeg, forceMoveTo = false)
            cubicTo(0f, h - (p - a - b), 0f, h - (p - a), 0f, h - p)

            lineTo(0f, p)

            // Top-left corner
            cubicTo(0f, p - a, 0f, p - a - b, d, bezierSpan)
            arcTo(Rect(0f, 0f, diam, diam), 180f + alphaDeg, betaDeg, forceMoveTo = false)
            cubicTo(p - a - b, 0f, p - a, 0f, p, 0f)

            close()
        }
        return Outline.Generic(path)
    }
}
