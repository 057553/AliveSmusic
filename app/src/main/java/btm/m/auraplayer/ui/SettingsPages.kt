package btm.m.auraplayer.ui

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.BottomNavigationTab
import btm.m.auraplayer.data.CloudAccount
import btm.m.auraplayer.data.HomeBannerTarget
import btm.m.auraplayer.data.LibraryFilter
import btm.m.auraplayer.data.NAVIGATION_OFFSET_DP_RANGE
import btm.m.auraplayer.data.AppGlassMaterial
import btm.m.auraplayer.data.LiquidGlassVersion
import btm.m.auraplayer.data.SettingsIconStyle
import btm.m.auraplayer.data.SettingsBackup
import btm.m.auraplayer.data.homeContentSources
import btm.m.auraplayer.ui.navigation.NavigationMaterialSettings
import btm.m.auraplayer.ui.navigation.NavigationStyle
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Audio
import top.yukonga.miuix.kmp.icon.symbol.Camera1
import top.yukonga.miuix.kmp.icon.symbol.CloudFill
import top.yukonga.miuix.kmp.icon.symbol.ExpandLess
import top.yukonga.miuix.kmp.icon.symbol.ExpandMore1
import top.yukonga.miuix.kmp.icon.symbol.Financial
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.MyDevice
import top.yukonga.miuix.kmp.icon.symbol.PptNotes
import top.yukonga.miuix.kmp.icon.symbol.RearScreen
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.SearchDevice
import top.yukonga.miuix.kmp.icon.symbol.SharedMembers
import top.yukonga.miuix.kmp.icon.symbol.Sidebar
import top.yukonga.miuix.kmp.icon.symbol.SoundWave
import top.yukonga.miuix.kmp.icon.symbol.Theme
import top.yukonga.miuix.kmp.icon.symbol.Update
import top.yukonga.miuix.kmp.icon.symbol.WeatherForecastPlay
import top.yukonga.miuix.kmp.icon.symbol.Widget
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun SettingsPage(
    model: AuraViewModel,
    padding: PaddingValues,
    open: (String) -> Unit,
    searchQuery: String = "",
    searchExpanded: Boolean = false,
    onDismissSearch: () -> Unit = {},
) {
    val value = model.settings.value
    val widgetState by model.app.desktopWidget.state.collectAsState()
    val llmState by model.app.llmTranslation.state.collectAsState()
    val cutoutRingState by model.app.cutoutRing.state.collectAsState()
    val rearScreenSupported = remember { btm.m.auraplayer.rear.RearScreenDevice.isSupported() }
    val filtering = searchQuery.isNotBlank()
    val searchActive = filtering || searchExpanded
    val context = LocalContext.current
    val listState = rememberLazyListState()
    val keyboard = LocalSoftwareKeyboardController.current
    val highlightController = LocalSettingsHighlight.current
    LaunchedEffect(searchQuery) { listState.scrollToItem(0) }
    if (!filtering) {
        HandleSettingsHighlightScroll(listState) { targetId ->
            when (targetId) {
                "appearance_settings" -> 0
                else -> null
            }
        }
    }

    val matchedByCategory = if (filtering) {
        val entries = buildSettingsSearchEntries(
            settings = value,
            widgetState = widgetState,
            llmState = llmState,
            cutoutRingState = cutoutRingState,
            rearScreenSupported = rearScreenSupported,
        )
        val matched = filterSettingsSearchEntries(entries, searchQuery)
        SettingsSearchCategory.entries.mapNotNull { category ->
            val items = matched.filter { it.category == category }
            if (items.isEmpty()) null else category to items
        }
    } else {
        emptyList()
    }

    val settingsBackground = if (MiuixTheme.colorScheme.surface.luminance() < .5f) {
        Color(0xFF1C1C1E)
    } else {
        Color(0xFFF2F2F7)
    }
    WheelLazyColumn(
        pageContentModifier().background(settingsBackground).let { if (searchActive) it.imePadding() else it },
        state = listState,
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (filtering) {
            if (matchedByCategory.isEmpty()) {
                item(key = "settings_search_empty") {
                    SeamlessCard(
                        Modifier.fillMaxWidth(),
                        cornerRadius = 22.5.dp,
                        insideMargin = PaddingValues(0.dp),
                    ) {
                        EmptyState(
                            title = tr("settings_search_empty_title", "未找到相关设置"),
                            summary = tr("settings_search_empty_summary", "试试更换关键词，例如“主题”“歌词”“音频”"),
                            icon = MiuixIcons.Symbol.Search.toImageVector(),
                        )
                    }
                }
            } else {
                matchedByCategory.forEach { (category, entries) ->
                    item(key = "settings_search_group_${category.name}") {
                        Group(settingsSearchCategoryTitle(category)) {
                            entries.forEach { entry ->
                                Preference(
                                    title = entry.title,
                                    summary = formatSettingsSearchSummary(entry),
                                ) {
                                    keyboard?.hide()
                                    when (val target = entry.target) {
                                        is SettingsSearchTarget.Inline -> {
                                            highlightController?.request(entry.id)
                                            onDismissSearch()
                                        }
                                        is SettingsSearchTarget.Route -> {
                                            highlightController?.request(entry.id)
                                            open(target.route)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            return@WheelLazyColumn
        }
        val iconStyle = value.settingsIconStyle
        val dynamicColor = value.dynamicColorEnabled
        fun iconSlot(icon: ImageVector, color: Color): (@Composable () -> Unit)? =
            if (iconStyle == SettingsIconStyle.NONE) {
                null
            } else {
                {
                    SettingsEntryIcon(
                        icon = icon,
                        tint = color,
                        style = iconStyle,
                        dynamicColorEnabled = dynamicColor,
                    )
                }
            }
        val hyperBlue = Color(0xFF3480FC)
        val hyperGreen = Color(0xFF1CCC38)
        val hyperPurple = Color(0xFF7464FC)
        val hyperRed = Color(0xFFFC3430)
        val hyperYellow = Color(0xFFFCB810)
        val hyperGray = Color(0xFF8C9CAC)
        item {
            SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
                SettingsHighlightItem("appearance_settings") {
                    Preference(
                        title = tr("appearance", "外观"),
                        startAction = iconSlot(MiuixIcons.Symbol.Theme.toImageVector(), hyperPurple),
                    ) { open("appearance_settings") }
                }
            }
        }
        item {
            SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
                BlurAnimatedVisibility(visible = !value.cloudDisabled, label = "cloud-settings-entry") {
                    Preference(
                        title = tr("cloud", "云端"),
                        startAction = iconSlot(MiuixIcons.Symbol.CloudFill.toImageVector(), hyperBlue),
                    ) { open("cloud_settings") }
                }
                Preference(
                    title = tr("local", "本地"),
                    startAction = iconSlot(MiuixIcons.Symbol.MyDevice.toImageVector(), hyperGreen),
                ) { open("local_settings") }
                Preference(
                    title = tr("category_search_title", "搜索"),
                    startAction = iconSlot(MiuixIcons.Symbol.Search.toImageVector(), hyperYellow),
                ) { open("search_settings") }
                Preference(
                    title = tr("home_sidebar", "首页侧边栏"),
                    startAction = iconSlot(MiuixIcons.Symbol.Sidebar.toImageVector(), hyperPurple),
                ) { open("home_sidebar_settings") }
                Preference(
                    title = tr("artist_and_album", "艺术家与专辑"),
                    startAction = iconSlot(MiuixIcons.Symbol.SharedMembers.toImageVector(), hyperRed),
                ) { open("artist_album_settings") }
            }
        }
        item {
            SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
                Preference(
                    title = tr("now_playing_page", "正在播放界面"),
                    startAction = iconSlot(MiuixIcons.Symbol.WeatherForecastPlay.toImageVector(), hyperPurple),
                ) { open("now_playing_settings") }
                Preference(
                    title = tr("lyrics", "歌词"),
                    startAction = iconSlot(MiuixIcons.Symbol.PptNotes.toImageVector(), hyperBlue),
                ) { open("lyrics_settings") }
                Preference(
                    title = tr("audio_settings", "音频"),
                    startAction = iconSlot(MiuixIcons.Symbol.Audio.toImageVector(), hyperRed),
                ) { open("audio_settings") }
                Preference(
                    title = tr("audio_effects", "音效"),
                    startAction = iconSlot(MiuixIcons.Symbol.SoundWave.toImageVector(), hyperGreen),
                ) { open("audio_effects") }
            }
        }
        item {
            SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
                Preference(
                    title = tr("desktop_widgets", "桌面小部件"),
                    startAction = iconSlot(MiuixIcons.Symbol.Widget.toImageVector(), hyperBlue),
                ) { open("desktop_widget_settings") }
                if (rearScreenSupported) {
                    Preference(
                        title = tr("rear_screen", "背屏"),
                        startAction = iconSlot(MiuixIcons.Symbol.RearScreen.toImageVector(), hyperGreen),
                    ) { open("rear_screen") }
                }
            }
        }
        item {
            SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
                Preference(
                    title = tr("diagnostics_center", "诊断与导出"),
                    summary = tr("diagnostics_center_summary", "混音日志导出、性能统计、崩溃日志与设置导入导出统一收纳在这里"),
                    startAction = iconSlot(MiuixIcons.Symbol.MyDevice.toImageVector(), hyperBlue),
                ) { open("diagnostics") }
                Preference(
                    title = tr("about", "关于"),
                    startAction = iconSlot(MiuixIcons.Symbol.Info.toImageVector(), hyperGray),
                ) { open("about") }
            }
        }
    }
}

@Composable
private fun SettingsEntryIcon(
    icon: ImageVector,
    tint: Color,
    style: SettingsIconStyle,
    dynamicColorEnabled: Boolean,
) {
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val accent = if (dynamicColorEnabled) scheme.primary else tint
    val glyphOnFilled = if (dynamicColorEnabled && accent.luminance() > 0.62f) scheme.onPrimary else Color.White

    @Composable
    fun FilledBadge(shape: Shape) {
        Box(
            modifier = Modifier
                .padding(end = 4.dp)
                .size(29.dp)
                .clip(shape)
                .background(accent),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = glyphOnFilled,
            )
        }
    }

    when (style) {
        SettingsIconStyle.NONE -> Unit
        SettingsIconStyle.ELEMENT -> {
            Box(
                modifier = Modifier
                    .padding(end = 4.dp)
                    .size(28.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = accent,
                )
            }
        }
        SettingsIconStyle.ROUNDED -> FilledBadge(RoundedCornerShape(9.dp))
        SettingsIconStyle.CIRCLE -> FilledBadge(CircleShape)
        SettingsIconStyle.HOLLOW -> {
            val badgeShape = RoundedCornerShape(9.dp)
            Box(
                modifier = Modifier
                    .padding(end = 4.dp)
                    .size(29.dp)
                    .clip(badgeShape)
                    .background(accent.copy(alpha = if (dark) 0.16f else 0.10f))
                    .border(width = 1.dp, color = accent.copy(alpha = 0.55f), shape = badgeShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = accent,
                )
            }
        }
    }
}

@Composable
private fun BottomNavOrderSection(model: AuraViewModel) {
    val order = model.settings.value.visibleBottomNavigationTabs()
    if (order.size < 2) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Preference(
            tr("bottom_navigation_order", "导航栏顺序"),
            order.joinToString(" · ") { bottomNavigationTabLabel(it) },
        ) { expanded = !expanded }
        AnimatedVisibility(expanded) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 10.dp)) {
                order.forEachIndexed { index, tab ->
                    Row(
                        modifier = Modifier.fillMaxWidth().height(42.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            bottomNavigationTabLabel(tab),
                            style = MiuixTheme.textStyles.body2,
                            modifier = Modifier.weight(1f),
                        )
                        OrderTextButton(tr("move_up", "上移"), enabled = index > 0) {
                            model.updateSettings { it.copy(bottomNavigationOrder = it.moveBottomNavigationTab(tab, true)) }
                        }
                        Spacer(Modifier.width(8.dp))
                        OrderTextButton(tr("move_down", "下移"), enabled = index < order.lastIndex) {
                            model.updateSettings { it.copy(bottomNavigationOrder = it.moveBottomNavigationTab(tab, false)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OrderTextButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(MiuixTheme.colorScheme.secondaryContainer.copy(alpha = if (enabled) 1f else .45f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
internal fun InlineSettingControl(key: InlineSettingKey, model: AuraViewModel) {
    val value = model.settings.value
    val highlightId = when (key) {
        InlineSettingKey.LIQUID_GLASS_VERSION -> "liquid_glass_version"
        InlineSettingKey.SETTINGS_ICON_STYLE -> "settings_icon_style"
        InlineSettingKey.NAVIGATION_STYLE -> "navigation_style"
        InlineSettingKey.NAV_VERTICAL_OFFSET -> "nav_vertical_offset"
        InlineSettingKey.NAVIGATION_LABELS -> "navigation_labels"
        InlineSettingKey.PREDICTIVE_BACK -> "predictive_back"
        InlineSettingKey.BACK_MAXIMUM -> "back_maximum"
        InlineSettingKey.ADAPT_IRREGULAR_COVERS -> "adapt_irregular_covers"
        InlineSettingKey.BOTTOM_NAVIGATION_CONTENT -> "bottom_navigation_content"
        InlineSettingKey.DISABLE_CLOUD -> "disable_cloud"
        InlineSettingKey.SELECT_LANGUAGE -> "select_language"
    }
    SettingsHighlightItem(highlightId) {
        when (key) {
            InlineSettingKey.LIQUID_GLASS_VERSION -> {
                GlassDropdownPreference(
                    tr("liquid_glass_version", "Liquid Glass 版本"),
                    LiquidGlassVersion.entries.map { it.number.toString() },
                    value.liquidGlassVersion.ordinal,
                    backdrop = LocalToolbarBackdrop.current,
                ) { index -> model.updateSettings { it.copy(liquidGlassVersion = LiquidGlassVersion.entries[index]) } }
            }
            InlineSettingKey.SETTINGS_ICON_STYLE -> {
                GlassDropdownPreference(
                    tr("settings_icon_style", "设置首页图标样式"),
                    listOf(
                        tr("settings_icon_style_none", "不显示"),
                        tr("settings_icon_style_element", "元素"),
                        tr("settings_icon_style_rounded", "圆角"),
                        tr("settings_icon_style_circle", "圆形"),
                        tr("settings_icon_style_hollow", "镂空"),
                    ),
                    value.settingsIconStyle.ordinal,
                    backdrop = LocalToolbarBackdrop.current,
                ) { index -> model.updateSettings { it.copy(settingsIconStyle = SettingsIconStyle.entries[index]) } }
            }
            InlineSettingKey.NAVIGATION_STYLE -> {
                val navOptions = listOf(
                    NavigationStyle.HYPER_OS to tr("nav_hyper_glass", "Alive 材质"),
                    NavigationStyle.LIQUID_GLASS to tr("nav_liquid", "液态玻璃导航栏"),
                    NavigationStyle.SMOOTH to tr("nav_smooth", "流畅材质"),
                )
                val navigation = NavigationStyle.fromPreference(value.navigation)
                GlassDropdownPreference(
                    tr("app_glass_material", "材质"),
                    navOptions.map { it.second },
                    navOptions.indexOfFirst { it.first == navigation },
                    backdrop = LocalToolbarBackdrop.current,
                ) { index ->
                    model.updateSettings { it.copy(navigation = navOptions[index].first.preferenceValue) }
                }
            }
            InlineSettingKey.NAV_VERTICAL_OFFSET -> {
                SliderPreference(
                    tr("nav_vertical_offset", "底部导航栏垂直偏移"),
                    value.navigationOffsetDp.toFloat(),
                    NAVIGATION_OFFSET_DP_RANGE.first.toFloat()..NAVIGATION_OFFSET_DP_RANGE.last.toFloat(),
                    "${value.navigationOffsetDp} dp",
                    steps = NAVIGATION_OFFSET_DP_RANGE.last - NAVIGATION_OFFSET_DP_RANGE.first - 1,
                    defaultValue = 0f,
                    centerValue = 0f,
                ) { offset ->
                    model.updateSettings { it.copy(navigationOffsetDp = offset.roundToInt()) }
                }
            }
            InlineSettingKey.NAVIGATION_LABELS -> {
                GlassDropdownPreference(
                    tr("navigation_labels", "底部导航栏标签显示方式"),
                    listOf(tr("icons_and_text", "图标和文本"), tr("icons_only", "仅图标"), tr("text_only", "仅文本")),
                    listOf("icon_and_text", "icon_only", "text_only").indexOf(value.labels).coerceAtLeast(0),
                    backdrop = LocalToolbarBackdrop.current,
                ) { index ->
                    model.updateSettings { it.copy(labels = listOf("icon_and_text", "icon_only", "text_only")[index]) }
                }
            }
            InlineSettingKey.PREDICTIVE_BACK -> {
                SwitchPreference(
                    tr("predictive_back", "预测性返回动画"),
                    checked = value.predictive,
                    onCheckedChange = { checked -> model.updateSettings { it.copy(predictive = checked) } },
                )
            }
            InlineSettingKey.BACK_MAXIMUM -> {
                SliderPreference(
                    tr("back_maximum", "预测性返回动画最大进度"),
                    value.maxBackProgress,
                    .1f..1f,
                    "${(value.maxBackProgress * 100).roundToInt()}%",
                    value.predictive,
                    steps = 89,
                    defaultValue = .9f,
                ) { progress -> model.updateSettings { it.copy(maxBackProgress = progress) } }
            }
            InlineSettingKey.ADAPT_IRREGULAR_COVERS -> {
                SwitchPreference(
                    title = tr("adapt_irregular_covers", "适配不规则封面"),
                    summary = tr("adapt_irregular_covers_summary", "非 1:1 比例的封面将按原图比例自适应容器尺寸，不再强制裁剪为正方形"),
                    checked = value.adaptIrregularCovers,
                    onCheckedChange = { checked -> model.updateSettings { it.copy(adaptIrregularCovers = checked) } },
                )
            }
            InlineSettingKey.BOTTOM_NAVIGATION_CONTENT -> {
                val tabs = BottomNavigationTab.entries
                val tabLabels = tabs.map { bottomNavigationTabLabel(it) }
                val selectedTabs = tabs.filter { it in value.bottomNavigationTabs }
                Column(Modifier.fillMaxWidth()) {
                    GlassMultiSelectDropdownPreference(
                        title = tr("bottom_navigation_content", "底部导航栏内容"),
                        items = tabLabels,
                        selectedIndices = selectedTabs.mapTo(mutableSetOf()) { it.ordinal },
                        summaryText = selectedTabs.joinToString(" / ") { tabLabels[it.ordinal] },
                        backdrop = LocalToolbarBackdrop.current,
                        requireSelection = true,
                    ) { index ->
                        val tab = tabs[index]
                        val current = model.settings.value.bottomNavigationTabs
                        val next = if (tab in current) current - tab else current + tab
                        if (next.isNotEmpty()) model.updateSettings { it.copy(bottomNavigationTabs = next) }
                    }
                    BottomNavOrderSection(model)
                }
            }
            InlineSettingKey.DISABLE_CLOUD -> {
                SwitchPreference(
                    tr("disable_cloud", "关闭所有云端功能"),
                    tr("disable_cloud_summary", "开启后隐藏并关闭酷狗概念版云端功能，成为纯本地播放器"),
                    checked = value.cloudDisabled,
                    onCheckedChange = { checked -> model.updateSettings { it.copy(cloudDisabled = checked) } },
                )
            }
            InlineSettingKey.SELECT_LANGUAGE -> {
                GlassDropdownPreference(
                    tr("select_language", "选择语言"),
                    listOf(tr("chinese", "简体中文"), tr("english", "English")),
                    if (value.language == "en") 1 else 0,
                    backdrop = LocalToolbarBackdrop.current,
                ) { index ->
                    model.updateSettings { it.copy(language = if (index == 0) "zh" else "en") }
                    I18n.language = model.settings.value.language
                }
            }
        }
    }
}

@Composable
internal fun BlacklistDialog(model: AuraViewModel, close: () -> Unit) {
    val context = LocalContext.current
    var folders by remember { mutableStateOf(model.settings.value.blacklist) }
    var confirmClear by remember { mutableStateOf(false) }
    var folderError by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrDefault("")
            val path = id.substringAfter(':', "")
            val volume = id.substringBefore(':').let { if (it == "primary") "external_primary" else it.lowercase() }
            if (path.isNotBlank() && uri.authority == "com.android.externalstorage.documents") {
                folders = folders + "$volume:${LibraryFilter.normalize(path)}"
                saved = false
                folderError = ""
            } else folderError = tr("unsupported_folder", "请选择手机或存储卡中的音乐文件夹")
        }
    }
    WindowDialog(true, title = tr("blacklist", "黑名单"), summary = tr("blacklist_summary", "媒体库中将会隐藏黑名单文件夹中的内容"),
        titleTextAlign = TextAlign.Start, summaryTextAlign = TextAlign.Start, onDismissRequest = close) {
        WheelLazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
            if (folders.isEmpty()) item { Text(tr("blacklist_empty", "尚未添加文件夹"), color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.padding(vertical = 18.dp)) }
            items(folders.sorted()) { folder ->
                val volume = folder.substringBefore(':', "")
                val path = folder.substringAfter(':', folder)
                val storage = if (volume == "external_primary") tr("internal_storage", "内部存储") else tr("storage_card", "存储卡")
                BasicComponent(title = path, summary = storage, onClick = {}, endActions = {
                    IconButton(onClick = { folders = folders - folder; saved = false }) { Text("×") }
                })
            }
        }
        if (folderError.isNotBlank()) Text(folderError, color = MiuixTheme.colorScheme.error, style = MiuixTheme.textStyles.body2)
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ confirmClear = true }, Modifier.weight(1f), enabled = folders.isNotEmpty()) { Text(tr("clear", "清空")) }
            GlassDialogButton({ picker.launch(null) }, Modifier.weight(1f)) { Text(tr("add", "添加")) }
        }
        GlassDialogButton({ model.updateSettings { it.copy(blacklist = folders) }; saved = true }, Modifier.fillMaxWidth().padding(top = 12.dp), colors = ButtonDefaults.buttonColorsPrimary()) {
            Text(if (saved) tr("saved", "已保存") else tr("save", "保存"))
        }
        GlassDialogButton({ model.updateSettings { it.copy(blacklist = folders) }; close() }, Modifier.fillMaxWidth().padding(top = 10.dp)) { Text(tr("done", "完成")) }
    }
    WindowDialog(confirmClear, title = tr("clear_blacklist", "清空黑名单？"), summary = tr("clear_blacklist_summary", "保存后，这些文件夹中的音乐将重新出现在媒体库"), onDismissRequest = { confirmClear = false }) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ confirmClear = false }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
            GlassDialogButton({ folders = emptySet(); saved = false; confirmClear = false }, Modifier.weight(1f)) { Text(tr("clear", "清空")) }
        }
    }
}

