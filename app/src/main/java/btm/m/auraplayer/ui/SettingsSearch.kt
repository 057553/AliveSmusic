package btm.m.auraplayer.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.data.AppGlassMaterial
import btm.m.auraplayer.data.Appearance
import btm.m.auraplayer.data.CutoutRingConfig
import btm.m.auraplayer.data.CutoutRingContent
import btm.m.auraplayer.data.DesktopWidgetConfig
import btm.m.auraplayer.lyrics.LlmTranslationConfig
import btm.m.auraplayer.ui.navigation.NavigationMaterialSettings
import btm.m.auraplayer.ui.navigation.NavigationStyle
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class SettingsHighlightRequest(
    val targetId: String,
    val nonce: Long = System.nanoTime(),
)

internal class SettingsHighlightController {
    var current by mutableStateOf<SettingsHighlightRequest?>(null)
        private set

    fun request(targetId: String) {
        current = SettingsHighlightRequest(targetId)
    }

    fun consume(nonce: Long) {
        if (current?.nonce == nonce) {
            current = null
        }
    }
}

internal val LocalSettingsHighlight = staticCompositionLocalOf<SettingsHighlightController?> { null }

@Composable
internal fun HandleSettingsHighlightScroll(
    listState: LazyListState,
    resolveGroupIndex: (String) -> Int?,
) {
    val request = LocalSettingsHighlight.current?.current
    LaunchedEffect(request?.nonce) {
        val targetId = request?.targetId ?: return@LaunchedEffect
        val index = resolveGroupIndex(targetId) ?: return@LaunchedEffect
        delay(60)
        runCatching { listState.animateScrollToItem(index) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SettingsHighlightItem(
    id: String,
    content: @Composable () -> Unit,
) {
    val controller = LocalSettingsHighlight.current
    val request = controller?.current
    val isTarget = request?.targetId == id
    val requester = remember { BringIntoViewRequester() }
    val flashAlpha = remember { Animatable(0f) }
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val highlightColor = scheme.primary
    val peakAlpha = if (dark) 0.28f else 0.18f

    LaunchedEffect(request?.nonce, isTarget) {
        if (!isTarget || request == null) {
            if (flashAlpha.value != 0f) flashAlpha.snapTo(0f)
            return@LaunchedEffect
        }
        delay(140)
        runCatching { requester.bringIntoView() }
        delay(80)
        repeat(2) { index ->
            flashAlpha.animateTo(peakAlpha, tween(170))
            delay(110)
            flashAlpha.animateTo(0f, tween(220))
            if (index == 0) delay(90)
        }
        controller.consume(request.nonce)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .bringIntoViewRequester(requester)
            .drawWithContent {
                drawContent()
                val alpha = flashAlpha.value
                if (alpha > 0.001f) {
                    drawRoundRect(
                        color = highlightColor.copy(alpha = alpha),
                        cornerRadius = CornerRadius(14.dp.toPx(), 14.dp.toPx()),
                    )
                }
            },
    ) {
        content()
    }
}

internal enum class SettingsSearchCategory {
    APPEARANCE,
    FEATURES,
    PLAYBACK,
    DEVICE_EXTENSIONS,
    INFORMATION,
}

internal enum class InlineSettingKey {
    LIQUID_GLASS_VERSION,
    SETTINGS_ICON_STYLE,
    NAVIGATION_STYLE,
    NAV_VERTICAL_OFFSET,
    NAVIGATION_LABELS,
    PREDICTIVE_BACK,
    BACK_MAXIMUM,
    ADAPT_IRREGULAR_COVERS,
    BOTTOM_NAVIGATION_CONTENT,
    DISABLE_CLOUD,
    SELECT_LANGUAGE,
}

internal sealed interface SettingsSearchTarget {
    data class Inline(val key: InlineSettingKey) : SettingsSearchTarget
    data class Route(val route: String) : SettingsSearchTarget
}

internal data class SettingsSearchEntry(
    val id: String,
    val category: SettingsSearchCategory,
    val title: String,
    val summary: String? = null,
    val path: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val target: SettingsSearchTarget,
)

internal fun settingsSearchCategoryTitle(category: SettingsSearchCategory): String = when (category) {
    SettingsSearchCategory.APPEARANCE -> tr("appearance", "外观")
    SettingsSearchCategory.FEATURES -> tr("settings_group_content_library", "内容与媒体库")
    SettingsSearchCategory.PLAYBACK -> tr("settings_group_playback_lyrics", "播放与歌词")
    SettingsSearchCategory.DEVICE_EXTENSIONS -> tr("settings_group_device_extensions", "桌面与设备扩展")
    SettingsSearchCategory.INFORMATION -> tr("settings_group_general_info", "通用与信息")
}

internal fun formatSettingsSearchSummary(entry: SettingsSearchEntry): String? {
    val pathText = entry.path.filter { it.isNotBlank() }.joinToString(" · ")
    val summaryText = entry.summary?.trim().orEmpty()
    return when {
        pathText.isNotEmpty() && summaryText.isNotEmpty() -> "$pathText · $summaryText"
        pathText.isNotEmpty() -> pathText
        summaryText.isNotEmpty() -> summaryText
        else -> null
    }
}

internal fun filterSettingsSearchEntries(
    entries: List<SettingsSearchEntry>,
    query: String,
): List<SettingsSearchEntry> {
    val normalized = query.trim().lowercase()
    if (normalized.isEmpty()) return emptyList()
    val tokens = normalized.split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return emptyList()

    return entries.mapIndexedNotNull { index, entry ->
        val titleLower = entry.title.lowercase()
        val searchableFields = buildList {
            add(titleLower)
            entry.summary?.takeIf { it.isNotBlank() }?.let { add(it.lowercase()) }
            entry.path.forEach { if (it.isNotBlank()) add(it.lowercase()) }
            entry.keywords.forEach { if (it.isNotBlank()) add(it.lowercase()) }
        }
        val matchesAll = tokens.all { token -> searchableFields.any { field -> field.contains(token) } }
        if (!matchesAll) return@mapIndexedNotNull null

        val rank = when {
            titleLower.startsWith(normalized) -> 0
            titleLower.contains(normalized) -> 1
            tokens.all { token -> titleLower.contains(token) } -> 2
            else -> 3
        }
        Triple(rank, index, entry)
    }.sortedWith(compareBy<Triple<Int, Int, SettingsSearchEntry>>({ it.first }, { it.second }))
        .map { it.third }
}

internal fun buildSettingsSearchEntries(
    settings: Appearance,
    widgetState: DesktopWidgetConfig,
    llmState: LlmTranslationConfig,
    cutoutRingState: CutoutRingConfig,
    rearScreenSupported: Boolean,
): List<SettingsSearchEntry> {
    val appearance = tr("appearance", "外观")
    val features = tr("features", "功能")
    val playback = tr("playback", "播放")
    val information = tr("information", "信息")

    val themeTitle = tr("theme_color", "主题与颜色")
    val cloudTitle = tr("cloud", "云端")
    val localTitle = tr("local", "本地")
    val searchTitle = tr("category_search_title", "搜索")
    val sidebarTitle = tr("home_sidebar", "首页侧边栏")
    val artistAlbumTitle = tr("artist_and_album", "艺术家与专辑")
    val widgetTitle = tr("desktop_widgets", "桌面小部件")
    val llmTitle = tr("llm_translation", "大模型翻译")
    val audioEffectsTitle = tr("audio_effects", "音效")
    val nowPlayingTitle = tr("now_playing_page", "正在播放界面")
    val lyricsTitle = tr("lyrics", "歌词")
    val lyricLibraryTitle = tr("lyric_library", "歌词库")
    val audioTitle = tr("audio_settings", "音频")
    val cutoutRingTitle = tr("cutout_ring", "挖孔光环")
    val rearScreenTitle = tr("rear_screen", "背屏")
    val softwareUpdateTitle = tr("software_update", "软件更新")
    val floatingLyricsTitle = tr("floating_lyrics_title", "悬浮歌词")

    val navigation = NavigationStyle.fromPreference(settings.navigation)
    val navMaterialVisible = navigation in NavigationMaterialSettings.styles
    val glassMaterialSummary = if (settings.navigation == "liquid_glass") {
        tr("nav_liquid", "液态玻璃导航栏")
    } else {
        tr("nav_hyper_glass", "Alive 材质")
    }
    val cutoutSummary = if (cutoutRingState.enabled) {
        when (cutoutRingState.content) {
            CutoutRingContent.SONG_PROGRESS -> tr("cutout_ring_content_progress", "歌曲进度")
            CutoutRingContent.VOLUME -> tr("cutout_ring_content_volume", "媒体音量")
            CutoutRingContent.AUDIO_LEVEL -> tr("cutout_ring_content_audio_level", "音频律动")
            CutoutRingContent.SLEEP_TIMER -> tr("cutout_ring_content_sleep_timer", "睡眠定时")
        }
    } else null
    val llmSummary = if (llmState.enabled) {
        llmState.activeModel().ifBlank { tr("llm_translation_enabled_summary", "使用兼容大模型智能翻译歌词") }
    } else null

    return buildList {
        // --- Appearance ---
        add(
            SettingsSearchEntry(
                id = "appearance_settings",
                category = SettingsSearchCategory.APPEARANCE,
                title = appearance,
                keywords = listOf(
                    themeTitle,
                    tr("theme_mode", "主题模式"),
                    tr("light_mode", "浅色模式"),
                    tr("dark_mode", "深色模式"),
                    tr("follow_system", "跟随系统"),
                    tr("app_glass_material", "材质"),
                    tr("navigation_style", "底部导航栏样式"),
                    tr("bottom_navigation_content", "底部导航栏内容"),
                    "appearance", "theme", "dark", "light", "navigation",
                ),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "theme",
                category = SettingsSearchCategory.APPEARANCE,
                title = themeTitle,
                path = listOf(appearance),
                keywords = listOf(
                    appearance,
                    tr("interface_style", "界面风格"),
                    tr("style_hyper", "Hyper"),
                    tr("style_material", "Material"),
                    tr("style_one", "One"),
                    tr("disable_advanced_material", "关闭高级材质"),
                    tr("color_extraction_mode", "取色模式"),
                    tr("color_extraction_oklab", "Oklab 颜色"),
                    tr("color_extraction_monet", "Monet 颜色"),
                    tr("color_theme", "颜色主题"),
                    tr("palette", "调色盘"),
                    tr("color_spec", "色彩规范"),
                    tr("choose_color", "选择颜色"),
                    "theme", "monet", "oklab", "color",
                ),
                target = SettingsSearchTarget.Route("theme"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "theme_interface_style",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("interface_style", "界面风格"),
                path = listOf(appearance, themeTitle),
                keywords = listOf(
                    appearance,
                    tr("style_hyper", "Hyper"),
                    tr("style_material", "Material"),
                    tr("style_one", "One"),
                    "hyper", "material", "one ui", "style",
                ),
                target = SettingsSearchTarget.Route("theme"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "theme_mode",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("theme_mode", "主题模式"),
                path = listOf(appearance),
                keywords = listOf(
                    appearance,
                    tr("follow_system", "跟随系统"),
                    tr("light_mode", "浅色模式"),
                    tr("dark_mode", "深色模式"),
                    "dark", "light", "night",
                ),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "disable_advanced_material",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("disable_advanced_material", "关闭高级材质"),
                summary = tr("disable_advanced_material_summary", "开启后，玻璃、流光等高级材质（包括关于界面）自动回退为纯色"),
                path = listOf(appearance, themeTitle),
                keywords = listOf(appearance, "blur", "glass", "solid", "性能"),
                target = SettingsSearchTarget.Route("theme"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "color_extraction_mode",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("color_extraction_mode", "取色模式"),
                path = listOf(appearance, themeTitle),
                keywords = listOf(
                    appearance,
                    tr("color_extraction_oklab", "Oklab 颜色"),
                    tr("color_extraction_monet", "Monet 颜色"),
                    tr("color_theme", "颜色主题"),
                    tr("palette", "调色盘"),
                    tr("color_spec", "色彩规范"),
                    "oklab", "monet", "dynamic color",
                ),
                target = SettingsSearchTarget.Route("theme"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "navigation_style",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("app_glass_material", "材质"),
                summary = glassMaterialSummary,
                path = listOf(appearance),
                keywords = listOf(
                    appearance,
                    "glass", "blur", "材质",
                    tr("alive_material_title", "Alive 材质"),
                    tr("nav_hyper_glass", "Alive 材质"),
                    tr("nav_liquid", "液态玻璃导航栏"),
                    tr("nav_smooth", "流畅材质"),
                    "navigation", "navbar", "bottom bar",
                ),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        if (settings.appGlassMaterial == AppGlassMaterial.GLASS) {
            add(
                SettingsSearchEntry(
                    id = "liquid_glass_version",
                    category = SettingsSearchCategory.APPEARANCE,
                    title = tr("liquid_glass_version", "Liquid Glass 版本"),
                    summary = settings.liquidGlassVersion.number.toString(),
                    path = listOf(appearance),
                    target = SettingsSearchTarget.Route("appearance_settings"),
                ),
            )
        }
        add(
            SettingsSearchEntry(
                id = "settings_icon_style",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("settings_icon_style", "设置首页图标样式"),
                path = listOf(appearance),
                keywords = listOf(
                    appearance,
                    tr("settings_icon_style_none", "不显示"),
                    tr("settings_icon_style_element", "元素"),
                    tr("settings_icon_style_rounded", "圆角"),
                    tr("settings_icon_style_circle", "圆形"),
                    tr("settings_icon_style_hollow", "镂空"),
                    "icon", "style", "图标", "样式",
                ),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        if (navMaterialVisible) {
            add(
                SettingsSearchEntry(
                    id = "navigation_material",
                    category = SettingsSearchCategory.APPEARANCE,
                    title = tr("nav_material_title", "材质参数调整"),
                    path = listOf(appearance),
                    keywords = listOf(
                        appearance,
                        tr("nav_material_liquid", "液态玻璃"),
                        tr("nav_hyper_glass", "Alive 材质"),
                        "blur", "refraction", "模糊", "折射", "材质",
                    ),
                    target = SettingsSearchTarget.Route("navigation_material"),
                ),
            )
        }
        add(
            SettingsSearchEntry(
                id = "bottom_navigation_content",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("bottom_navigation_content", "底部导航栏内容"),
                path = listOf(appearance),
                keywords = listOf(appearance, features, "tab", "tabs", "导航", "底栏"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "nav_vertical_offset",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("nav_vertical_offset", "底部导航栏垂直偏移"),
                path = listOf(appearance),
                keywords = listOf(appearance, "navigation", "offset", "高度", "偏移"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "navigation_labels",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("navigation_labels", "底部导航栏标签显示方式"),
                path = listOf(appearance),
                keywords = listOf(
                    appearance,
                    tr("icons_and_text", "图标和文本"),
                    tr("icons_only", "仅图标"),
                    tr("text_only", "仅文本"),
                    "label", "icon", "text",
                ),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "predictive_back",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("predictive_back", "预测性返回动画"),
                path = listOf(appearance),
                keywords = listOf(appearance, "back", "gesture", "手势", "返回"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "back_maximum",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("back_maximum", "预测性返回动画最大进度"),
                path = listOf(appearance),
                keywords = listOf(appearance, tr("predictive_back", "预测性返回动画"), "back", "progress"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "seamless_animation_enabled",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("seamless_animation_enabled", "一镜展开动画"),
                summary = tr("seamless_animation_enabled_summary", "关闭后页面切换恢复为滑动 + 淡入的经典效果"),
                path = listOf(appearance, tr("theme", "主题")),
                keywords = listOf(appearance, tr("theme", "主题"), "seamless", "animation", "一镜展开", "转场", "动画", "经典", "滑动"),
                target = SettingsSearchTarget.Route("theme"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "seamless_backdrop_blur",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("seamless_backdrop_blur", "展开背景模糊"),
                summary = tr("seamless_backdrop_blur_summary", "一镜展开/收起时对底层页面做渐变模糊；关闭可降低绘制负载"),
                path = listOf(appearance, tr("seamless_animation", "一镜展开动画")),
                keywords = listOf(appearance, "seamless", "blur", "background", "一镜展开", "背景模糊", "模糊", "展开"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "limit_idle_refresh60",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("limit_idle_refresh60", "静止时限制 60Hz"),
                summary = tr("limit_idle_refresh60_summary", "仅一镜转场期间使用高刷，转场结束立即释放；开启后其余时间限制为 60Hz 省电，关闭则跟随系统"),
                path = listOf(appearance, tr("seamless_animation", "一镜展开动画")),
                keywords = listOf(appearance, "60hz", "120hz", "refresh", "refresh rate", "刷新率", "耗电", "省电", "一镜展开"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "notification_button_left",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("notification_button_left", "左侧按钮"),
                summary = tr("notification_buttons_title", "媒体通知按钮"),
                path = listOf(appearance, tr("notification_buttons_title", "媒体通知按钮")),
                keywords = listOf(appearance, "notification", "media", "媒体通知", "通知栏", "按钮", "左侧按钮", "自定义"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "notification_button_right",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("notification_button_right", "右侧按钮"),
                summary = tr("notification_buttons_title", "媒体通知按钮"),
                path = listOf(appearance, tr("notification_buttons_title", "媒体通知按钮")),
                keywords = listOf(appearance, "notification", "media", "媒体通知", "通知栏", "按钮", "右侧按钮", "自定义"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "seamless_tilt",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("seamless_tilt", "3D 透视倾斜"),
                summary = tr("seamless_tilt_summary", "展开/收起时卡片带轻量 3D 倾斜；关闭可进一步降低绘制负载"),
                path = listOf(appearance),
                keywords = listOf(appearance, "seamless", "tilt", "3d", "一镜展开", "动画", "倾斜"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "seamless_speed",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("seamless_speed", "动画速率"),
                path = listOf(appearance),
                keywords = listOf(appearance, "seamless", "speed", "一镜展开", "动画", "速率", "速度"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "seamless_dim",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("seamless_dim", "背景压暗"),
                path = listOf(appearance),
                keywords = listOf(appearance, "seamless", "dim", "scrim", "一镜展开", "压暗", "背景"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "adapt_irregular_covers",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("adapt_irregular_covers", "适配不规则封面"),
                summary = tr("adapt_irregular_covers_summary", "非 1:1 比例的封面将按原图比例自适应容器尺寸，不再强制裁剪为正方形"),
                path = listOf(appearance),
                keywords = listOf(appearance, "cover", "artwork", "aspect ratio", "封面", "比例"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )

        // --- Features ---
        add(
            SettingsSearchEntry(
                id = "disable_cloud",
                category = SettingsSearchCategory.FEATURES,
                title = tr("disable_cloud", "关闭所有云端功能"),
                summary = tr("disable_cloud_summary", "开启后隐藏并关闭网易云音乐、QQ音乐等所有云端功能，成为纯本地播放器"),
                path = listOf(localTitle),
                keywords = listOf(features, localTitle, "offline", "local", "云端", "纯本地", "网易云", "QQ音乐"),
                target = SettingsSearchTarget.Route("local_settings"),
            ),
        )
        if (!settings.cloudDisabled) {
            add(
                SettingsSearchEntry(
                    id = "cloud_settings",
                    category = SettingsSearchCategory.FEATURES,
                    title = cloudTitle,
                    keywords = listOf(
                        features,
                        tr("cloud_tab_general", "通用"),
                        tr("kugou_music", "酷狗概念版"),
                        tr("cloud_source", "云端内容显示"),
                        tr("cloud_search_source", "云端搜索内容"),
                        tr("cloud_show_vip_level", "显示账号 VIP 等级"),
                        "kugou", "login", "登录", "账号", "缓存", "vip",
                    ),
                    target = SettingsSearchTarget.Route("cloud_settings"),
                ),
            )
            add(
                SettingsSearchEntry(
                    id = "cloud_kugou_account",
                    category = SettingsSearchCategory.FEATURES,
                    title = tr("kugou_music", "酷狗概念版"),
                    path = listOf(cloudTitle),
                    keywords = listOf(features, "kugou", "登录", "账号", "cookie", "签到", "会员"),
                    target = SettingsSearchTarget.Route("cloud_settings"),
                ),
            )
        }
        add(
            SettingsSearchEntry(
                id = "local_settings",
                category = SettingsSearchCategory.FEATURES,
                title = localTitle,
                keywords = listOf(
                    features,
                    tr("local_home_profile", "首页展示"),
                    tr("blacklist", "黑名单"),
                    "scan", "folder", "扫描", "文件夹", "本地音乐", "时长过滤", "内嵌歌词",
                ),
                target = SettingsSearchTarget.Route("local_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "audio_blacklist",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("blacklist", "黑名单"),
                summary = tr("blacklist_summary", "媒体库中将会隐藏黑名单文件夹中的内容"),
                path = listOf(audioTitle),
                keywords = listOf(playback, localTitle, "folder", "hide", "屏蔽", "文件夹"),
                target = SettingsSearchTarget.Route("audio_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "search_settings",
                category = SettingsSearchCategory.FEATURES,
                title = searchTitle,
                summary = formatSearchSourcesSummary(settings.search.sources, settings.cloudDisabled),
                keywords = listOf(
                    features,
                    tr("appearance", "外观"),
                    tr("app_glass_material", "材质"),
                    tr("search_fullscreen_background_blur", "全屏背景模糊"),
                    tr("search_fullscreen_background_opacity", "全屏背景不透明度"),
                    tr("search_fullscreen_background_darken", "全屏背景压暗"),
                    tr("search_settings_scope", "搜索内容与来源"),
                    tr("search_lyrics", "搜索歌词"),
                    tr("search_settings_local", "本地搜索匹配"),
                    tr("search_settings_behavior", "交互与体验"),
                    tr("search_restore_on_back", "保留搜索界面"),
                    tr("search_settings_history", "搜索历史"),
                    "search", "history", "拼音", "热搜",
                ),
                target = SettingsSearchTarget.Route("search_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "home_sidebar_settings",
                category = SettingsSearchCategory.FEATURES,
                title = sidebarTitle,
                summary = if (settings.homeSidebar.enabled) {
                    formatListeningSourcesSummary(settings.homeSidebar.sources, settings.cloudDisabled)
                } else {
                    tr("disabled", "已关闭")
                },
                keywords = listOf(
                    features,
                    tr("sidebar_settings_general", "常规"),
                    tr("sidebar_settings_data", "数据与默认项"),
                    tr("sidebar_settings_modules", "显示模块"),
                    "sidebar", "侧边栏", "听歌统计",
                ),
                target = SettingsSearchTarget.Route("home_sidebar_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "artist_album_settings",
                category = SettingsSearchCategory.FEATURES,
                title = artistAlbumTitle,
                keywords = listOf(
                    features,
                    tr("artists", "艺术家"),
                    tr("albums", "专辑"),
                    "artist", "album", "歌手", "多歌手", "分隔符",
                ),
                target = SettingsSearchTarget.Route("artist_album_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "desktop_widget_settings",
                category = SettingsSearchCategory.DEVICE_EXTENSIONS,
                title = widgetTitle,
                summary = formatDesktopWidgetEntrySummary(widgetState),
                keywords = listOf(
                    features,
                    tr("settings_group_device_extensions", "桌面与设备扩展"),
                    tr("widget_group_style", "外观与风格"),
                    tr("widget_group_geometry", "形状与透明度"),
                    tr("widget_group_elements", "显示元素"),
                    tr("widget_group_interaction", "交互与管理"),
                    "widget", "launcher", "桌面", "小部件",
                ),
                target = SettingsSearchTarget.Route("desktop_widget_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "select_language",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("select_language", "选择语言"),
                path = listOf(appearance),
                keywords = listOf(
                    appearance,
                    tr("appearance_gestures_and_display", "手势与显示"),
                    tr("chinese", "简体中文"),
                    tr("english", "English"),
                    "language", "locale", "i18n", "语言", "英文", "中文",
                ),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "ui_scale",
                category = SettingsSearchCategory.APPEARANCE,
                title = tr("ui_scale", "界面整体缩放"),
                path = listOf(appearance, tr("appearance_gestures_and_display", "手势与显示")),
                keywords = listOf(appearance, "scale", "zoom", "display", "缩放", "界面尺寸"),
                target = SettingsSearchTarget.Route("appearance_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "lyrics_settings",
                category = SettingsSearchCategory.PLAYBACK,
                title = lyricsTitle,
                keywords = listOf(
                    playback,
                    lyricLibraryTitle,
                    tr("prefer_lyric_library", "优先使用歌词库内歌词"),
                    tr("player_prefer_embedded_lyrics", "优先显示音频内置歌词"),
                    llmTitle,
                    floatingLyricsTitle,
                    tr("island_lyrics_title", "超级岛歌词"),
                    tr("player_lyric_copy_mode", "歌词复制方式"),
                    "lyrics", "lrc", "ttml", "歌词库", "歌词",
                ),
                target = SettingsSearchTarget.Route("lyrics_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "prefer_lyric_library",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("prefer_lyric_library", "优先使用歌词库内歌词"),
                summary = tr("prefer_lyric_library_summary", "开启后，歌词库匹配到歌曲时优先使用歌词库内的歌词，覆盖内置与网络歌词"),
                path = listOf(lyricsTitle),
                keywords = listOf(playback, lyricsTitle, lyricLibraryTitle, "lyrics", "library", "lrc", "ttml"),
                target = SettingsSearchTarget.Route("lyrics_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "lyric_library",
                category = SettingsSearchCategory.PLAYBACK,
                title = lyricLibraryTitle,
                path = listOf(lyricsTitle),
                keywords = listOf(playback, lyricsTitle, "lrc", "ttml", "zip", "导入", "导出", "本地歌词", "歌词库"),
                target = SettingsSearchTarget.Route("lyric_library"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "prefer_embedded_lyrics",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("player_prefer_embedded_lyrics", "优先显示音频内置歌词"),
                summary = tr("player_prefer_embedded_lyrics_summary", "本地歌曲包含内置歌词时优先显示，关闭后将优先匹配网络歌词"),
                path = listOf(lyricsTitle),
                keywords = listOf(playback, lyricsTitle, "embedded", "local", "内置歌词"),
                target = SettingsSearchTarget.Route("lyrics_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "lyric_copy_mode",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("player_lyric_copy_mode", "歌词复制方式"),
                path = listOf(lyricsTitle),
                keywords = listOf(playback, lyricsTitle, "copy", "复制", "原文", "翻译"),
                target = SettingsSearchTarget.Route("lyrics_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "llm_translation",
                category = SettingsSearchCategory.PLAYBACK,
                title = llmTitle,
                summary = llmSummary,
                path = listOf(lyricsTitle),
                keywords = listOf(
                    playback,
                    lyricsTitle,
                    tr("settings_group_playback_lyrics", "播放与歌词"),
                    tr("llm_api_group", "接口与模型"),
                    tr("llm_language_group", "语言"),
                    tr("llm_prompt_group", "提示词"),
                    tr("llm_cache_group", "缓存"),
                    "ai", "llm", "openai", "gemini", "translate", "歌词翻译", "模型", "prompt",
                ),
                target = SettingsSearchTarget.Route("llm_translation"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "llm_auto_language_rules",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("llm_auto_rules_title", "自动翻译语言规则"),
                path = listOf(lyricsTitle, llmTitle),
                keywords = listOf(playback, lyricsTitle, "llm", "language", "规则", "翻译"),
                target = SettingsSearchTarget.Route("llm_auto_language_rules"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "llm_translation_cache",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("llm_translation_cache", "翻译缓存"),
                path = listOf(lyricsTitle, llmTitle),
                keywords = listOf(playback, lyricsTitle, "llm", "cache", "导入", "歌词翻译"),
                target = SettingsSearchTarget.Route("llm_translation_cache"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "llm_raw_output_history",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("llm_raw_history_title", "历史输出"),
                path = listOf(lyricsTitle, llmTitle),
                keywords = listOf(playback, lyricsTitle, "llm", "history", "log", "调试", "翻译"),
                target = SettingsSearchTarget.Route("llm_raw_output_history"),
            ),
        )

        // --- Playback ---
        add(
            SettingsSearchEntry(
                id = "audio_effects",
                category = SettingsSearchCategory.PLAYBACK,
                title = audioEffectsTitle,
                keywords = listOf(
                    playback,
                    tr("effect_presets", "音效预设"),
                    tr("audio_auto_genre_eq", "曲风自动匹配"),
                    tr("sound_tuning", "调音"),
                    "eq", "dsp", "equalizer", "均衡器", "混响", "低音", "预设",
                    "智能eq", "曲风", "自动匹配", "auto genre", "genre eq",
                ),
                target = SettingsSearchTarget.Route("audio_effects"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "effect_library",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("preset_library", "预设库与调音"),
                path = listOf(audioEffectsTitle),
                keywords = listOf(playback, tr("builtin_presets", "内置预设"), tr("user_presets", "用户预设"), "preset", "eq",
                    tr("overall_sound_style", "声音整体风格"), tr("system_equalizer", "系统均衡器"), "均衡器"),
                target = SettingsSearchTarget.Route("effect_library"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "effect_custom",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("custom", "自定义"),
                summary = tr("preset_custom_summary", "实时调整均衡、动态与空间参数"),
                path = listOf(audioEffectsTitle),
                keywords = listOf(playback, "eq", "compressor", "reverb", "均衡器", "压缩器", "空间"),
                target = SettingsSearchTarget.Route("effect_custom"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "now_playing_settings",
                category = SettingsSearchCategory.PLAYBACK,
                title = nowPlayingTitle,
                keywords = listOf(
                    playback,
                    tr("player_interface_theme", "界面主题"),
                    tr("player_glass_effect", "玻璃效果"),
                    tr("player_blur_amount", "模糊程度"),
                    tr("player_special_effect", "特殊效果"),
                    tr("player_lyrics_awake", "显示歌词时屏幕常亮"),
                    tr("player_lyrics_immersive", "歌词自动沉浸"),
                    tr("player_lyric_double_tap_seek", "双击歌词跳转"),
                    tr("player_previous_restart_current", "上一首先回到开头"),
                    tr("player_smart_source_switch", "智能换源"),
                    tr("experimental_features", "实验性功能"),
                    "player", "lyrics", "cover", "封面", "歌词", "背景", "动效", "沉浸",
                ),
                target = SettingsSearchTarget.Route("now_playing_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "floating_lyrics",
                category = SettingsSearchCategory.PLAYBACK,
                title = floatingLyricsTitle,
                path = listOf(lyricsTitle),
                keywords = listOf(
                    playback,
                    lyricsTitle,
                    tr("floating_lyrics_group_appearance", "外观与动效"),
                    tr("floating_lyrics_group_behavior", "交互与行为"),
                    tr("floating_lyrics_group_brand", "机型权限与后台适配"),
                    "lyrics", "overlay", "desktop lyrics", "桌面歌词", "悬浮窗",
                ),
                target = SettingsSearchTarget.Route("floating_lyrics"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "floating_lyrics_material",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("floating_lyrics_material_title", "悬浮歌词背景材质"),
                path = listOf(lyricsTitle, floatingLyricsTitle),
                keywords = listOf(
                    playback,
                    lyricsTitle,
                    tr("floating_lyrics_material_solid", "纯色"),
                    tr("floating_lyrics_material_blur", "模糊"),
                    "blur", "solid", "材质",
                ),
                target = SettingsSearchTarget.Route("floating_lyrics_material"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "island_lyrics",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("island_lyrics_title", "超级岛歌词"),
                path = listOf(lyricsTitle),
                keywords = listOf(
                    playback,
                    lyricsTitle,
                    tr("island_lyrics_group_shizuku", "Shizuku 限制绕过（可选）"),
                    "hyper island", "island", "shizuku", "灵动岛", "通知栏歌词",
                ),
                target = SettingsSearchTarget.Route("island_lyrics"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "audio_settings",
                category = SettingsSearchCategory.PLAYBACK,
                title = audioTitle,
                keywords = listOf(
                    playback,
                    tr("audio_fade", "音频淡入淡出"),
                    tr("aura_mix_transition", "歌曲自然衔接"),
                    tr("aura_mix_loudness", "歌曲响度统一"),
                    tr("aura_mix_auto", "自动计算衔接时长"),
                    tr("aura_mix_overlap", "重叠混音过渡"),
                    tr("aura_mix_overlap_duration", "重叠衔接时长"),
                    tr("aura_mix_overlap_custom_duration", "自定义衔接时长"),
                    tr("audio_always_play", "始终播放"),
                    tr("audio_anti_clipping", "防爆音削波保护"),
                    tr("audio_auto_skip_on_error", "播放失败自动跳过"),
                    tr("audio_auto_skip_toast", "跳过时弹出提示"),
                    tr("audio_resume_long_tracks", "长音频进度记忆"),
                    tr("audio_decoder_mode", "音频解码方式"),
                    tr("audio_native_previous", "原生上一首逻辑"),
                    tr("audio_usb_exclusive", "USB 独占输出"),
                    "ffmpeg", "dac", "usb", "fade", "auramix", "解码", "淡入淡出", "爆音",
                    "响度统一", "音量统一", "自然衔接", "loudness", "normalize", "crossfade", "beat",
                    "重叠衔接时长", "重叠混音", "衔接时长", "自定义时长", "overlap duration", "mix duration",
                    "toast", "弹窗", "提示", "跳过",
                    "进度记忆", "恢复进度", "断点", "resume", "播客", "听书",
                ),
                target = SettingsSearchTarget.Route("audio_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "audio_usb_exclusive",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("audio_usb_exclusive", "USB 独占输出"),
                path = listOf(audioTitle),
                keywords = listOf(playback, "usb", "dac", "hifi", "bit-perfect", "无损"),
                target = SettingsSearchTarget.Route("audio_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "audio_decoder_mode",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("audio_decoder_mode", "音频解码方式"),
                path = listOf(audioTitle),
                keywords = listOf(
                    playback,
                    tr("audio_decoder_ffmpeg_first", "FFmpeg 优先（推荐）"),
                    "ffmpeg", "decoder", "解码器",
                ),
                target = SettingsSearchTarget.Route("audio_settings"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "aura_sing",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("aura_sing_title", "Aura Sing"),
                path = listOf(audioTitle),
                keywords = listOf(playback, "aurasing", "vocal", "karaoke", "人声", "伴奏", "消音"),
                target = SettingsSearchTarget.Route("aura_sing"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "blocked_songs",
                category = SettingsSearchCategory.PLAYBACK,
                title = tr("blocked_songs", "已屏蔽歌曲"),
                path = listOf(audioTitle),
                keywords = listOf(playback, "block", "blacklist", "屏蔽", "跳过"),
                target = SettingsSearchTarget.Route("blocked_songs"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "cutout_ring",
                category = SettingsSearchCategory.DEVICE_EXTENSIONS,
                title = cutoutRingTitle,
                summary = cutoutSummary,
                keywords = listOf(
                    playback,
                    tr("settings_group_device_extensions", "桌面与设备扩展"),
                    tr("cutout_ring_group_display", "显示内容与行为"),
                    tr("cutout_ring_group_appearance", "外观与颜色"),
                    tr("cutout_ring_group_geometry", "位置与形状"),
                    "cutout", "ring", "camera", "挖孔", "光环", "进度环",
                ),
                target = SettingsSearchTarget.Route("cutout_ring"),
            ),
        )
        if (rearScreenSupported) {
            add(
                SettingsSearchEntry(
                    id = "rear_screen",
                    category = SettingsSearchCategory.DEVICE_EXTENSIONS,
                    title = rearScreenTitle,
                    keywords = listOf(
                        playback,
                        tr("settings_group_device_extensions", "桌面与设备扩展"),
                        tr("rear_screen_cast_group", "投放"),
                        "rear", "secondary", "背屏", "副屏",
                    ),
                    target = SettingsSearchTarget.Route("rear_screen"),
                ),
            )
        }

        // --- Information ---
        add(
            SettingsSearchEntry(
                id = "diagnostics",
                category = SettingsSearchCategory.INFORMATION,
                title = tr("diagnostics_center", "诊断与导出"),
                keywords = listOf(
                    information, "diagnostics", "diag", "log", "export", "mix", "crash", "performance",
                    "诊断", "日志", "导出", "混音", "崩溃", "性能", "设置备份",
                ),
                target = SettingsSearchTarget.Route("diagnostics"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "performance_monitor",
                category = SettingsSearchCategory.INFORMATION,
                title = tr("performance_monitor", "性能统计"),
                path = listOf(tr("diagnostics_center", "诊断与导出")),
                keywords = listOf(information, "fps", "memory", "cpu", "performance", "帧率", "内存", "监控"),
                target = SettingsSearchTarget.Route("performance_monitor"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "crash_logs",
                category = SettingsSearchCategory.INFORMATION,
                title = tr("crash_logs", "崩溃日志"),
                path = listOf(tr("diagnostics_center", "诊断与导出")),
                keywords = listOf(information, "crash", "stacktrace", "崩溃", "闪退", "异常", "堆栈"),
                target = SettingsSearchTarget.Route("crash_logs"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "software_update",
                category = SettingsSearchCategory.INFORMATION,
                title = softwareUpdateTitle,
                keywords = listOf(information, "update", "changelog", "version", "检查更新", "更新日志"),
                target = SettingsSearchTarget.Route("software_update"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "update_log",
                category = SettingsSearchCategory.INFORMATION,
                title = tr("update_log", "更新日志"),
                path = listOf(softwareUpdateTitle),
                keywords = listOf(information, "changelog", "release notes", "更新"),
                target = SettingsSearchTarget.Route("update_log"),
            ),
        )
        add(
            SettingsSearchEntry(
                id = "donate",
                category = SettingsSearchCategory.INFORMATION,
                title = tr("donate", "捐赠"),
                keywords = listOf(
                    information,
                    tr("afdian", "爱发电"),
                    tr("wechat_reward", "微信赞赏码"),
                    "sponsor", "support", "赞赏", "支持",
                ),
                target = SettingsSearchTarget.Route("donate"),
            ),
        )
    }
}
