package btm.m.auraplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

internal val homeContentSources = listOf("local", "netease", PROVIDER_QQ, PROVIDER_KUGOU)

internal fun normalizeHomeContent(value: String?) = when (value) {
    "cloud", "netease" -> "netease"
    PROVIDER_QQ -> PROVIDER_QQ
    PROVIDER_KUGOU -> PROVIDER_KUGOU
    else -> "local"
}

internal val NAVIGATION_OFFSET_DP_RANGE = -64..96
internal val UI_SCALE_PERCENT_HUNDREDTHS_RANGE = 4_000..20_000
internal val SEAMLESS_SPEED_RANGE = 0.5f..2.0f
internal val SEAMLESS_DIM_RANGE = 0f..0.6f
internal const val DEFAULT_SEAMLESS_DIM = 0.32f
internal const val DEFAULT_UI_SCALE_PERCENT = 100
internal val LOCAL_BANNER_HEIGHT_DP_RANGE = 80..360
internal val HOME_BACKGROUND_BLUR_DP_RANGE = 8..120
internal val HOME_SIDEBAR_WIDTH_PERCENT_RANGE = 76..92
internal val HOME_SIDEBAR_CORNER_DP_RANGE = 0..48
internal val HOME_SIDEBAR_BLUR_OFFSET_RANGE = -64..72
internal val HOME_SIDEBAR_TOP_SONG_LIMITS = listOf(3, 6, 10)
internal val HOME_SIDEBAR_TOP_ALBUM_LIMITS = listOf(2, 4, 6)
internal val SEARCH_DEBOUNCE_MS_RANGE = 100..800
internal val SEARCH_HISTORY_LIMITS = listOf(5, 10, 15, 20)
internal val SEARCH_BACKGROUND_PERCENT_RANGE = -100..100
internal val SEARCH_BACKGROUND_DARKEN_PERCENT_RANGE = 0..100

enum class SearchMaterial(
    val key: String,
    val glassMaterial: AppGlassMaterial?,
) {
    FOLLOW_GLOBAL("follow_global", null),
    HYPER_GLASS("hyper_glass", AppGlassMaterial.HYPER_GLASS),
    LIQUID_GLASS("liquid_glass", AppGlassMaterial.GLASS),
    SOLID("solid", AppGlassMaterial.GLASS);

    companion object {
        fun fromKey(key: String?): SearchMaterial = entries.firstOrNull { it.key == key } ?: FOLLOW_GLOBAL
    }
}

enum class SearchContentScope(val key: String) {
    LOCAL("local"),
    CLOUD("cloud");

    companion object {
        val ALL_SET: Set<SearchContentScope> = entries.toSet()
        fun fromKey(raw: String?): SearchContentScope? = entries.firstOrNull { it.key == raw }
    }
}

enum class LocalSearchField(val key: String) {
    TITLE("title"),
    ARTIST("artist"),
    ALBUM("album"),
    FILENAME("filename");

    companion object {
        val DEFAULT_SET: Set<LocalSearchField> = setOf(TITLE, ARTIST, ALBUM)
        fun fromKey(raw: String?): LocalSearchField? = entries.firstOrNull { it.key == raw }
    }
}

data class SearchSettingsConfig(
    val sources: Set<SearchContentScope> = SearchContentScope.ALL_SET,
    val defaultScope: SearchContentScope = SearchContentScope.LOCAL,
    val showCategoryTabs: Boolean = true,
    val defaultCategory: SearchCategory = SearchCategory.ALL,
    val localFields: Set<LocalSearchField> = LocalSearchField.DEFAULT_SET,
    val multiKeyword: Boolean = true,
    val ignoreCase: Boolean = true,
    val prioritizeTitleMatch: Boolean = true,
    val autoFocusKeyboard: Boolean = true,
    val restoreSearchOnBack: Boolean = false,
    val rememberQuery: Boolean = true,
    val rememberFilters: Boolean = false,
    val historyEnabled: Boolean = true,
    val historyLimit: Int = 10,
    val debounceMs: Int = 300,
    val closeOnPlay: Boolean = false,
    val showResultMore: Boolean = true,
    val material: SearchMaterial = SearchMaterial.FOLLOW_GLOBAL,
    val fullScreenBlurPercent: Int = 0,
    val fullScreenOpacityPercent: Int = 0,
    val fullScreenDarkenPercent: Int = 30,
    val searchLyrics: Boolean = true,
) {
    internal val fullScreenBlurScale: Float get() = 1f + fullScreenBlurPercent / 100f

    internal fun categories(scope: SearchContentScope, cloudSource: String): List<SearchCategory> {
        val netease = scope == SearchContentScope.CLOUD && cloudSource != PROVIDER_QQ && cloudSource != PROVIDER_KUGOU
        return SearchCategory.entries.filter { category ->
            when (category) {
                SearchCategory.LYRICS -> searchLyrics
                SearchCategory.VOICE, SearchCategory.BLOG -> netease
                else -> true
            }
        }
    }

    fun effectiveSources(cloudDisabled: Boolean): Set<SearchContentScope> =
        if (cloudDisabled) setOf(SearchContentScope.LOCAL)
        else sources.ifEmpty { setOf(SearchContentScope.LOCAL) }

    fun effectiveDefaultScope(cloudDisabled: Boolean): SearchContentScope {
        val allowed = effectiveSources(cloudDisabled)
        return if (defaultScope in allowed) defaultScope else allowed.first()
    }

    fun normalized(): SearchSettingsConfig {
        val safeSources = sources.ifEmpty { setOf(SearchContentScope.LOCAL) }
        val safeDefault = if (defaultScope in safeSources) defaultScope else safeSources.first()
        val safeFields = localFields.ifEmpty { setOf(LocalSearchField.TITLE) }
        val safeDebounce = ((debounceMs.coerceIn(SEARCH_DEBOUNCE_MS_RANGE) + 25) / 50) * 50
        val safeHistoryLimit = if (historyLimit in SEARCH_HISTORY_LIMITS) historyLimit else 10
        return copy(
            sources = safeSources,
            defaultScope = safeDefault,
            localFields = safeFields,
            historyLimit = safeHistoryLimit,
            debounceMs = safeDebounce.coerceIn(SEARCH_DEBOUNCE_MS_RANGE),
            material = SearchMaterial.FOLLOW_GLOBAL,
            fullScreenBlurPercent = fullScreenBlurPercent.coerceIn(SEARCH_BACKGROUND_PERCENT_RANGE),
            fullScreenOpacityPercent = fullScreenOpacityPercent.coerceIn(SEARCH_BACKGROUND_PERCENT_RANGE),
            fullScreenDarkenPercent = fullScreenDarkenPercent.coerceIn(SEARCH_BACKGROUND_DARKEN_PERCENT_RANGE),
        )
    }
}

enum class SidebarSwipeGesture(val key: String) {
    DISABLED("disabled"),
    LEFT("left"),
    RIGHT("right"),
    BOTH("both");

    companion object {
        fun fromKey(raw: String?): SidebarSwipeGesture = entries.firstOrNull { it.key == raw } ?: DISABLED
    }
}

data class HomeSidebarConfig(
    val enabled: Boolean = true,
    val sources: Set<ListeningSource> = ListeningSource.ALL_SET,
    val defaultPeriod: ArchivePeriod = ArchivePeriod.WEEK,
    val swipeGesture: SidebarSwipeGesture = SidebarSwipeGesture.DISABLED,
    val showHeaderButton: Boolean = true,
    val showDurationCard: Boolean = true,
    val showHeatmap: Boolean = true,
    val showTopSongs: Boolean = true,
    val topSongsLimit: Int = 6,
    val showTopAlbums: Boolean = true,
    val topAlbumsLimit: Int = 4,
    val widthPercent: Int = 86,
    val followScreenCorner: Boolean = true,
    val cornerRadiusDp: Int = 28,
    val showBorder: Boolean = true,
    val sidebarBlurOffset: Int = 0,
    val backdropBlur: Boolean = true,
    val fullScreenBlurOffset: Int = 0,
) {
    fun normalized(): HomeSidebarConfig = copy(
        sources = sources.ifEmpty { setOf(ListeningSource.LOCAL) },
        topSongsLimit = if (topSongsLimit in HOME_SIDEBAR_TOP_SONG_LIMITS) topSongsLimit else 6,
        topAlbumsLimit = if (topAlbumsLimit in HOME_SIDEBAR_TOP_ALBUM_LIMITS) topAlbumsLimit else 4,
        widthPercent = widthPercent.coerceIn(HOME_SIDEBAR_WIDTH_PERCENT_RANGE),
        cornerRadiusDp = cornerRadiusDp.coerceIn(HOME_SIDEBAR_CORNER_DP_RANGE),
        sidebarBlurOffset = sidebarBlurOffset.coerceIn(HOME_SIDEBAR_BLUR_OFFSET_RANGE),
        fullScreenBlurOffset = fullScreenBlurOffset.coerceIn(HOME_SIDEBAR_BLUR_OFFSET_RANGE),
    )
}