@Composable
fun ThemePage(model: AuraViewModel, padding: PaddingValues) {
    val value = model.settings.value
    DisposableEffect(Unit) { onDispose { model.settings.previewColor = null; model.settings.previewPageBackgroundColor = null } }
    val colorIds = listOf("system", "cover") + colorPresets.map { it.first } + "custom"
    val colorNames = listOf(tr("follow_system", "跟随系统"), tr("follow_cover", "跟随封面")) + colorPresets.map { tr("color_${it.first}", it.second) } + tr("custom", "自定义")
    val listState = rememberLazyListState()
    HandleSettingsHighlightScroll(listState) { targetId ->
        when (targetId) {
            "theme_interface_style", "disable_advanced_material", "seamless_animation_enabled" -> 0
            "color_extraction_mode" -> 1
            else -> null
        }
    }
    WheelLazyColumn(pageContentModifier(), state = listState, contentPadding = padding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Group(tr("theme", "主题")) {
                val styleOptions = listOf(tr("style_hyper", "Hyper"), tr("style_material", "Material"), tr("style_one", "One"))
                val styleValues = listOf("hyper", "material", "one")
                SettingsHighlightItem("theme_interface_style") {
                    GlassDropdownPreference(tr("interface_style", "界面风格"), styleOptions,
                        styleValues.indexOf(value.uiStyle).coerceAtLeast(0), backdrop = LocalToolbarBackdrop.current) { index ->
                        model.updateSettings { it.copy(uiStyle = styleValues[index]) }
                    }
                }
                SettingsHighlightItem("disable_advanced_material") {
                    SwitchPreference(
                        tr("disable_advanced_material", "关闭高级材质"),
                        tr("disable_advanced_material_summary", "开启后，玻璃、流光等高级材质（包括关于界面）自动回退为纯色"),
                        value.disableAdvancedMaterial,
                    ) { checked -> model.updateSettings { it.copy(disableAdvancedMaterial = checked) } }
                }
                SettingsHighlightItem("seamless_animation_enabled") {
                    SwitchPreference(
                        tr("seamless_animation_enabled", "一镜展开动画"),
                        tr("seamless_animation_enabled_summary", "关闭后页面切换恢复为滑动 + 淡入的经典效果"),
                        value.seamlessAnimationEnabled,
                    ) { checked -> model.updateSettings { it.copy(seamlessAnimationEnabled = checked) } }
                }
            }
        }
        item {
            Group(tr("colors", "颜色")) {
                val extractionModes = listOf(
                    btm.m.auraplayer.data.ColorExtractionMode.OFF,
                    btm.m.auraplayer.data.ColorExtractionMode.OKLAB,
                    btm.m.auraplayer.data.ColorExtractionMode.MONET,
                )
                val extractionLabels = listOf(
                    tr("color_extraction_off", "关闭"),
                    tr("color_extraction_oklab", "Oklab 颜色"),
                    tr("color_extraction_monet", "Monet 颜色"),
                )
                SettingsHighlightItem("color_extraction_mode") {
                    GlassDropdownPreference(
                        tr("color_extraction_mode", "取色模式"),
                        extractionLabels,
                        extractionModes.indexOf(value.colorExtractionMode).coerceAtLeast(0),
                        backdrop = LocalToolbarBackdrop.current,
                    ) { index ->
                        val nextMode = extractionModes[index]
                        if (nextMode == btm.m.auraplayer.data.ColorExtractionMode.OFF) {
                            model.settings.previewColor = null
                        }
                        model.updateSettings { it.copy(colorExtractionMode = nextMode) }
                    }
                }
                AnimatedVisibility(value.dynamicColorEnabled,
                    enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = .96f),
                    exit = fadeOut(tween(140)) + scaleOut(tween(140), targetScale = .96f)) {
                    Column {
                        GlassDropdownPreference(tr("color_theme", "颜色主题"), colorNames, colorIds.indexOf(value.color).coerceAtLeast(0), backdrop = LocalToolbarBackdrop.current) { index ->
                            model.settings.previewColor = null
                            model.updateSettings { it.copy(color = colorIds[index]) }
                        }
                        GlassDropdownPreference(tr("palette", "调色盘"), listOf(tr("palette_tonal", "柔和彩调"), tr("palette_neutral", "中性"), tr("palette_vibrant", "鲜艳"),
                            tr("palette_expressive", "丰富表现"), tr("palette_rainbow", "彩虹"), tr("palette_fruit", "水果沙拉"), tr("palette_mono", "单色"), tr("palette_fidelity", "保真"), tr("palette_content", "内容")),
                            value.palette.coerceIn(0, 8), backdrop = LocalToolbarBackdrop.current) { index -> model.updateSettings { it.copy(palette = index) } }
                        AnimatedVisibility(value.colorExtractionMode == btm.m.auraplayer.data.ColorExtractionMode.MONET,
                            enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = .96f),
                            exit = fadeOut(tween(140)) + scaleOut(tween(140), targetScale = .96f)) {
                            GlassDropdownPreference(tr("color_spec", "色彩规范"), listOf(tr("spec_2021", "经典（2021）"), tr("spec_2025", "丰富表现（2025）")),
                                value.colorSpec.coerceIn(0, 1), backdrop = LocalToolbarBackdrop.current) { index -> model.updateSettings { it.copy(colorSpec = index) } }
                        }
                        AnimatedVisibility(value.color == "custom",
                            enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = .96f),
                            exit = fadeOut(tween(140)) + scaleOut(tween(140), targetScale = .96f)) {
                            ThemeSeedColorPreference(tr("choose_color", "选择颜色"), model.settings.previewColor ?: value.customColor,
                                onPreviewColor = { model.settings.previewColor = it },
                                onDismissPreview = { model.settings.previewColor = null },
                                onColorChange = { color -> model.updateSettings { it.copy(customColor = color, color = "custom") } })
                        }
                    }
                }
            }
        }
        item {
            Group(tr("page_background", "页面背景色")) {
                val bgModes = listOf(
                    btm.m.auraplayer.data.PageBackgroundMode.DEFAULT,
                    btm.m.auraplayer.data.PageBackgroundMode.CUSTOM,
                    btm.m.auraplayer.data.PageBackgroundMode.COVER_COLOR,
                    btm.m.auraplayer.data.PageBackgroundMode.COVER_COLOR_BLUR,
                    btm.m.auraplayer.data.PageBackgroundMode.COVER_BLUR,
                )
                val bgLabels = listOf(
                    tr("page_bg_default", "默认"),
                    tr("page_bg_custom", "自定义颜色"),
                    tr("page_bg_cover_color", "封面取色"),
                    tr("page_bg_cover_color_blur", "封面取色模糊"),
                    tr("page_bg_cover_blur", "封面模糊"),
                )
                GlassDropdownPreference(
                    tr("page_background_mode", "背景色来源"),
                    bgLabels,
                    bgModes.indexOf(value.pageBackgroundMode).coerceAtLeast(0),
                    backdrop = LocalToolbarBackdrop.current,
                ) { index ->
                    val nextMode = bgModes[index]
                    if (nextMode != btm.m.auraplayer.data.PageBackgroundMode.CUSTOM) {
                        model.settings.previewPageBackgroundColor = null
                    }
                    model.updateSettings { it.copy(pageBackgroundMode = nextMode) }
                }
                AnimatedVisibility(
                    value.pageBackgroundMode == btm.m.auraplayer.data.PageBackgroundMode.CUSTOM,
                    enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = .96f),
                    exit = fadeOut(tween(140)) + scaleOut(tween(140), targetScale = .96f),
                ) {
                    ThemeSeedColorPreference(
                        tr("choose_color", "选择颜色"),
                        model.settings.previewPageBackgroundColor ?: value.pageBackgroundColor,
                        onPreviewColor = { model.settings.previewPageBackgroundColor = it },
                        onDismissPreview = { model.settings.previewPageBackgroundColor = null },
                        onColorChange = { color ->
                            model.updateSettings { it.copy(pageBackgroundColor = color, pageBackgroundMode = btm.m.auraplayer.data.PageBackgroundMode.CUSTOM) }
                        },
                    )
                }
            }
        }
        item {
            Group(tr("nav_title_display", "导航页标题")) {
                val titleModes = listOf(
                    btm.m.auraplayer.data.NavigationTitleMode.COLLAPSED,
                    btm.m.auraplayer.data.NavigationTitleMode.NORMAL,
                    btm.m.auraplayer.data.NavigationTitleMode.HIDDEN,
                )
                val titleLabels = listOf(
                    tr("nav_title_collapsed", "收缩"),
                    tr("nav_title_normal", "正常"),
                    tr("nav_title_hidden", "隐藏"),
                )
                GlassDropdownPreference(
                    tr("nav_title_mode", "标题显示"),
                    titleLabels,
                    titleModes.indexOf(value.navigationTitleMode).coerceAtLeast(0),
                    backdrop = LocalToolbarBackdrop.current,
                ) { index ->
                    model.updateSettings { it.copy(navigationTitleMode = titleModes[index]) }
                }
            }
        }
        if (value.colorExtractionMode == btm.m.auraplayer.data.ColorExtractionMode.MONET && value.colorSpec == 1) item {
            SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(16.dp)) {
                Text(tr("spec_summary", "2025 规范适用于柔和彩调、中性、鲜艳和丰富表现，其余调色盘使用 2021 规范。"), style = MiuixTheme.textStyles.body2)
            }
        }
    }

}