enum class LocalBannerStyle {
    NONE,
    ROUNDED_CARD,
    IMMERSIVE,
    IMMERSIVE_GLASS,
    GLASS_POSTER,
    AURORA_AMBIENT,
}

enum class HomeBackgroundStyle {
    DEFAULT,
    COLOR,
    COLOR_BLUR,
}

/** 设置页与底栏页面的背景色来源。 */
enum class PageBackgroundMode(val prefValue: String) {
    DEFAULT("default"),
    CUSTOM("custom"),
    COVER_COLOR("cover_color"),
    COVER_COLOR_BLUR("cover_color_blur"),
    COVER_BLUR("cover_blur");

    companion object {
        fun fromPreference(raw: String?): PageBackgroundMode =
            entries.firstOrNull { it.prefValue == raw } ?: DEFAULT
    }
}

/** 底栏导航页顶部标题的显示方式。 */
enum class NavigationTitleMode(val prefValue: String) {
    COLLAPSED("collapsed"),
    NORMAL("normal"),
    HIDDEN("hidden");

    companion object {
        fun fromPreference(raw: String?): NavigationTitleMode =
            entries.firstOrNull { it.prefValue == raw } ?: NORMAL
    }
}

enum class ColorExtractionMode(val prefValue: String) {
    OFF("off"),
    OKLAB("oklab"),
    MONET("monet");

    companion object {
        fun fromPref(raw: String?, legacyMonet: Boolean = false): ColorExtractionMode = when (raw) {
            "off" -> OFF
            "oklab" -> OKLAB
            "monet" -> MONET
            else -> if (legacyMonet) MONET else OFF
        }
    }
}

enum class BannerMotionPlayMode {
    OFF,
    ONCE,
    REVERSE,
    LOOP,
}

enum class HomeBannerTarget(val imagePrefix: String) {
    LOCAL("banner"),
    NETEASE("netease-banner"),
    QQ("qq-banner"),
    KUGOU("kugou-banner"),
}

enum class HomeSectionTarget {
    NETEASE,
    QQ,
    KUGOU,
}

/** 媒体通知左右两个自定义按钮可执行的动作。 */
enum class NotificationButtonAction(val prefValue: String) {
    NONE("none"),
    FAVORITE("favorite"),
    PLAYBACK_MODE("playback_mode"),
    FLOATING_LYRICS("floating_lyrics"),
    SLEEP_TIMER("sleep_timer"),
    SHARE("share");

    companion object {
        fun fromPreference(raw: String?, default: NotificationButtonAction = NONE): NotificationButtonAction =
            entries.firstOrNull { it.prefValue == raw } ?: default
    }
}

internal val NETEASE_HOME_SECTION_IDS = listOf(
    "daily_radar",
    "personal_fm",
    "shuffle_pick",
    "singles",
    "recent",
    "recommend",
    "charts",
    "banners",
    "follow",
    "discover_albums",
)

internal val QQ_HOME_SECTION_IDS = listOf(
    "daily_radar",
    "shuffle_pick",
    "singles",
    "playlists",
    "charts",
    "discover_albums",
)

internal val KUGOU_HOME_SECTION_IDS = listOf(
    "daily_radar",
    "today_pick",
    "personal_fm",
    "shuffle_pick",
    "singles",
    "playlists",
    "charts",
)

internal fun defaultHomeSectionOrder(target: HomeSectionTarget): List<String> = when (target) {
    HomeSectionTarget.NETEASE -> NETEASE_HOME_SECTION_IDS
    HomeSectionTarget.QQ -> QQ_HOME_SECTION_IDS
    HomeSectionTarget.KUGOU -> KUGOU_HOME_SECTION_IDS
}

data class HomeSectionLayoutConfig(
    val order: List<String> = emptyList(),
    val hidden: Set<String> = emptySet(),
) {
    fun normalized(target: HomeSectionTarget): HomeSectionLayoutConfig {
        val defaults = defaultHomeSectionOrder(target)
        val valid = defaults.toSet()
        val seen = LinkedHashSet<String>(defaults.size)
        if (target == HomeSectionTarget.QQ && "daily_radar" !in order) seen.add("daily_radar")
        order.forEach { if (it in valid) seen.add(it) }
        defaults.forEach { seen.add(it) }
        val normalizedHidden = hidden.filterTo(LinkedHashSet()) { it in valid }
        val visibleOrder = seen.filter { it !in normalizedHidden }
        val hiddenOrder = seen.filter { it in normalizedHidden }
        return HomeSectionLayoutConfig(
            order = visibleOrder + hiddenOrder,
            hidden = normalizedHidden,
        )
    }
}

data class HomeBannerConfig(
    val style: LocalBannerStyle = LocalBannerStyle.NONE,
    val imagePath: String = "",
    val motionPlayMode: BannerMotionPlayMode = BannerMotionPlayMode.LOOP,
    val styleConfigs: Map<LocalBannerStyle, LocalBannerStyleConfig> = emptyMap(),
) {
    fun styleConfig(targetStyle: LocalBannerStyle = style): LocalBannerStyleConfig =
        (styleConfigs[targetStyle] ?: defaultLocalBannerStyleConfig(targetStyle)).normalized()

    fun withStyleConfig(
        targetStyle: LocalBannerStyle = style,
        transform: (LocalBannerStyleConfig) -> LocalBannerStyleConfig,
    ): HomeBannerConfig {
        val updated = transform(styleConfig(targetStyle)).normalized()
        return copy(styleConfigs = styleConfigs + (targetStyle to updated))
    }
}

data class LocalBannerStyleConfig(
    val heightDp: Int = 180,
    val glassRefraction: Int = 100,
    val glassBlur: Int = 100,
    val glassOpacity: Int = 100,
    val glassHighlight: Int = 100,
    val glassCorner: Int = 0,
    val glassDispersion: Boolean = true,
    val backgroundStyle: HomeBackgroundStyle = HomeBackgroundStyle.DEFAULT,
    val backgroundBlurDp: Int = 36,
) {
    fun normalized(): LocalBannerStyleConfig = copy(
        heightDp = heightDp.coerceIn(LOCAL_BANNER_HEIGHT_DP_RANGE),
        glassRefraction = glassRefraction.coerceIn(0, 200),
        glassBlur = glassBlur.coerceIn(0, 300),
        glassOpacity = glassOpacity.coerceIn(0, 250),
        glassHighlight = glassHighlight.coerceIn(0, 200),
        glassCorner = glassCorner.coerceIn(-64, 96),
        backgroundBlurDp = backgroundBlurDp.coerceIn(HOME_BACKGROUND_BLUR_DP_RANGE),
    )
}

internal fun defaultLocalBannerHeightDp(style: LocalBannerStyle): Int = when (style) {
    LocalBannerStyle.NONE -> LOCAL_BANNER_HEIGHT_DP_RANGE.first
    LocalBannerStyle.ROUNDED_CARD -> 180
    LocalBannerStyle.IMMERSIVE -> 210
    LocalBannerStyle.IMMERSIVE_GLASS -> 220
    LocalBannerStyle.GLASS_POSTER -> 206
    LocalBannerStyle.AURORA_AMBIENT -> 96
}

internal fun defaultLocalBannerStyleConfig(style: LocalBannerStyle): LocalBannerStyleConfig =
    LocalBannerStyleConfig(heightDp = defaultLocalBannerHeightDp(style)).normalized()

enum class AppGlassMaterial(val preferenceValue: String) {
    GLASS("glass"),
    HYPER_GLASS("hyper_glass"),
    SOFT_GLASS("soft_glass"),
    ALIVE("alive"),
    SOLID("solid");

    companion object {
        /**
         * 全局材质不再单独保存，完全由底部导航栏样式派生：
         * 液态玻璃走 Liquid Glass；HyperOS 底部归柔光玻璃，其余旧样式也已迁移到 HyperOS 底部。
         */
        fun forNavigation(navigation: String?): AppGlassMaterial = when (navigation) {
            "liquid_glass" -> GLASS
            // 流畅材质：关闭全部实时模糊采样与高级材质，由底部栏/迷你播放器等自带的纯色半透明表面接管。
            "smooth" -> SOLID
            else -> SOFT_GLASS
        }
    }
}

enum class LiquidGlassVersion(val number: Int) {
    V26(26),
    V27(27);

    companion object {
        fun fromPreference(value: Int): LiquidGlassVersion = entries.firstOrNull { it.number == value } ?: V26
    }
}

enum class SettingsIconStyle(val preferenceValue: String) {
    NONE("none"),
    ELEMENT("element"),
    ROUNDED("rounded"),
    CIRCLE("circle"),
    HOLLOW("hollow");

    companion object {
        fun fromPreference(value: String?): SettingsIconStyle =
            entries.firstOrNull { it.preferenceValue == value } ?: ROUNDED
    }
}

enum class UiScalePreset(val percent: Int?) {
    PERCENT_50(50),
    PERCENT_75(75),
    PERCENT_100(DEFAULT_UI_SCALE_PERCENT),
    PERCENT_125(125),
    PERCENT_150(150),
    CUSTOM(null);

    companion object {
        fun fromPreference(value: String?): UiScalePreset =
            entries.firstOrNull { it.name == value } ?: PERCENT_100
    }
}

enum class BottomNavigationTab(val key: String) {
    HOME("home"),
    CLOUD("cloud"),
    LOCAL("local"),
    MY("my"),
    GUESS("guess");

    companion object {
        val defaults = setOf(HOME, CLOUD, MY, GUESS)

        /** 1.0.2 之前的默认页签，用于给未自定义过的旧配置补上新增页签。 */
        internal val legacyDefaultKeys = setOf(HOME.key, CLOUD.key, LOCAL.key)
    }
}

data class Appearance(
    val navigation: String = "hyper_os",
    val liquidGlassVersion: LiquidGlassVersion = LiquidGlassVersion.V26,
    val settingsIconStyle: SettingsIconStyle = SettingsIconStyle.ROUNDED,
    val navigationOffsetDp: Int = 0,
    val uiScalePreset: UiScalePreset = UiScalePreset.PERCENT_100,
    val customUiScalePercentHundredths: Int = DEFAULT_UI_SCALE_PERCENT * 100,
    val labels: String = "icon_and_text",
    val predictive: Boolean = true,
    val maxBackProgress: Float = .9f,
    /** 一镜展开动画总开关；关闭后回到经典的滑动+淡入页面切换。 */
    val seamlessAnimationEnabled: Boolean = true,
    /** 一镜展开动画速率倍率（1=默认），作用于展开/收起弹簧刚度。 */
    val seamlessSpeed: Float = 1f,
    /** 一镜展开背景压暗强度（0..0.6）。 */
    val seamlessDim: Float = DEFAULT_SEAMLESS_DIM,
    /** 一镜展开 3D 透视倾斜。 */
    val seamlessTilt: Boolean = true,
    /** 一镜展开/收起时对底层页面做渐变背景模糊。 */
    val seamlessBackdropBlur: Boolean = true,
    /** 仅一镜转场期间使用高刷，其余时间把窗口刷新率限制为 60Hz（省电）。 */
    val limitIdleRefresh60: Boolean = false,
    val theme: String = "system",
    val uiStyle: String = "hyper",
    val colorExtractionMode: ColorExtractionMode = ColorExtractionMode.OFF,
    val color: String = "system",
    val customColor: Int = 0xFF7962D9.toInt(),
    val palette: Int = 0,
    val colorSpec: Int = 0,
    /** 设置页与底栏页面的背景色来源；默认沿用原系统分组灰。 */
    val pageBackgroundMode: PageBackgroundMode = PageBackgroundMode.DEFAULT,
    val pageBackgroundColor: Int = 0xFFF2F2F7.toInt(),
    /** 底栏导航页顶部标题：收缩（小标题单行）/ 正常（大标题可滚动收起）/ 隐藏。 */
    val navigationTitleMode: NavigationTitleMode = NavigationTitleMode.NORMAL,
    val language: String = "zh",
    val homeContent: String = "kugou",
    val whitelist: Boolean = false,
    val durationFilter: Boolean = false,
    val minimumSeconds: Int = 0,
    val blacklist: Set<String> = emptySet(),
    val filenameBlockRules: FilenameBlockRules = FilenameBlockRules(),
    val disableAdvancedMaterial: Boolean = false,
    val adaptIrregularCovers: Boolean = false,
    /** Which cloud provider(s) the Cloud tab shows: "netease", "qq", "kugou" or "all". */
    val cloudSource: String = "kugou",
    /** Aura+: providers displayed on the Cloud tab (subset of netease/qq/kugou). Empty = legacy single-source behavior. */
    val cloudDisplaySources: Set<String> = emptySet(),
    /** Aura+: independent playback provider for cloud songs; "" = follow display source. */
    val playbackSource: String = "",
    /** Cloud search provider, independent of the providers displayed in the Cloud tab. */
    val cloudSearchSource: String = "kugou",
    /** Pure local player mode: hides and disables every cloud feature. */
    val cloudDisabled: Boolean = false,
    val heartbeatEnabled: Boolean = true,
    val neteaseScrobbleEnabled: Boolean = true,
    val neteaseShowVipBadge: Boolean = false,
    val neteaseShowCloudUpload: Boolean = false,
    val qqShowVipBadge: Boolean = false,
    /** 只展示酷狗概念版，隐藏网易云与 QQ 音乐入口。 */
    val kugouOnly: Boolean = false,
    val kugouShowVipBadge: Boolean = false,
    val cloudShowVipLevel: Boolean = false,
    val localAvatarPath: String = "",
    val localUserName: String = "",
    val localHomeSignature: String = "",
    val localBannerStyle: LocalBannerStyle = LocalBannerStyle.NONE,
    val localBannerPath: String = "",
    val localBannerMotionPlayMode: BannerMotionPlayMode = BannerMotionPlayMode.LOOP,
    val localBannerGlassRefraction: Int = 100,
    val localBannerGlassBlur: Int = 100,
    val localBannerGlassOpacity: Int = 100,
    val localBannerGlassHighlight: Int = 100,
    val localBannerGlassCorner: Int = 0,
    val localBannerGlassDispersion: Boolean = true,
    val localBannerStyleConfigs: Map<LocalBannerStyle, LocalBannerStyleConfig> = emptyMap(),
    val neteaseBannerConfig: HomeBannerConfig = HomeBannerConfig(),
    val qqBannerConfig: HomeBannerConfig = HomeBannerConfig(),
    val kugouBannerConfig: HomeBannerConfig = HomeBannerConfig(),
    val neteaseHomeLayout: HomeSectionLayoutConfig = HomeSectionLayoutConfig().normalized(HomeSectionTarget.NETEASE),
    val qqHomeLayout: HomeSectionLayoutConfig = HomeSectionLayoutConfig().normalized(HomeSectionTarget.QQ),
    val kugouHomeLayout: HomeSectionLayoutConfig = HomeSectionLayoutConfig().normalized(HomeSectionTarget.KUGOU),
    val homeSidebar: HomeSidebarConfig = HomeSidebarConfig(),
    val search: SearchSettingsConfig = SearchSettingsConfig(),
    val bottomNavigationTabs: Set<BottomNavigationTab> = BottomNavigationTab.defaults,
    /** 用户拖动排序后的页签顺序；为空时按枚举默认顺序。 */
    val bottomNavigationOrder: List<BottomNavigationTab> = emptyList(),
    /** 媒体通知左右两个自定义按钮动作；默认左=悬浮歌词（与旧行为一致），右=无。 */
    val notificationLeftButton: NotificationButtonAction = NotificationButtonAction.FLOATING_LYRICS,
    val notificationRightButton: NotificationButtonAction = NotificationButtonAction.NONE,
) {
    /** 全局玻璃材质跟随底部导航栏样式，设置里不再单独提供入口。 */
    val appGlassMaterial: AppGlassMaterial get() = AppGlassMaterial.forNavigation(navigation)
    val monet: Boolean get() = colorExtractionMode == ColorExtractionMode.MONET
    val isOklabColor: Boolean get() = colorExtractionMode == ColorExtractionMode.OKLAB
    val dynamicColorEnabled: Boolean get() = colorExtractionMode != ColorExtractionMode.OFF
    internal val uiScale: Float get() = uiScalePreset.percent?.let { it / 100f }
        ?: (customUiScalePercentHundredths / 10_000f)

    fun visibleBottomNavigationTabs(): List<BottomNavigationTab> {
        val visible = BottomNavigationTab.entries.filter { tab ->
            tab in bottomNavigationTabs && !(cloudDisabled && (tab == BottomNavigationTab.CLOUD || tab == BottomNavigationTab.GUESS))
        }
        val ordered = if (bottomNavigationOrder.isEmpty()) {
            visible
        } else {
            val rank = bottomNavigationOrder.withIndex().associate { (index, tab) -> tab to index }
            visible.sortedBy { rank[it] ?: Int.MAX_VALUE }
        }
        return ordered.ifEmpty { listOf(BottomNavigationTab.HOME) }
    }

    /** 把某个页签前后移动一格，返回新的顺序。 */
    fun moveBottomNavigationTab(tab: BottomNavigationTab, forward: Boolean): List<BottomNavigationTab> {
        val order = visibleBottomNavigationTabs().toMutableList()
        val index = order.indexOf(tab)
        if (index < 0) return bottomNavigationOrder
        val target = (index + if (forward) -1 else 1).coerceIn(0, order.lastIndex)
        if (target == index) return if (bottomNavigationOrder.isEmpty()) order else bottomNavigationOrder
        order.removeAt(index)
        order.add(target, tab)
        return order
    }

    fun bannerStyleConfig(style: LocalBannerStyle): LocalBannerStyleConfig =
        (localBannerStyleConfigs[style] ?: defaultLocalBannerStyleConfig(style)).normalized()

    fun withBannerStyleConfig(
        style: LocalBannerStyle,
        transform: (LocalBannerStyleConfig) -> LocalBannerStyleConfig,
    ): Appearance {
        val updated = transform(bannerStyleConfig(style)).normalized()
        return copy(localBannerStyleConfigs = localBannerStyleConfigs + (style to updated))
    }

    fun bannerConfig(target: HomeBannerTarget): HomeBannerConfig = when (target) {
        HomeBannerTarget.LOCAL -> HomeBannerConfig(
            style = localBannerStyle,
            imagePath = localBannerPath,
            motionPlayMode = localBannerMotionPlayMode,
            styleConfigs = localBannerStyleConfigs,
        )
        HomeBannerTarget.NETEASE -> neteaseBannerConfig
        HomeBannerTarget.QQ -> qqBannerConfig
        HomeBannerTarget.KUGOU -> kugouBannerConfig
    }

    fun withBannerConfig(
        target: HomeBannerTarget,
        transform: (HomeBannerConfig) -> HomeBannerConfig,
    ): Appearance = when (target) {
        HomeBannerTarget.LOCAL -> {
            val next = transform(bannerConfig(HomeBannerTarget.LOCAL))
            copy(
                localBannerStyle = next.style,
                localBannerPath = next.imagePath,
                localBannerMotionPlayMode = next.motionPlayMode,
                localBannerStyleConfigs = next.styleConfigs.mapValues { (_, cfg) -> cfg.normalized() },
            )
        }
        HomeBannerTarget.NETEASE -> {
            val next = transform(neteaseBannerConfig)
            copy(neteaseBannerConfig = next.copy(styleConfigs = next.styleConfigs.mapValues { (_, cfg) -> cfg.normalized() }))
        }
        HomeBannerTarget.QQ -> {
            val next = transform(qqBannerConfig)
            copy(qqBannerConfig = next.copy(styleConfigs = next.styleConfigs.mapValues { (_, cfg) -> cfg.normalized() }))
        }
        HomeBannerTarget.KUGOU -> {
            val next = transform(kugouBannerConfig)
            copy(kugouBannerConfig = next.copy(styleConfigs = next.styleConfigs.mapValues { (_, cfg) -> cfg.normalized() }))
        }
    }

    fun homeLayout(target: HomeSectionTarget): HomeSectionLayoutConfig = when (target) {
        HomeSectionTarget.NETEASE -> neteaseHomeLayout.normalized(HomeSectionTarget.NETEASE)
        HomeSectionTarget.QQ -> qqHomeLayout.normalized(HomeSectionTarget.QQ)
        HomeSectionTarget.KUGOU -> kugouHomeLayout.normalized(HomeSectionTarget.KUGOU)
    }

    fun withHomeLayout(
        target: HomeSectionTarget,
        transform: (HomeSectionLayoutConfig) -> HomeSectionLayoutConfig,
    ): Appearance = when (target) {
        HomeSectionTarget.NETEASE -> copy(
            neteaseHomeLayout = transform(homeLayout(HomeSectionTarget.NETEASE)).normalized(HomeSectionTarget.NETEASE),
        )
        HomeSectionTarget.QQ -> copy(
            qqHomeLayout = transform(homeLayout(HomeSectionTarget.QQ)).normalized(HomeSectionTarget.QQ),
        )
        HomeSectionTarget.KUGOU -> copy(
            kugouHomeLayout = transform(homeLayout(HomeSectionTarget.KUGOU)).normalized(HomeSectionTarget.KUGOU),
        )
    }
}