private class NeteaseCloudSectionState(
    endpointState: MutableState<String>,
    countryState: MutableState<String>,
    phoneState: MutableState<String>,
    captchaState: MutableState<String>,
    advancedState: MutableState<Boolean>,
    val launchOfficialLogin: () -> Unit,
) {
    var endpoint by endpointState
    var country by countryState
    var phone by phoneState
    var captcha by captchaState
    var advanced by advancedState
}

@Composable
private fun rememberNeteaseCloudSectionState(model: AuraViewModel): NeteaseCloudSectionState {
    val context = LocalContext.current
    val endpoint = rememberSaveable { mutableStateOf(model.app.endpoint) }
    val country = rememberSaveable { mutableStateOf("86") }
    val phone = rememberSaveable { mutableStateOf("") }
    // Verification codes are transient and never persisted.
    val captcha = remember { mutableStateOf("") }
    val advanced = rememberSaveable { mutableStateOf(false) }
    val officialLoginLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val cookie = result.data?.getStringExtra(OfficialLoginActivity.EXTRA_COOKIE).orEmpty()
            if (cookie.isNotBlank()) model.completeOfficialLogin(cookie)
        }
    }
    return remember(model, context, officialLoginLauncher) {
        NeteaseCloudSectionState(
            endpointState = endpoint,
            countryState = country,
            phoneState = phone,
            captchaState = captcha,
            advancedState = advanced,
            launchOfficialLogin = {
                if (model.app.endpoint.isNotBlank()) model.useOfficialService()
                officialLoginLauncher.launch(OfficialLoginActivity.createIntent(context, clearCookies = false))
            },
        )
    }
}