class AuraSettings(context: Context) {
    private val appContext = context.applicationContext
    var previewColor by mutableStateOf<Int?>(null)
    /** 页面背景色选择器拖动时的预览色，不写入设置。 */
    var previewPageBackgroundColor by mutableStateOf<Int?>(null)
    private val prefs = context.getSharedPreferences("aura.settings", Context.MODE_PRIVATE)
    var value by mutableStateOf(read()); private set
    private fun read(): Appearance {
        val legacyRefraction = prefs.getInt("localBannerGlassRefraction", 100).coerceIn(0, 200)
        val legacyBlur = prefs.getInt("localBannerGlassBlur", 100).coerceIn(0, 300)
        val legacyOpacity = prefs.getInt("localBannerGlassOpacity", 100).coerceIn(0, 250)
        val legacyHighlight = prefs.getInt("localBannerGlassHighlight", 100).coerceIn(0, 200)
        val legacyCorner = prefs.getInt("localBannerGlassCorner", 0).coerceIn(-64, 96)
        val legacyDispersion = prefs.getBoolean("localBannerGlassDispersion", true)
        val hasLegacyGlassOverrides = prefs.contains("localBannerGlassRefraction") ||
            prefs.contains("localBannerGlassBlur") ||
            prefs.contains("localBannerGlassOpacity") ||
            prefs.contains("localBannerGlassHighlight") ||
            prefs.contains("localBannerGlassCorner") ||
            prefs.contains("localBannerGlassDispersion")
        val legacyGlassTemplate = LocalBannerStyleConfig(
            glassRefraction = legacyRefraction,
            glassBlur = legacyBlur,
            glassOpacity = legacyOpacity,
            glassHighlight = legacyHighlight,
            glassCorner = legacyCorner,
            glassDispersion = legacyDispersion,
        )
        val styleConfigs = decodeBannerStyleConfigs(
            raw = prefs.getString("localBannerStyleConfigs", null),
            legacyGlassTemplate = if (hasLegacyGlassOverrides) legacyGlassTemplate else null,
        )
        val navigationTabKeys = prefs.getStringSet("bottomNavigationTabs", null).orEmpty()
        return Appearance(
            navigation = when (prefs.getString("navigation", "hyper_os")) {
                "liquid_glass" -> "liquid_glass"
                else -> "hyper_os"
            },
            liquidGlassVersion = LiquidGlassVersion.fromPreference(prefs.getInt("liquidGlassVersion", 26)),
            settingsIconStyle = SettingsIconStyle.fromPreference(prefs.getString("settingsIconStyle", null)),
            navigationOffsetDp = prefs.getInt("navigationOffsetDp", 0).coerceIn(NAVIGATION_OFFSET_DP_RANGE),
            uiScalePreset = UiScalePreset.fromPreference(prefs.getString("uiScalePreset", null)),
            customUiScalePercentHundredths = prefs.getInt("customUiScalePercentHundredths", DEFAULT_UI_SCALE_PERCENT * 100)
                .coerceIn(UI_SCALE_PERCENT_HUNDREDTHS_RANGE),
            labels = prefs.getString("labels", "icon_and_text")!!,
            predictive = prefs.getBoolean("predictive", true),
            maxBackProgress = prefs.getFloat("backMaximum", .9f).coerceIn(.1f, 1f),
            seamlessAnimationEnabled = prefs.getBoolean("seamlessAnimationEnabled", true),
            seamlessSpeed = prefs.getFloat("seamlessSpeed", 1f).coerceIn(SEAMLESS_SPEED_RANGE),
            seamlessDim = prefs.getFloat("seamlessDim", DEFAULT_SEAMLESS_DIM).coerceIn(SEAMLESS_DIM_RANGE),
            seamlessTilt = prefs.getBoolean("seamlessTilt", true),
            seamlessBackdropBlur = prefs.getBoolean("seamlessBackdropBlur", true),
            limitIdleRefresh60 = prefs.getBoolean("limitIdleRefresh60", false),
            theme = prefs.getString("theme", "system")!!,
            uiStyle = normalizeUiStyle(prefs.getString("uiStyle", "hyper")),
            colorExtractionMode = ColorExtractionMode.fromPref(
                raw = prefs.getString("colorExtractionMode", null),
                legacyMonet = prefs.getBoolean("monet", false),
            ),
            color = prefs.getString("color", "system")!!,
            customColor = prefs.getInt("customColor", 0xFF7962D9.toInt()),
            palette = prefs.getInt("palette", 0), colorSpec = prefs.getInt("colorSpec", 0),
            pageBackgroundMode = PageBackgroundMode.fromPreference(prefs.getString("pageBackgroundMode", null)),
            pageBackgroundColor = prefs.getInt("pageBackgroundColor", 0xFFF2F2F7.toInt()),
            navigationTitleMode = NavigationTitleMode.fromPreference(prefs.getString("navigationTitleMode", null)),
            language = prefs.getString("language", "zh")!!,
            homeContent = normalizeHomeContent(prefs.getString("homeContent", null)),
            whitelist = prefs.getBoolean("whitelist", false),
            durationFilter = prefs.getBoolean("durationFilter", false),
            minimumSeconds = prefs.getInt("minimumSeconds", 0).coerceIn(SCAN_MINIMUM_SECONDS_RANGE),
            blacklist = prefs.getStringSet("blacklist", emptySet())!!.toSet(),
            filenameBlockRules = FilenameBlockRules(
                enabled = prefs.getBoolean("filenameBlockEnabled", true),
                keywords = prefs.getString("filenameBlockKeywords", "").orEmpty(),
                patterns = prefs.getString("filenameBlockPatterns", "").orEmpty(),
            ),
            disableAdvancedMaterial = prefs.getBoolean("disableAdvancedMaterial", false),
            adaptIrregularCovers = prefs.getBoolean("adaptIrregularCovers", false),
            cloudSource = prefs.getString("cloudSource", "kugou")!!.takeIf { it in setOf("netease", "qq", "kugou", "all") } ?: "kugou",
            cloudDisplaySources = (prefs.getStringSet("cloudDisplaySources", null) ?: emptySet())
                .filter { it == "netease" || it == "qq" || it == "kugou" }.toSortedSet(),
            playbackSource = prefs.getString("playbackSource", "")!!.takeIf { it == "netease" || it == "qq" || it == "kugou" } ?: "",
            cloudSearchSource = normalizeCloudSearchSource(prefs.getString("cloudSearchSource", null), prefs.getString("cloudSource", "kugou")),
            cloudDisabled = prefs.getBoolean("cloudDisabled", false),
            heartbeatEnabled = prefs.getBoolean("heartbeatEnabled", true),
            neteaseScrobbleEnabled = prefs.getBoolean("neteaseScrobbleEnabled", true),
            neteaseShowVipBadge = prefs.getBoolean("neteaseShowVipBadge", false),
            neteaseShowCloudUpload = !prefs.getBoolean("cloudDisabled", false) &&
                prefs.getBoolean("neteaseShowCloudUpload", false),
            qqShowVipBadge = prefs.getBoolean("qqShowVipBadge", false),
            kugouOnly = prefs.getBoolean("kugouOnly", true),
            kugouShowVipBadge = prefs.getBoolean("kugouShowVipBadge", false),
            cloudShowVipLevel = prefs.getBoolean("cloudShowVipLevel", false),
            localAvatarPath = prefs.getString("localAvatarPath", "").orEmpty(),
            localUserName = prefs.getString("localUserName", "").orEmpty(),
            localHomeSignature = prefs.getString("localHomeSignature", "").orEmpty(),
            localBannerStyle = LocalBannerStyle.entries.firstOrNull { it.name == prefs.getString("localBannerStyle", null) }
                ?: LocalBannerStyle.NONE,
            localBannerPath = prefs.getString("localBannerPath", "").orEmpty(),
            localBannerMotionPlayMode = BannerMotionPlayMode.entries.firstOrNull {
                it.name == prefs.getString("localBannerMotionPlayMode", null)
            } ?: BannerMotionPlayMode.LOOP,
            localBannerGlassRefraction = legacyRefraction,
            localBannerGlassBlur = legacyBlur,
            localBannerGlassOpacity = legacyOpacity,
            localBannerGlassHighlight = legacyHighlight,
            localBannerGlassCorner = legacyCorner,
            localBannerGlassDispersion = legacyDispersion,
            localBannerStyleConfigs = styleConfigs,
            neteaseBannerConfig = decodeHomeBannerConfig(prefs.getString("neteaseBannerConfig", null)),
            qqBannerConfig = decodeHomeBannerConfig(prefs.getString("qqBannerConfig", null)),
            kugouBannerConfig = decodeHomeBannerConfig(prefs.getString("kugouBannerConfig", null)),
            neteaseHomeLayout = decodeHomeSectionLayout(prefs.getString("neteaseHomeLayout", null), HomeSectionTarget.NETEASE),
            qqHomeLayout = decodeHomeSectionLayout(prefs.getString("qqHomeLayout", null), HomeSectionTarget.QQ),
            kugouHomeLayout = decodeHomeSectionLayout(prefs.getString("kugouHomeLayout", null), HomeSectionTarget.KUGOU),
            homeSidebar = decodeHomeSidebarConfig(prefs.getString("homeSidebarConfig", null)),
            search = decodeSearchSettingsConfig(prefs.getString("searchSettingsConfig", null)),
            bottomNavigationOrder = prefs.getString("bottomNavigationOrder", null).orEmpty()
                .split(',').mapNotNull { key -> BottomNavigationTab.entries.firstOrNull { it.key == key } },
            bottomNavigationTabs = resolveBottomNavigationTabs(prefs, navigationTabKeys),
            notificationLeftButton = NotificationButtonAction.fromPreference(
                prefs.getString("notificationLeftButton", null),
                NotificationButtonAction.FLOATING_LYRICS,
            ),
            notificationRightButton = NotificationButtonAction.fromPreference(
                prefs.getString("notificationRightButton", null),
            ),
        ).let { loaded ->
            val source = loaded.cloudSource.takeIf { it in setOf("netease", "qq", "kugou", "all") } ?: "kugou"
            loaded.copy(
                cloudDisplaySources = loaded.cloudDisplaySources.filter { it == "netease" || it == "qq" || it == "kugou" }.toSortedSet(),
                playbackSource = loaded.playbackSource.takeIf { it == "netease" || it == "qq" || it == "kugou" } ?: "",
                kugouOnly = source == "kugou",
                homeContent = if (loaded.cloudDisabled) "local"
                    else loaded.homeContent.takeIf { it in homeContentSources } ?: source.takeIf { it != "all" } ?: "kugou",
                cloudSource = source,
                cloudSearchSource = normalizeCloudSearchSource(loaded.cloudSearchSource, source),
            )
        }
    }