private class QqCloudSectionState(
    endpointState: MutableState<String>,
    uinState: MutableState<String>,
    cookieState: MutableState<String>,
    advancedState: MutableState<Boolean>,
    val launchOfficialLogin: (clearCookies: Boolean) -> Unit,
) {
    var endpoint by endpointState
    var uin by uinState
    var cookie by cookieState
    var advanced by advancedState
}

@Composable
private fun rememberQqCloudSectionState(model: AuraViewModel): QqCloudSectionState {
    val context = LocalContext.current
    val endpoint = rememberSaveable { mutableStateOf(model.app.qqEndpoint) }
    val uin = rememberSaveable { mutableStateOf(model.app.qqUin) }
    val cookie = remember { mutableStateOf(model.app.qqCookie) }
    val advanced = rememberSaveable { mutableStateOf(model.app.qqEndpoint.isNotBlank()) }
    val qqAccount = model.qqAccount
    LaunchedEffect(qqAccount, model.app.qqCookie, model.app.qqUin) {
        cookie.value = model.app.qqCookie
        uin.value = model.app.qqUin
    }
    val officialLoginLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val sessionCookie = result.data?.getStringExtra(OfficialLoginActivity.EXTRA_COOKIE).orEmpty()
            if (sessionCookie.isNotBlank()) {
                cookie.value = sessionCookie
                model.completeQqOfficialLogin(sessionCookie)
            }
        }
    }
    return remember(model, context, officialLoginLauncher) {
        QqCloudSectionState(
            endpointState = endpoint,
            uinState = uin,
            cookieState = cookie,
            advancedState = advanced,
            launchOfficialLogin = { clearCookies ->
                if (!clearCookies && model.app.qqEndpoint.isNotBlank()) {
                    model.useQqOfficialService()
                    endpoint.value = ""
                }
                officialLoginLauncher.launch(OfficialLoginActivity.createIntent(context, clearCookies = clearCookies, provider = "qq"))
            },
        )
    }
}

/** 云端设置二级页面，按「通用 / 网易云音乐 / QQ音乐」分页承载全部云端相关配置。 */
@Composable
fun CloudSettingsPage(
    model: AuraViewModel,
    padding: PaddingValues,
    selectedTab: Int,
    open: (String) -> Unit,
) {
    val context = LocalContext.current
    val neteaseState = rememberNeteaseCloudSectionState(model)
    val qqState = rememberQqCloudSectionState(model)
    WheelLazyColumn(pageContentModifier(), contentPadding = padding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (selectedTab) {
            0 -> cloudGeneralItems(model)
            1 -> neteaseCloudItems(model, context, neteaseState, open, includeCachePreference = false)
            2 -> qqCloudItems(model, context, qqState, open)
            3 -> kugouCloudItems(model, open)
        }
    }
}

private fun LazyListScope.cloudGeneralItems(model: AuraViewModel) {
    item(key = "cloud_general_display") {
        val value = model.settings.value
        Group(tr("cloud_general_display", "内容与显示")) {
            val providerValues = listOf("netease", "qq", "kugou", "all")
            val providerLabels = listOf(
                tr("netease", "网易云音乐"),
                tr("qq_music", "QQ音乐"),
                tr("kugou_music", "酷狗概念版"),
                tr("all_cloud_sources", "全部（聚合）"),
            )
            val currentSource = value.cloudSource.takeIf { it in providerValues } ?: "kugou"
            GlassDropdownPreference(
                title = tr("default_music_service", "默认音乐服务"),
                items = providerLabels,
                selectedIndex = providerValues.indexOf(currentSource).coerceAtLeast(0),
                backdrop = LocalToolbarBackdrop.current,
            ) { index ->
                val source = providerValues[index]
                if (source == "all") {
                    model.updateSettings {
                        it.copy(
                            cloudSource = "all",
                            kugouOnly = false,
                            cloudDisabled = false,
                            cloudDisplaySources = emptySet(),
                        )
                    }
                } else {
                    model.updateSettings { it.copy(cloudDisplaySources = emptySet()) }
                    model.selectMusicSource(source)
                }
            }
            Group(tr("aura_cloud_plus", "Aura+ 云端增强")) {
                val comboValues = listOf(
                    setOf("netease"), setOf("qq"), setOf("kugou"),
                    setOf("netease", "qq"), setOf("netease", "kugou"), setOf("qq", "kugou"),
                    setOf("netease", "qq", "kugou"),
                )
                val comboLabels = listOf(
                    tr("netease", "网易云音乐"), tr("qq_music", "QQ音乐"), tr("kugou_music", "酷狗概念版"),
                    tr("aura_combo_nq", "网易云 + QQ"), tr("aura_combo_nk", "网易云 + 酷狗"),
                    tr("aura_combo_qk", "QQ + 酷狗"), tr("aura_combo_all", "全部三平台"),
                )
                val currentDisplay = value.cloudDisplaySources
                val currentIndex = comboValues.indexOfFirst { it == currentDisplay }.let { if (it >= 0) it else 2 }
                GlassDropdownPreference(
                    title = tr("aura_display_combo", "云页展示平台"),
                    items = comboLabels,
                    selectedIndex = currentIndex,
                    backdrop = LocalToolbarBackdrop.current,
                ) { index ->
                    model.updateSettings { it.copy(cloudDisplaySources = comboValues[index], cloudSource = "all", kugouOnly = false) }
                }
                val playbackValues = listOf("", "netease", "qq", "kugou")
                val playbackLabels = listOf(
                    tr("aura_follow_display", "跟随展示来源"),
                    tr("netease", "网易云音乐"), tr("qq_music", "QQ音乐"), tr("kugou_music", "酷狗概念版"),
                )
                val currentPlayback = value.playbackSource.takeIf { it in setOf("netease", "qq", "kugou") } ?: ""
                GlassDropdownPreference(
                    title = tr("aura_playback_source_title", "播放解析音源"),
                    items = playbackLabels,
                    selectedIndex = playbackValues.indexOf(currentPlayback).coerceAtLeast(0),
                    backdrop = LocalToolbarBackdrop.current,
                ) { index ->
                    model.updateSettings { it.copy(playbackSource = playbackValues[index]) }
                }
            }
            SwitchPreference(
                title = tr("cloud_show_vip_level", "显示账号 VIP 等级"),
                summary = tr("cloud_show_vip_level_summary", "在云端页面显示黑胶 VIP / SVIP / 绿钻标识，关闭则显示 UID"),
                checked = value.cloudShowVipLevel,
                onCheckedChange = { enabled -> model.updateSettings { it.copy(cloudShowVipLevel = enabled) } },
            )
        }
    }
    item(key = "cloud_general_cache") {
        Group(tr("cache_and_traffic", "流量与缓存")) {
            val cellularOptions = listOf(
                btm.m.auraplayer.playback.StreamQuality.STANDARD,
                btm.m.auraplayer.playback.StreamQuality.HIGHER,
                btm.m.auraplayer.playback.StreamQuality.HIGH,
                btm.m.auraplayer.playback.StreamQuality.LOSSLESS,
                null,
            )
            val cellularLabels = listOf(
                tr("quality_standard", "标准"),
                tr("quality_higher", "较高"),
                tr("quality_high", "极高"),
                tr("quality_lossless", "无损"),
                tr("cellular_quality_follow", "跟随默认音质"),
            )
            GlassDropdownPreference(
                title = tr("cellular_quality", "移动网络音质"),
                items = cellularLabels,
                selectedIndex = cellularOptions.indexOf(model.cellularQuality).coerceAtLeast(0),
                backdrop = LocalToolbarBackdrop.current,
            ) { index ->
                model.changeCellularQuality(cellularOptions[index])
            }
            SwitchPreference(
                title = tr("wifi_only_motion_cover", "仅在 Wi-Fi 下加载动态封面"),
                summary = tr("wifi_only_motion_cover_summary", "避免使用移动数据时下载大体积动态封面视频"),
                checked = model.wifiOnlyMotionCover,
                onCheckedChange = model::changeWifiOnlyMotionCover,
            )
            val preloadOptions = btm.m.auraplayer.playback.NextTrackPreloadPolicy.entries
            val preloadLabels = listOf(
                tr("next_track_preload_off", "关闭"),
                tr("next_track_preload_wifi", "仅 Wi-Fi"),
                tr("next_track_preload_all", "Wi-Fi 与移动网络"),
            )
            GlassDropdownPreference(
                title = tr("next_track_preload", "下一首预加载"),
                items = preloadLabels,
                selectedIndex = preloadOptions.indexOf(model.nextTrackPreload).takeIf { it >= 0 } ?: 1,
                backdrop = LocalToolbarBackdrop.current,
            ) { index ->
                model.changeNextTrackPreload(preloadOptions[index])
            }
            val cacheOptions = btm.m.auraplayer.playback.PlaybackPreferences.AUDIO_CACHE_LIMIT_OPTIONS_MB
            val cacheLabels = cacheOptions.map { mb -> if (mb >= 1024) "${mb / 1024} GB" else "$mb MB" }
            GlassDropdownPreference(
                title = tr("audio_cache_limit", "音频缓存上限"),
                items = cacheLabels,
                selectedIndex = cacheOptions.indexOf(model.audioCacheMaxMb).coerceAtLeast(2),
                backdrop = LocalToolbarBackdrop.current,
            ) { index ->
                model.changeAudioCacheMaxMb(cacheOptions[index])
            }
            CloudCachePreference(model)
        }
    }
}