    /**
     * 读取底栏页签。旧版迁移只在「真正的旧默认配置」上执行一次：
     * 以前用 `legacyDefaultKeys.all { it in stored }` 判断，任何包含 首页/云端/本地 的
     * 自定义组合（例如把「猜你喜欢」换成「本地」、或调过顺序）都会被强行重置回默认，
     * 表现为重启后「本地」页签消失、顺序错乱。
     */
    private fun resolveBottomNavigationTabs(
        prefs: android.content.SharedPreferences,
        keys: Set<String>,
    ): Set<BottomNavigationTab> {
        val stored = BottomNavigationTab.entries.filter { it.key in keys }.toSet()
        if (stored.isEmpty()) return BottomNavigationTab.defaults
        val storedKeys = stored.mapTo(mutableSetOf()) { it.key }
        val migrated = prefs.getBoolean("bottomNavigationLegacyMigrated", false)
        val reordered = !prefs.getString("bottomNavigationOrder", null).isNullOrBlank()
        if (!migrated && !reordered && storedKeys == BottomNavigationTab.legacyDefaultKeys) {
            // 只迁一次并把结果写回，避免第二次启动又读回旧值把默认页签顶掉。
            val defaults = BottomNavigationTab.defaults
            prefs.edit()
                .putStringSet("bottomNavigationTabs", defaults.mapTo(mutableSetOf()) { it.key })
                .putBoolean("bottomNavigationLegacyMigrated", true)
                .apply()
            return defaults
        }
        return stored
    }

    fun update(transform: (Appearance) -> Appearance) {
        val v = transform(value).let {
            val source = it.cloudSource.takeIf { s -> s in setOf("netease", "qq", "kugou", "all") } ?: "kugou"
            it.copy(
                cloudDisplaySources = it.cloudDisplaySources.filter { d -> d == "netease" || d == "qq" || d == "kugou" }.toSortedSet(),
                playbackSource = it.playbackSource.takeIf { s -> s == "netease" || s == "qq" || s == "kugou" } ?: "",
                kugouOnly = source == "kugou",
                cloudSource = source,
                cloudSearchSource = normalizeCloudSearchSource(it.cloudSearchSource, source),
                uiStyle = normalizeUiStyle(it.uiStyle),
                neteaseShowCloudUpload = !it.cloudDisabled && it.neteaseShowCloudUpload,
                navigationOffsetDp = it.navigationOffsetDp.coerceIn(NAVIGATION_OFFSET_DP_RANGE),
                seamlessSpeed = it.seamlessSpeed.coerceIn(SEAMLESS_SPEED_RANGE),
                seamlessDim = it.seamlessDim.coerceIn(SEAMLESS_DIM_RANGE),
                customUiScalePercentHundredths = it.customUiScalePercentHundredths.coerceIn(UI_SCALE_PERCENT_HUNDREDTHS_RANGE),
                bottomNavigationTabs = it.bottomNavigationTabs.ifEmpty { BottomNavigationTab.defaults },
                homeContent = if (it.cloudDisabled) "local" else it.homeContent.takeIf { h -> h in homeContentSources } ?: source.takeIf { s -> s != "all" } ?: "kugou",
                minimumSeconds = it.minimumSeconds.coerceIn(SCAN_MINIMUM_SECONDS_RANGE),
                localBannerGlassRefraction = it.localBannerGlassRefraction.coerceIn(0, 200),
                localBannerGlassBlur = it.localBannerGlassBlur.coerceIn(0, 300),
                localBannerGlassOpacity = it.localBannerGlassOpacity.coerceIn(0, 250),
                localBannerGlassHighlight = it.localBannerGlassHighlight.coerceIn(0, 200),
                localBannerGlassCorner = it.localBannerGlassCorner.coerceIn(-64, 96),
                localBannerStyleConfigs = it.localBannerStyleConfigs.mapValues { (_, cfg) -> cfg.normalized() },
                neteaseBannerConfig = it.neteaseBannerConfig.copy(
                    styleConfigs = it.neteaseBannerConfig.styleConfigs.mapValues { (_, cfg) -> cfg.normalized() },
                ),
                qqBannerConfig = it.qqBannerConfig.copy(
                    styleConfigs = it.qqBannerConfig.styleConfigs.mapValues { (_, cfg) -> cfg.normalized() },
                ),
                kugouBannerConfig = it.kugouBannerConfig.copy(
                    styleConfigs = it.kugouBannerConfig.styleConfigs.mapValues { (_, cfg) -> cfg.normalized() },
                ),
                neteaseHomeLayout = it.neteaseHomeLayout.normalized(HomeSectionTarget.NETEASE),
                qqHomeLayout = it.qqHomeLayout.normalized(HomeSectionTarget.QQ),
                kugouHomeLayout = it.kugouHomeLayout.normalized(HomeSectionTarget.KUGOU),
                homeSidebar = it.homeSidebar.normalized(),
                search = it.search.normalized())
        }
        prefs.edit().putString("navigation", v.navigation).putString("labels", v.labels)
            .putInt("liquidGlassVersion", v.liquidGlassVersion.number)
            .putString("settingsIconStyle", v.settingsIconStyle.preferenceValue)
            .putInt("navigationOffsetDp", v.navigationOffsetDp)
            .putString("uiScalePreset", v.uiScalePreset.name)
            .putInt("customUiScalePercentHundredths", v.customUiScalePercentHundredths)
            .putStringSet("bottomNavigationTabs", v.bottomNavigationTabs.mapTo(mutableSetOf()) { it.key })
            .putString("bottomNavigationOrder", v.bottomNavigationOrder.joinToString(",") { it.key })
            .putBoolean("bottomNavigationLegacyMigrated", true)
            .putBoolean("predictive", v.predictive).putFloat("backMaximum", v.maxBackProgress)
            .putBoolean("seamlessAnimationEnabled", v.seamlessAnimationEnabled)
            .putFloat("seamlessSpeed", v.seamlessSpeed).putFloat("seamlessDim", v.seamlessDim)
            .putBoolean("seamlessTilt", v.seamlessTilt)
            .putBoolean("seamlessBackdropBlur", v.seamlessBackdropBlur)
            .putBoolean("limitIdleRefresh60", v.limitIdleRefresh60)
            .putString("theme", v.theme).putString("uiStyle", v.uiStyle)
            .putString("colorExtractionMode", v.colorExtractionMode.prefValue)
            .putBoolean("monet", v.colorExtractionMode == ColorExtractionMode.MONET)
            .putString("color", v.color)
            .putInt("customColor", v.customColor).putInt("palette", v.palette).putInt("colorSpec", v.colorSpec)
            .putString("pageBackgroundMode", v.pageBackgroundMode.prefValue)
            .putInt("pageBackgroundColor", v.pageBackgroundColor)
            .putString("navigationTitleMode", v.navigationTitleMode.prefValue)
            .putString("language", v.language).putBoolean("whitelist", v.whitelist)
            .putString("homeContent", v.homeContent)
            .putBoolean("durationFilter", v.durationFilter).putInt("minimumSeconds", v.minimumSeconds)
            .putStringSet("blacklist", v.blacklist)
            .putBoolean("filenameBlockEnabled", v.filenameBlockRules.enabled)
            .putString("filenameBlockKeywords", v.filenameBlockRules.keywords)
            .putString("filenameBlockPatterns", v.filenameBlockRules.patterns)
            .putBoolean("disableAdvancedMaterial", v.disableAdvancedMaterial)
            .putBoolean("adaptIrregularCovers", v.adaptIrregularCovers)
            .putString("cloudSource", v.cloudSource).putString("cloudSearchSource", v.cloudSearchSource)
            .putStringSet("cloudDisplaySources", v.cloudDisplaySources)
            .putString("playbackSource", v.playbackSource)
            .putBoolean("cloudDisabled", v.cloudDisabled).putBoolean("heartbeatEnabled", v.heartbeatEnabled)
            .putBoolean("neteaseScrobbleEnabled", v.neteaseScrobbleEnabled)
            .putBoolean("neteaseShowVipBadge", v.neteaseShowVipBadge)
            .putBoolean("neteaseShowCloudUpload", v.neteaseShowCloudUpload)
            .putBoolean("qqShowVipBadge", v.qqShowVipBadge)
            .putBoolean("cloudShowVipLevel", v.cloudShowVipLevel)
            .putString("localAvatarPath", v.localAvatarPath)
            .putString("localUserName", v.localUserName)
            .putString("localHomeSignature", v.localHomeSignature)
            .putString("localBannerStyle", v.localBannerStyle.name)
            .putString("localBannerPath", v.localBannerPath)
            .putString("localBannerMotionPlayMode", v.localBannerMotionPlayMode.name)
            .putInt("localBannerGlassRefraction", v.localBannerGlassRefraction)
            .putInt("localBannerGlassBlur", v.localBannerGlassBlur)
            .putInt("localBannerGlassOpacity", v.localBannerGlassOpacity)
            .putInt("localBannerGlassHighlight", v.localBannerGlassHighlight)
            .putInt("localBannerGlassCorner", v.localBannerGlassCorner)
            .putBoolean("localBannerGlassDispersion", v.localBannerGlassDispersion)
            .putString("localBannerStyleConfigs", encodeBannerStyleConfigs(v.localBannerStyleConfigs))
            .putString("neteaseBannerConfig", encodeHomeBannerConfig(v.neteaseBannerConfig))
            .putString("qqBannerConfig", encodeHomeBannerConfig(v.qqBannerConfig))
            .putString("kugouBannerConfig", encodeHomeBannerConfig(v.kugouBannerConfig))
            .putString("neteaseHomeLayout", encodeHomeSectionLayout(v.neteaseHomeLayout, HomeSectionTarget.NETEASE))
            .putString("qqHomeLayout", encodeHomeSectionLayout(v.qqHomeLayout, HomeSectionTarget.QQ))
            .putString("kugouHomeLayout", encodeHomeSectionLayout(v.kugouHomeLayout, HomeSectionTarget.KUGOU))
            .putBoolean("kugouOnly", v.kugouOnly)
            .putBoolean("kugouShowVipBadge", v.kugouShowVipBadge)
            .putString("homeSidebarConfig", encodeHomeSidebarConfig(v.homeSidebar))
            .putString("searchSettingsConfig", encodeSearchSettingsConfig(v.search))
            .putString("notificationLeftButton", v.notificationLeftButton.prefValue)
            .putString("notificationRightButton", v.notificationRightButton.prefValue)
            .apply()
        value = v
        btm.m.auraplayer.widget.WidgetUpdateCoordinator.requestUpdate(appContext)
    }