private fun LazyListScope.neteaseCloudItems(
    model: AuraViewModel,
    context: android.content.Context,
    state: NeteaseCloudSectionState,
    open: (String) -> Unit,
    includeCachePreference: Boolean,
) {
    val account = model.account
    val neteaseOfficial = model.app.endpoint.isBlank()
    if (account == null && neteaseOfficial) item(key = "netease_login_prewarm") {
        LaunchedEffect(Unit) { model.prewarmNeteaseQr() }
    }
    if (account == null) item(key = "netease_official_login") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            if (neteaseOfficial) {
                Preference(tr("netease_login_qr", "扫码登录"), tr("netease_login_qr_summary", "使用网易云音乐 App 扫码登录")) {
                    model.startNeteaseLogin("qr")
                }
                Preference(tr("netease_login_phone", "手机号验证码登录"), tr("netease_login_phone_summary", "使用手机号 + 短信验证码登录")) {
                    model.startNeteaseLogin("phone")
                }
                Preference(tr("netease_login_web", "网页登录（备用）"), tr("netease_login_web_summary", "官方网页登录，支持扫码 / 密码")) {
                    state.launchOfficialLogin()
                }
            } else {
                Preference(tr("official_login", "网易云音乐官方登录"), tr("official_login_summary", "支持扫码 / 手机号 / 密码，无需配置服务器或 API 地址")) {
                    state.launchOfficialLogin()
                }
            }
            if (model.savedAccounts.isNotEmpty()) {
                Preference(tr("switch_user", "切换账号")) { open("switch_user") }
            }
        }
    }
    if (account == null && neteaseOfficial && model.neteaseLoginMode == "phone") item(key = "netease_phone_login_panel") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(20.dp)) {
            NeteasePhoneLoginPanel(model)
        }
    }
    if (account == null && neteaseOfficial && model.neteaseLoginMode == "qr" &&
        (model.neteaseQrUrl.isNotBlank() || model.neteaseLoginMessage.isNotBlank())) item(key = "netease_qr_login_panel") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(20.dp)) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                LoginQrImage("", model.neteaseQrUrl)
                Text(model.neteaseLoginMessage, modifier = Modifier.padding(top = 12.dp))
                if (model.neteaseQrUrl.isNotBlank()) {
                    GlassDialogButton(
                        { model.cancelNeteaseLogin() },
                        Modifier.padding(top = 12.dp).fillMaxWidth(),
                    ) { Text(tr("cancel", "取消")) }
                } else {
                    GlassDialogButton(
                        { model.startNeteaseLogin("qr") },
                        Modifier.padding(top = 12.dp).fillMaxWidth(),
                    ) { Text(tr("retry", "重新获取")) }
                }
            }
        }
    }
    item(key = "netease_account_or_phone") {
        var cookieImportOpen by remember { mutableStateOf(false) }
        if (account != null) {
            Group(tr("account", "账号")) {
                Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(account.avatar, Modifier.size(60.dp), circular = true)
                    Column(Modifier.padding(start = 16.dp)) { Text(account.nickname); Text("UID ${account.userId}", style = MiuixTheme.textStyles.body2) }
                }
                Preference(tr("switch_user", "切换账号")) { open("switch_user") }
                Preference(tr("logout", "退出登录")) { model.logout() }
            }
        } else {
            if (model.app.endpoint.isNotBlank()) {
                Group(tr("phone_login", "手机号验证码登录")) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        AuraTextField(state.country, { state.country = it.filter(Char::isDigit).take(4) }, label = tr("country_code", "国际区号"), singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), modifier = Modifier.fillMaxWidth())
                        AuraTextField(state.phone, { state.phone = it.filter(Char::isDigit).take(20) }, label = tr("phone", "手机号"), singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), modifier = Modifier.fillMaxWidth())
                        GlassDialogButton({ model.sendCaptcha(state.phone, state.country) }, Modifier.fillMaxWidth(),
                            enabled = model.smsRemaining == 0 && !model.cloudBusy && state.phone.length >= 5 && state.country.isNotBlank() && model.app.endpoint.isNotBlank()) {
                            Text(if (model.smsRemaining > 0) "${model.smsRemaining}s" else tr("send_captcha", "获取验证码"))
                        }
                        AuraTextField(state.captcha, { state.captcha = it.filter(Char::isDigit).take(8) }, label = tr("captcha", "验证码"), singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth())
                        GlassDialogButton({ model.login(state.phone, state.country, state.captcha); state.captcha = "" }, Modifier.fillMaxWidth(),
                            enabled = !model.cloudBusy && state.phone.length >= 5 && state.captcha.length >= 4 && state.country.isNotBlank() && model.app.endpoint.isNotBlank(),
                            colors = ButtonDefaults.buttonColorsPrimary()) { Text(if (model.cloudBusy) tr("connecting", "正在连接…") else tr("login", "登录")) }
                    }
                }
            }
            // 登录页打不开（风控、网络受限）时的兜底：直接粘贴浏览器里的 Cookie。
            SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
                Preference(
                    tr("import_cookie", "手动导入 Cookie（高级）"),
                    tr("import_cookie_summary", "登录页打不开或反复风控时，从浏览器复制 Cookie 粘贴进来"),
                ) { cookieImportOpen = true }
            }
        }
        if (cookieImportOpen) {
            var text by remember { mutableStateOf("") }
            WindowDialog(
                true,
                title = tr("import_cookie", "手动导入 Cookie（高级）"),
                summary = tr("import_cookie_hint", "需要包含 MUSIC_U；多条 Cookie 用分号分隔"),
                onDismissRequest = { cookieImportOpen = false },
            ) {
                AuraTextField(text, { text = it }, label = "Cookie", modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    GlassDialogButton({ cookieImportOpen = false }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
                    GlassDialogButton(
                        onClick = {
                            if (text.isNotBlank()) model.completeOfficialLogin(text.trim())
                            cookieImportOpen = false
                        },
                        modifier = Modifier.weight(1f),
                        enabled = text.isNotBlank() && !model.cloudBusy,
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) { Text(tr("save", "保存")) }
                }
            }
        }
    }
    item(key = "netease_features") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            // 与播放页「选择音质」共用同一份目录，顺序和文案都不再各写一套。
            val neteaseQualityOptions = btm.m.auraplayer.ui.player.neteaseQualityCatalog()
            val neteaseQualityLabels = neteaseQualityOptions.map { btm.m.auraplayer.ui.player.qualityName(it) }
            GlassDropdownPreference(
                title = tr("default_playback_quality", "默认播放音质"),
                items = neteaseQualityLabels,
                selectedIndex = neteaseQualityOptions.indexOf(model.neteaseQuality).coerceAtLeast(0),
                backdrop = LocalToolbarBackdrop.current,
            ) { index ->
                model.changeNeteaseQuality(neteaseQualityOptions[index])
            }
            Preference(tr("downloaded_music", "已下载的音乐"), onClick = { open("downloads") })
            if (includeCachePreference) CloudCachePreference(model)
            SwitchPreference(tr("heartbeat_mode", "心动模式"), checked = model.settings.value.heartbeatEnabled,
                onCheckedChange = { enabled -> model.updateSettings { it.copy(heartbeatEnabled = enabled) } })
            SwitchPreference(
                title = tr("netease_scrobble", "同步听歌数据至网易云音乐"),
                summary = tr("netease_scrobble_summary", "播放网易云歌曲时自动上报官方听歌记录，计入最近播放、听歌排行与年度报告"),
                checked = model.settings.value.neteaseScrobbleEnabled,
                onCheckedChange = { enabled -> model.updateSettings { it.copy(neteaseScrobbleEnabled = enabled) } },
            )
            SwitchPreference(
                title = tr("show_vip_badge", "显示 VIP 歌曲标识"),
                checked = model.settings.value.neteaseShowVipBadge,
                onCheckedChange = { enabled -> model.updateSettings { it.copy(neteaseShowVipBadge = enabled) } },
            )
            SwitchPreference(
                title = tr("netease_show_cloud_upload", "本地歌曲显示上传到音乐云盘选项"),
                checked = model.showLocalCloudUpload,
                enabled = model.cloudEnabled,
                onCheckedChange = { enabled -> model.updateSettings { it.copy(neteaseShowCloudUpload = enabled) } },
            )
        }
    }
    item(key = "netease_banner") {
        Group(tr("home_banner_settings", "首页横幅")) {
            HomeBannerSettings(model, HomeBannerTarget.NETEASE)
        }
    }
    item(key = "netease_home_order") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            Preference(tr("home_section_order", "首页排序")) { open("home_order:netease") }
        }
    }
    item(key = "netease_advanced_toggle") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            Preference(tr("advanced_connection", "高级连接设置"), tr("advanced_connection_summary", "可选：使用自建 API 服务")) { state.advanced = !state.advanced }
        }
    }
    if (state.advanced) item(key = "netease_connection") {
        Group(tr("connection", "连接")) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (model.app.endpoint.isNotBlank()) Preference(tr("use_official", "使用网易云官方连接")) {
                    model.useOfficialService(); state.endpoint = ""; state.advanced = false
                }
                AuraTextField(state.endpoint, { state.endpoint = it }, label = tr("api_address", "网易云 API 服务地址"), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
                GlassDialogButton({ model.configureApi(state.endpoint) }, Modifier.fillMaxWidth(), enabled = state.endpoint.isNotBlank() && !model.cloudBusy) { Text(tr("save_address", "保存服务地址")) }
                Preference(tr("api_project", "查看 API 开源项目与部署说明")) { openUrl(context, "https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced") }
            }
        }
    }
    if (model.loginMessage.isNotBlank()) item(key = "netease_message") {
        Text(model.loginMessage, color = MiuixTheme.colorScheme.primary, modifier = Modifier.padding(16.dp))
    }
}