    companion object {
        internal fun decodeBannerStyleConfigs(
            raw: String?,
            legacyGlassTemplate: LocalBannerStyleConfig? = null,
        ): Map<LocalBannerStyle, LocalBannerStyleConfig> {
            val json = raw?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            return LocalBannerStyle.entries.filter { it != LocalBannerStyle.NONE }.associateWith { style ->
                val defaults = defaultLocalBannerStyleConfig(style)
                val base = if (legacyGlassTemplate != null &&
                    (style == LocalBannerStyle.GLASS_POSTER || style == LocalBannerStyle.IMMERSIVE_GLASS)
                ) {
                    legacyGlassTemplate.copy(heightDp = defaults.heightDp).normalized()
                } else {
                    defaults
                }
                val item = json?.optJSONObject(style.name) ?: return@associateWith base
                val bgStyle = HomeBackgroundStyle.entries.firstOrNull {
                    it.name == item.optString("backgroundStyle")
                } ?: base.backgroundStyle
                base.copy(
                    heightDp = item.optInt("heightDp", base.heightDp),
                    glassRefraction = item.optInt("glassRefraction", base.glassRefraction),
                    glassBlur = item.optInt("glassBlur", base.glassBlur),
                    glassOpacity = item.optInt("glassOpacity", base.glassOpacity),
                    glassHighlight = item.optInt("glassHighlight", base.glassHighlight),
                    glassCorner = item.optInt("glassCorner", base.glassCorner),
                    glassDispersion = item.optBoolean("glassDispersion", base.glassDispersion),
                    backgroundStyle = bgStyle,
                    backgroundBlurDp = item.optInt("backgroundBlurDp", base.backgroundBlurDp),
                ).normalized()
            }
        }

        internal fun encodeBannerStyleConfigs(configs: Map<LocalBannerStyle, LocalBannerStyleConfig>): String =
            encodeBannerStyleConfigsJson(configs).toString()

        private fun encodeBannerStyleConfigsJson(configs: Map<LocalBannerStyle, LocalBannerStyleConfig>): JSONObject =
            JSONObject().apply {
                LocalBannerStyle.entries.filter { it != LocalBannerStyle.NONE }.forEach { style ->
                    val cfg = (configs[style] ?: defaultLocalBannerStyleConfig(style)).normalized()
                    put(style.name, JSONObject().apply {
                        put("heightDp", cfg.heightDp)
                        put("glassRefraction", cfg.glassRefraction)
                        put("glassBlur", cfg.glassBlur)
                        put("glassOpacity", cfg.glassOpacity)
                        put("glassHighlight", cfg.glassHighlight)
                        put("glassCorner", cfg.glassCorner)
                        put("glassDispersion", cfg.glassDispersion)
                        put("backgroundStyle", cfg.backgroundStyle.name)
                        put("backgroundBlurDp", cfg.backgroundBlurDp)
                    })
                }
            }

        internal fun decodeHomeBannerConfig(raw: String?): HomeBannerConfig {
            val json = raw?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: return HomeBannerConfig()
            val style = LocalBannerStyle.entries.firstOrNull { it.name == json.optString("style") }
                ?: LocalBannerStyle.NONE
            val imagePath = json.optString("imagePath", "")
            val motionPlayMode = BannerMotionPlayMode.entries.firstOrNull {
                it.name == json.optString("motionPlayMode")
            } ?: BannerMotionPlayMode.LOOP
            val styleConfigs = decodeBannerStyleConfigs(json.optJSONObject("styleConfigs")?.toString())
            return HomeBannerConfig(
                style = style,
                imagePath = imagePath,
                motionPlayMode = motionPlayMode,
                styleConfigs = styleConfigs,
            )
        }

        internal fun encodeHomeBannerConfig(config: HomeBannerConfig): String =
            JSONObject().apply {
                put("style", config.style.name)
                put("imagePath", config.imagePath)
                put("motionPlayMode", config.motionPlayMode.name)
                put("styleConfigs", encodeBannerStyleConfigsJson(config.styleConfigs))
            }.toString()

        internal fun decodeHomeSectionLayout(raw: String?, target: HomeSectionTarget): HomeSectionLayoutConfig {
            val json = raw?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: return HomeSectionLayoutConfig().normalized(target)
            val orderArray = json.optJSONArray("order")
            val order = buildList {
                if (orderArray != null) {
                    for (i in 0 until orderArray.length()) {
                        orderArray.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }
            val hiddenArray = json.optJSONArray("hidden")
            val hidden = buildSet {
                if (hiddenArray != null) {
                    for (i in 0 until hiddenArray.length()) {
                        hiddenArray.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }
            return HomeSectionLayoutConfig(order = order, hidden = hidden).normalized(target)
        }

        internal fun encodeHomeSectionLayout(config: HomeSectionLayoutConfig, target: HomeSectionTarget): String {
            val normalized = config.normalized(target)
            return JSONObject().apply {
                put("order", JSONArray(normalized.order))
                put("hidden", JSONArray(normalized.hidden.toList()))
            }.toString()
        }

        internal fun decodeHomeSidebarConfig(raw: String?): HomeSidebarConfig {
            val json = raw?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: return HomeSidebarConfig()
            val sourcesArray = json.optJSONArray("sources")
            val sources = if (sourcesArray != null) {
                buildSet {
                    for (i in 0 until sourcesArray.length()) {
                        ListeningSource.fromKey(sourcesArray.optString(i))?.let(::add)
                    }
                }.ifEmpty { ListeningSource.ALL_SET }
            } else {
                ListeningSource.ALL_SET
            }
            return HomeSidebarConfig(
                enabled = json.optBoolean("enabled", true),
                sources = sources,
                defaultPeriod = ArchivePeriod.fromKey(json.optString("defaultPeriod", null)),
                swipeGesture = if (json.has("swipeGesture")) {
                    SidebarSwipeGesture.fromKey(json.optString("swipeGesture"))
                } else if (json.optBoolean("swipeLeftToOpen", false)) {
                    SidebarSwipeGesture.LEFT
                } else {
                    SidebarSwipeGesture.DISABLED
                },
                showHeaderButton = json.optBoolean("showHeaderButton", true),
                showDurationCard = json.optBoolean("showDurationCard", true),
                showHeatmap = json.optBoolean("showHeatmap", true),
                showTopSongs = json.optBoolean("showTopSongs", true),
                topSongsLimit = json.optInt("topSongsLimit", 6),
                showTopAlbums = json.optBoolean("showTopAlbums", true),
                topAlbumsLimit = json.optInt("topAlbumsLimit", 4),
                widthPercent = json.optInt("widthPercent", 86),
                followScreenCorner = json.optBoolean("followScreenCorner", true),
                cornerRadiusDp = json.optInt("cornerRadiusDp", 28),
                showBorder = json.optBoolean("showBorder", true),
                sidebarBlurOffset = json.optInt("sidebarBlurOffset", 0),
                backdropBlur = json.optBoolean("backdropBlur", true),
                fullScreenBlurOffset = json.optInt("fullScreenBlurOffset", 0),
            ).normalized()
        }

        internal fun encodeHomeSidebarConfig(config: HomeSidebarConfig): String {
            val n = config.normalized()
            return JSONObject().apply {
                put("enabled", n.enabled)
                put("sources", JSONArray(n.sources.map { it.key }))
                put("defaultPeriod", n.defaultPeriod.key)
                put("swipeGesture", n.swipeGesture.key)
                put("showHeaderButton", n.showHeaderButton)
                put("showDurationCard", n.showDurationCard)
                put("showHeatmap", n.showHeatmap)
                put("showTopSongs", n.showTopSongs)
                put("topSongsLimit", n.topSongsLimit)
                put("showTopAlbums", n.showTopAlbums)
                put("topAlbumsLimit", n.topAlbumsLimit)
                put("widthPercent", n.widthPercent)
                put("followScreenCorner", n.followScreenCorner)
                put("cornerRadiusDp", n.cornerRadiusDp)
                put("showBorder", n.showBorder)
                put("sidebarBlurOffset", n.sidebarBlurOffset)
                put("backdropBlur", n.backdropBlur)
                put("fullScreenBlurOffset", n.fullScreenBlurOffset)
            }.toString()
        }

        internal fun decodeSearchSettingsConfig(raw: String?): SearchSettingsConfig {
            val json = raw?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: return SearchSettingsConfig()
            val sourcesArray = json.optJSONArray("sources")
            val sources = if (sourcesArray != null) {
                buildSet {
                    for (i in 0 until sourcesArray.length()) {
                        SearchContentScope.fromKey(sourcesArray.optString(i))?.let(::add)
                    }
                }.ifEmpty { SearchContentScope.ALL_SET }
            } else {
                SearchContentScope.ALL_SET
            }
            val fieldsArray = json.optJSONArray("localFields")
            val localFields = if (fieldsArray != null) {
                buildSet {
                    for (i in 0 until fieldsArray.length()) {
                        LocalSearchField.fromKey(fieldsArray.optString(i))?.let(::add)
                    }
                }.ifEmpty { LocalSearchField.DEFAULT_SET }
            } else {
                LocalSearchField.DEFAULT_SET
            }
            val defaultScope = SearchContentScope.fromKey(json.optString("defaultScope")) ?: SearchContentScope.LOCAL
            val defaultCategory = SearchCategory.entries.firstOrNull {
                it.name == json.optString("defaultCategory")
            } ?: SearchCategory.ALL
            return SearchSettingsConfig(
                sources = sources,
                defaultScope = defaultScope,
                showCategoryTabs = json.optBoolean("showCategoryTabs", true),
                defaultCategory = defaultCategory,
                localFields = localFields,
                multiKeyword = json.optBoolean("multiKeyword", true),
                ignoreCase = json.optBoolean("ignoreCase", true),
                prioritizeTitleMatch = json.optBoolean("prioritizeTitleMatch", true),
                autoFocusKeyboard = json.optBoolean("autoFocusKeyboard", true),
                restoreSearchOnBack = json.optBoolean("restoreSearchOnBack", false),
                rememberQuery = json.optBoolean("rememberQuery", true),
                rememberFilters = json.optBoolean("rememberFilters", false),
                historyEnabled = json.optBoolean("historyEnabled", true),
                historyLimit = json.optInt("historyLimit", 10),
                debounceMs = json.optInt("debounceMs", 300),
                closeOnPlay = json.optBoolean("closeOnPlay", false),
                showResultMore = json.optBoolean("showResultMore", true),
                material = SearchMaterial.fromKey(json.optString("material")),
                fullScreenBlurPercent = json.optInt("fullScreenBlurPercent", 0),
                fullScreenOpacityPercent = json.optInt("fullScreenOpacityPercent", 0),
                fullScreenDarkenPercent = json.optInt("fullScreenDarkenPercent", 30),
                searchLyrics = json.optBoolean("searchLyrics", true),
            ).normalized()
        }

        internal fun encodeSearchSettingsConfig(config: SearchSettingsConfig): String {
            val n = config.normalized()
            return JSONObject().apply {
                put("sources", JSONArray(n.sources.map { it.key }))
                put("defaultScope", n.defaultScope.key)
                put("showCategoryTabs", n.showCategoryTabs)
                put("defaultCategory", n.defaultCategory.name)
                put("localFields", JSONArray(n.localFields.map { it.key }))
                put("multiKeyword", n.multiKeyword)
                put("ignoreCase", n.ignoreCase)
                put("prioritizeTitleMatch", n.prioritizeTitleMatch)
                put("autoFocusKeyboard", n.autoFocusKeyboard)
                put("restoreSearchOnBack", n.restoreSearchOnBack)
                put("rememberQuery", n.rememberQuery)
                put("rememberFilters", n.rememberFilters)
                put("historyEnabled", n.historyEnabled)
                put("historyLimit", n.historyLimit)
                put("debounceMs", n.debounceMs)
                put("closeOnPlay", n.closeOnPlay)
                put("showResultMore", n.showResultMore)
                put("material", n.material.key)
                put("fullScreenBlurPercent", n.fullScreenBlurPercent)
                put("fullScreenOpacityPercent", n.fullScreenOpacityPercent)
                put("fullScreenDarkenPercent", n.fullScreenDarkenPercent)
                put("searchLyrics", n.searchLyrics)
            }.toString()
        }
        fun normalizeCloudSearchSource(raw: String?, previousDisplaySource: String? = null): String = when (raw) {
            "qq" -> "qq"
            "kugou" -> "kugou"
            "netease" -> "netease"
            null -> when (previousDisplaySource) {
                "qq" -> "qq"
                "kugou" -> "kugou"
                else -> "netease"
            }
            else -> "netease"
        }

        /** 将持久化或外部传入的界面风格值规范化为已支持的选项。 */
        @JvmStatic
        fun normalizeUiStyle(raw: String?): String = when (raw) {
            "material" -> "material"
            "one" -> "one"
            else -> "hyper"
        }
    }
}

class LibraryHistory(context: Context) {
    private val prefs = context.getSharedPreferences("aura.library", Context.MODE_PRIVATE)
    var revision by mutableStateOf(0); private set
    fun favorites(): Set<String> = prefs.getStringSet("favorites", emptySet())!!.toSet()
    fun toggle(song: Song) {
        val old = favorites()
        prefs.edit().putStringSet("favorites", if (song.key in old) old - song.key else old + song.key).apply()
        revision++
    }
    fun favoriteAlbums(): Set<String> = prefs.getStringSet("favorite_albums", emptySet())!!.toSet()
    fun setFavoriteAlbum(key: String, favorite: Boolean, album: CatalogAlbum? = null) {
        val old = favoriteAlbums()
        val updated = if (favorite) old + key else old - key
        val editor = prefs.edit().putStringSet("favorite_albums", updated)
        val records = runCatching { JSONObject(prefs.getString("favorite_album_records", "{}") ?: "{}") }.getOrElse { JSONObject() }
        if (favorite && album != null) {
            records.put(key, JSONObject()
                .put("id", album.id)
                .put("title", album.title)
                .put("artwork", album.artwork)
                .put("artistId", album.artistId)
                .put("artist", album.artist)
                .put("published", album.published)
                .put("count", album.count)
                .put("provider", album.provider)
                .put("remoteId", album.remoteId))
        } else if (!favorite) {
            records.remove(key)
        }
        editor.putString("favorite_album_records", records.toString()).apply()
        revision++
    }
    fun favoriteAlbumRecords(): List<CatalogAlbum> = runCatching {
        val records = JSONObject(prefs.getString("favorite_album_records", "{}") ?: "{}")
        records.keys().asSequence().mapNotNull { key ->
            records.optJSONObject(key)?.let { o ->
                CatalogAlbum(
                    id = o.optLong("id", 0L),
                    title = o.optString("title", ""),
                    artwork = o.optString("artwork", ""),
                    artistId = o.optLong("artistId", 0L),
                    artist = o.optString("artist", ""),
                    published = o.optLong("published", 0L),
                    count = o.optInt("count", 0),
                    provider = o.optString("provider", ""),
                    remoteId = o.optString("remoteId", ""),
                )
            }
        }.toList()
    }.getOrDefault(emptyList())
    fun record(song: Song) {
        prefs.edit().putLong("recent.${song.key}", System.currentTimeMillis())
            .putInt("count.${song.key}", count(song) + 1).apply()
        revision++
    }
    fun recent(song: Song) = prefs.getLong("recent.${song.key}", 0)
    fun count(song: Song) = prefs.getInt("count.${song.key}", 0)
    fun playlists(): List<LocalPlaylist> = runCatching {
        val array = JSONArray(prefs.getString("playlists", "[]"))
        List(array.length()) { i -> array.getJSONObject(i).let { o ->
            val ids = o.getJSONArray("songs")
            LocalPlaylist(o.getString("id"), o.getString("name"), List(ids.length()) { ids.getString(it) })
        } }
    }.getOrDefault(emptyList())
    fun savePlaylists(playlists: List<LocalPlaylist>) {
        val data = JSONArray()
        playlists.forEach { data.put(JSONObject().put("id", it.id).put("name", it.name).put("songs", JSONArray(it.songKeys))) }
        prefs.edit().putString("playlists", data.toString()).apply()
        revision++
    }
    fun searchHistory(): List<String> = runCatching {
        val array = JSONArray(prefs.getString("search_history", "[]"))
        buildList {
            for (i in 0 until array.length()) {
                val item = array.optString(i).trim()
                if (item.isNotEmpty() && item !in this) add(item)
            }
        }
    }.getOrDefault(emptyList())
    fun saveSearchHistory(entries: List<String>) {
        val data = JSONArray()
        entries.forEach { data.put(it) }
        prefs.edit().putString("search_history", data.toString()).apply()
        revision++
    }
}