private fun LazyListScope.qqCloudItems(
    model: AuraViewModel,
    context: android.content.Context,
    state: QqCloudSectionState,
    open: (String) -> Unit,
) {
    val qqAccount = model.qqAccount
    if (qqAccount == null) item(key = "qq_official_login") {
        var cookieImportOpen by remember { mutableStateOf(false) }
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            Preference(
                tr("qq_login_qr", "QQ 扫码登录"),
                tr("qq_login_qr_summary", "使用手机 QQ 扫码授权，也可在登录页切换账号密码登录"),
            ) {
                state.launchOfficialLogin(false)
            }
            if (model.savedQqAccounts.isNotEmpty()) Preference(tr("switch_user", "切换账号")) { open("qq_switch_user") }
        }
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            Preference(
                tr("import_cookie", "手动导入 Cookie（高级）"),
                tr("import_cookie_summary", "登录页打不开或反复风控时，从浏览器复制 Cookie 粘贴进来"),
            ) { cookieImportOpen = true }
        }
        if (cookieImportOpen) {
            var text by remember { mutableStateOf("") }
            WindowDialog(
                true,
                title = tr("import_cookie", "手动导入 Cookie（高级）"),
                summary = tr("import_qq_cookie_hint", "需要包含 uin 与 qqmusic_key/qm_keyst；多条 Cookie 用分号分隔"),
                onDismissRequest = { cookieImportOpen = false },
            ) {
                AuraTextField(text, { text = it }, label = "Cookie", modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    GlassDialogButton({ cookieImportOpen = false }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
                    GlassDialogButton(
                        onClick = {
                            if (text.isNotBlank()) model.completeQqOfficialLogin(text.trim())
                            cookieImportOpen = false
                        },
                        modifier = Modifier.weight(1f),
                        enabled = text.isNotBlank() && !model.qqBusy,
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) { Text(tr("save", "保存")) }
                }
            }
        }
    }
    if (qqAccount != null) item(key = "qq_account") {
        Group(tr("account", "账号")) {
            Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                Artwork(qqAccountAvatar(qqAccount), Modifier.size(60.dp), circular = true)
                Column(Modifier.padding(start = 16.dp)) {
                    Text(qqAccount.nickname)
                    if (qqAccount.userId > 0L) Text("QQ ${qqAccount.userId}", style = MiuixTheme.textStyles.body2)
                }
            }
            Preference(tr("switch_user", "切换账号")) { open("qq_switch_user") }
            Preference(tr("qq_relogin", "重新登录")) {
                state.launchOfficialLogin(true)
            }
            Preference(tr("logout", "退出登录")) {
                state.cookie = ""
                model.logoutQq()
            }
        }
    }
    item(key = "qq_features") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            val qqQualityOptions = btm.m.auraplayer.ui.player.qqQualityCatalog()
            val qqQualityLabels = qqQualityOptions.map { btm.m.auraplayer.ui.player.qualityName(it, isQq = true) }
            GlassDropdownPreference(
                title = tr("default_playback_quality", "默认播放音质"),
                items = qqQualityLabels,
                selectedIndex = qqQualityOptions.indexOf(model.qqQuality).coerceAtLeast(0),
                backdrop = LocalToolbarBackdrop.current,
            ) { index ->
                model.changeQqQuality(qqQualityOptions[index])
            }
            SwitchPreference(
                title = tr("show_vip_badge", "显示 VIP 歌曲标识"),
                checked = model.settings.value.qqShowVipBadge,
                onCheckedChange = { enabled -> model.updateSettings { it.copy(qqShowVipBadge = enabled) } },
            )
        }
    }
    item(key = "qq_banner") {
        Group(tr("home_banner_settings", "首页横幅")) {
            HomeBannerSettings(model, HomeBannerTarget.QQ)
        }
    }
    item(key = "qq_home_order") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            Preference(tr("home_section_order", "首页排序")) { open("home_order:qq") }
        }
    }
    item(key = "qq_advanced_toggle") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            Preference(tr("advanced_connection", "高级连接设置"), tr("advanced_connection_summary", "可选：使用自建 API 服务")) { state.advanced = !state.advanced }
        }
    }
    if (state.advanced) item(key = "qq_connection") {
        Group(tr("connection", "连接")) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (model.app.qqEndpoint.isNotBlank()) Preference(tr("qq_use_official", "使用QQ音乐官方连接")) {
                    model.useQqOfficialService(); state.endpoint = ""; state.advanced = false
                }
                AuraTextField(state.endpoint, { state.endpoint = it }, label = tr("qq_api_address", "QQ音乐 API 服务地址（可选）"), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
                AuraTextField(state.uin, { state.uin = it.filter(Char::isDigit).take(12) }, label = tr("qq_number", "QQ 号（用于读取歌单）"), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                AuraTextField(state.cookie, { state.cookie = it }, label = tr("qq_cookie", "y.qq.com Cookie（可选，用于 VIP 歌曲）"), singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                GlassDialogButton({ model.configureQq(state.endpoint, state.uin, state.cookie) }, Modifier.fillMaxWidth(),
                    enabled = state.endpoint.isNotBlank() && !model.qqBusy,
                    colors = ButtonDefaults.buttonColorsPrimary()) { Text(tr("save_address", "保存服务地址")) }
                Preference(tr("api_project", "查看 API 开源项目与部署说明")) { openUrl(context, "https://github.com/jsososo/QQMusicApi") }
            }
        }
    }
    if (model.qqMessage.isNotBlank()) item(key = "qq_message") {
        Text(model.qqMessage, color = MiuixTheme.colorScheme.primary, modifier = Modifier.padding(16.dp))
    }
}

/** 网易云手机号 + 短信验证码登录面板（与酷狗概念版登录面板保持一致的内嵌交互）。 */
@Composable
private fun NeteasePhoneLoginPanel(model: AuraViewModel) {
    var mobile by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        AuraTextField(
            value = mobile,
            onValueChange = { value ->
                if (value.length <= 11 && value.all(Char::isDigit)) mobile = value
            },
            singleLine = true,
            label = tr("phone", "手机号"),
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AuraTextField(
                value = code,
                onValueChange = { value ->
                    if (value.length <= 6 && value.all(Char::isDigit)) code = value
                },
                singleLine = true,
                label = tr("captcha", "验证码"),
                modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            GlassDialogButton(
                onClick = { model.sendNeteaseLoginCaptcha(mobile) },
                enabled = mobile.length == 11 && !model.neteaseCaptchaSending && model.neteasePhoneCountdown <= 0,
                modifier = Modifier.padding(start = 10.dp),
            ) {
                Text(
                    when {
                        model.neteaseCaptchaSending -> tr("sending", "发送中…")
                        model.neteasePhoneCountdown > 0 -> "${model.neteasePhoneCountdown}s"
                        else -> tr("send_verify_code", "获取验证码")
                    }
                )
            }
        }
        if (model.neteaseLoginMessage.isNotBlank()) {
            Text(model.neteaseLoginMessage, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
        }
        GlassDialogButton(
            onClick = { model.loginNeteaseByPhone(mobile, code) },
            enabled = mobile.length == 11 && code.isNotBlank() && !model.neteasePhoneLogging && !model.neteaseCaptchaSending,
            modifier = Modifier.padding(top = 12.dp).fillMaxWidth(),
            colors = ButtonDefaults.buttonColorsPrimary(),
        ) {
            Text(if (model.neteasePhoneLogging) tr("logging_in", "登录中…") else tr("login", "登录"))
        }
        GlassDialogButton(
            onClick = { model.cancelNeteaseLogin() },
            modifier = Modifier.padding(top = 8.dp).fillMaxWidth(),
        ) { Text(tr("cancel", "取消")) }
    }
}

@Composable
fun LoginPage(model: AuraViewModel, padding: PaddingValues, open: (String) -> Unit) {
    val context = LocalContext.current
    val state = rememberNeteaseCloudSectionState(model)
    WheelLazyColumn(pageContentModifier(), contentPadding = padding, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        neteaseCloudItems(model, context, state, open, includeCachePreference = true)
    }
}

/** QQ Music secondary page: mirrors NetEase LoginPage with official WebView login and optional self-hosted QQMusicApi. */
@Composable
fun QqMusicPage(model: AuraViewModel, padding: PaddingValues, open: (String) -> Unit) {
    val context = LocalContext.current
    val state = rememberQqCloudSectionState(model)
    WheelLazyColumn(pageContentModifier(), contentPadding = padding, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        qqCloudItems(model, context, state, open)
    }
}

internal fun resolveQqAvatar(userId: Long, avatar: String): String =
    avatar.ifBlank { if (userId > 0L) "https://q.qlogo.cn/g?b=qq&nk=$userId&s=640" else "" }

internal fun qqAccountAvatar(account: CloudAccount?): String =
    account?.let { resolveQqAvatar(it.userId, it.avatar) }.orEmpty()

fun openUrl(context: android.content.Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
}
