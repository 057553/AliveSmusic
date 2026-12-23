package btm.m.auraplayer.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.R
import btm.m.auraplayer.data.AppGlassMaterial
import btm.m.auraplayer.data.DEFAULT_SEAMLESS_DIM
import btm.m.auraplayer.data.DEFAULT_UI_SCALE_PERCENT
import btm.m.auraplayer.data.NotificationButtonAction
import btm.m.auraplayer.data.SEAMLESS_DIM_RANGE
import btm.m.auraplayer.data.SEAMLESS_SPEED_RANGE
import btm.m.auraplayer.data.UI_SCALE_PERCENT_HUNDREDTHS_RANGE
import btm.m.auraplayer.data.UiScalePreset
import btm.m.auraplayer.ui.navigation.NavigationMaterialSettings
import btm.m.auraplayer.ui.navigation.NavigationStyle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun AppearanceSettingsPage(
    model: AuraViewModel,
    padding: PaddingValues,
    open: (String) -> Unit,
) {
    val value = model.settings.value
    val navigation = NavigationStyle.fromPreference(value.navigation)
    val systemDark = isSystemInDarkTheme()
    val isFollowSystem = value.theme == "system"
    val isDarkSelected = when (value.theme) {
        "dark" -> true
        "light" -> false
        else -> systemDark
    }
    val listState = rememberLazyListState()
    HandleSettingsHighlightScroll(listState) { targetId ->
        when (targetId) {
            "theme_mode" -> 0
            "theme", "settings_icon_style" -> 1
            "app_glass_material", "navigation_style", "liquid_glass_version", "navigation_material",
            "bottom_navigation_content", "navigation_labels", "nav_vertical_offset",
            "alive_material", "alive_material_nav",
            -> 2
            "predictive_back", "back_maximum", "adapt_irregular_covers", "select_language", "ui_scale" -> 3
            "seamless_animation_enabled", "seamless_backdrop_blur", "seamless_tilt", "seamless_speed", "seamless_dim", "limit_idle_refresh60" -> 4
            "notification_button_left", "notification_button_right" -> 5
            else -> null
        }
    }

    WheelLazyColumn(
        pageContentModifier(),
        state = listState,
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "appearance_color_mode") {
            SettingsHighlightItem("theme_mode") {
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ColorModePreviewTile(
                            drawableRes = R.drawable.appearance_light_mode,
                            label = tr("light_mode", "浅色模式"),
                            selected = !isDarkSelected,
                            modifier = Modifier.weight(1f),
                            onClick = { model.updateSettings { it.copy(theme = "light") } },
                        )
                        ColorModePreviewTile(
                            drawableRes = R.drawable.appearance_dark_mode,
                            label = tr("dark_mode", "深色模式"),
                            selected = isDarkSelected,
                            modifier = Modifier.weight(1f),
                            onClick = { model.updateSettings { it.copy(theme = "dark") } },
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    SeamlessCard(
                        Modifier.fillMaxWidth(),
                        cornerRadius = 22.5.dp,
                        insideMargin = PaddingValues(0.dp),
                    ) {
                        SwitchPreference(
                            title = tr("follow_system", "跟随系统"),
                            checked = isFollowSystem,
                            onCheckedChange = { checked ->
                                val nextTheme = if (checked) "system" else if (systemDark) "dark" else "light"
                                model.updateSettings { it.copy(theme = nextTheme) }
                            },
                        )
                    }
                }
            }
        }
        item(key = "appearance_theme") {
            Group(tr("theme", "主题")) {
                SettingsHighlightItem("theme") {
                    Preference(tr("theme_color", "主题与颜色")) { open("theme") }
                }
                InlineSettingControl(InlineSettingKey.SETTINGS_ICON_STYLE, model)
            }
        }
        item(key = "appearance_material") {
            Group(tr("app_glass_material", "材质")) {
                InlineSettingControl(InlineSettingKey.NAVIGATION_STYLE, model)
                if (value.appGlassMaterial == AppGlassMaterial.GLASS) {
                    InlineSettingControl(InlineSettingKey.LIQUID_GLASS_VERSION, model)
                }
                BlurAnimatedVisibility(
                    visible = navigation in NavigationMaterialSettings.styles,
                    label = "nav-material-setting",
                ) {
                    SettingsHighlightItem("navigation_material") {
                        Preference(tr("nav_material_title", "材质参数调整")) {
                            open("navigation_material")
                        }
                    }
                }
                InlineSettingControl(InlineSettingKey.BOTTOM_NAVIGATION_CONTENT, model)
                InlineSettingControl(InlineSettingKey.NAVIGATION_LABELS, model)
                InlineSettingControl(InlineSettingKey.NAV_VERTICAL_OFFSET, model)
            }
        }
        item(key = "appearance_gestures_and_display") {
            Group(tr("appearance_gestures_and_display", "手势与显示")) {
                InlineSettingControl(InlineSettingKey.PREDICTIVE_BACK, model)
                InlineSettingControl(InlineSettingKey.BACK_MAXIMUM, model)
                InlineSettingControl(InlineSettingKey.ADAPT_IRREGULAR_COVERS, model)
                InlineSettingControl(InlineSettingKey.SELECT_LANGUAGE, model)
                SettingsHighlightItem("ui_scale") { UiScalePreference(model) }
            }
        }
        item(key = "appearance_seamless") {
            Group(tr("seamless_animation", "一镜展开动画")) {
                SeamlessAnimationControls(model)
            }
        }
        item(key = "appearance_notification_buttons") {
            Group(tr("notification_buttons_title", "媒体通知按钮")) {
                NotificationButtonPreference(
                    highlightId = "notification_button_left",
                    title = tr("notification_button_left", "左侧按钮"),
                    selected = value.notificationLeftButton,
                ) { action -> model.updateSettings { it.copy(notificationLeftButton = action) } }
                NotificationButtonPreference(
                    highlightId = "notification_button_right",
                    title = tr("notification_button_right", "右侧按钮"),
                    selected = value.notificationRightButton,
                ) { action -> model.updateSettings { it.copy(notificationRightButton = action) } }
            }
        }
    }
}

@Composable
private fun NotificationButtonPreference(
    highlightId: String,
    title: String,
    selected: NotificationButtonAction,
    onSelected: (NotificationButtonAction) -> Unit,
) {
    val actions = NotificationButtonAction.entries
    val labels = actions.map { action ->
        when (action) {
            NotificationButtonAction.NONE -> tr("notification_action_none", "无")
            NotificationButtonAction.FAVORITE -> tr("notification_action_favorite", "收藏")
            NotificationButtonAction.PLAYBACK_MODE -> tr("notification_action_playback_mode", "播放模式")
            NotificationButtonAction.FLOATING_LYRICS -> tr("notification_action_floating_lyrics", "悬浮歌词")
            NotificationButtonAction.SLEEP_TIMER -> tr("notification_action_sleep_timer", "定时关闭")
            NotificationButtonAction.SHARE -> tr("notification_action_share", "分享")
        }
    }
    SettingsHighlightItem(highlightId) {
        GlassDropdownPreference(
            title = title,
            items = labels,
            selectedIndex = actions.indexOf(selected).coerceAtLeast(0),
            backdrop = LocalToolbarBackdrop.current,
        ) { index -> onSelected(actions[index]) }
    }
}

@Composable
private fun SeamlessAnimationControls(model: AuraViewModel) {
    val settings = model.settings.value
    SettingsHighlightItem("seamless_animation_enabled") {
        SeamlessCard(
            Modifier.fillMaxWidth(),
            cornerRadius = 22.5.dp,
            insideMargin = PaddingValues(0.dp),
        ) {
            SwitchPreference(
                title = tr("seamless_animation_enabled", "一镜展开动画"),
                summary = tr("seamless_animation_enabled_summary", "关闭后页面切换恢复为滑动 + 淡入的经典效果"),
                checked = settings.seamlessAnimationEnabled,
                onCheckedChange = { checked ->
                    model.updateSettings { it.copy(seamlessAnimationEnabled = checked) }
                },
            )
        }
    }
    SettingsHighlightItem("seamless_backdrop_blur") {
        SeamlessCard(
            Modifier.fillMaxWidth(),
            cornerRadius = 22.5.dp,
            insideMargin = PaddingValues(0.dp),
        ) {
            SwitchPreference(
                title = tr("seamless_backdrop_blur", "展开背景模糊"),
                summary = tr("seamless_backdrop_blur_summary", "一镜展开/收起时对底层页面做渐变模糊；关闭可降低绘制负载"),
                checked = settings.seamlessBackdropBlur,
                onCheckedChange = { checked ->
                    model.updateSettings { it.copy(seamlessBackdropBlur = checked) }
                },
            )
        }
    }
    SettingsHighlightItem("limit_idle_refresh60") {
        SeamlessCard(
            Modifier.fillMaxWidth(),
            cornerRadius = 22.5.dp,
            insideMargin = PaddingValues(0.dp),
        ) {
            SwitchPreference(
                title = tr("limit_idle_refresh60", "静止时限制 60Hz"),
                summary = tr("limit_idle_refresh60_summary", "仅一镜转场期间使用高刷，转场结束立即释放；开启后其余时间限制为 60Hz 省电，关闭则跟随系统"),
                checked = settings.limitIdleRefresh60,
                onCheckedChange = { checked -> model.updateSettings { it.copy(limitIdleRefresh60 = checked) } },
            )
        }
    }
    SettingsHighlightItem("seamless_tilt") {
        SeamlessCard(
            Modifier.fillMaxWidth(),
            cornerRadius = 22.5.dp,
            insideMargin = PaddingValues(0.dp),
        ) {
            SwitchPreference(
                title = tr("seamless_tilt", "3D 透视倾斜"),
                summary = tr("seamless_tilt_summary", "展开/收起时卡片带轻量 3D 倾斜；关闭可进一步降低绘制负载"),
                checked = settings.seamlessTilt,
                onCheckedChange = { checked -> model.updateSettings { it.copy(seamlessTilt = checked) } },
            )
        }
    }
    SettingsHighlightItem("seamless_speed") {
        var draftSpeed by remember(settings.seamlessSpeed) { mutableFloatStateOf(settings.seamlessSpeed) }
        EditableSliderPreference(
            title = tr("seamless_speed", "动画速率"),
            value = draftSpeed,
            valueText = String.format(Locale.US, "%.2fx", draftSpeed),
            valueRange = SEAMLESS_SPEED_RANGE,
            steps = 0,
            defaultValue = 1f,
            onValueChange = { draftSpeed = (it * 20f).roundToInt() / 20f },
            onValueChangeFinished = {
                if (draftSpeed != settings.seamlessSpeed) {
                    model.updateSettings { it.copy(seamlessSpeed = draftSpeed) }
                }
            },
        )
    }
    SettingsHighlightItem("seamless_dim") {
        var draftDim by remember(settings.seamlessDim) { mutableFloatStateOf(settings.seamlessDim) }
        EditableSliderPreference(
            title = tr("seamless_dim", "背景压暗"),
            value = draftDim,
            valueText = "${(draftDim * 100f).roundToInt()}%",
            valueRange = SEAMLESS_DIM_RANGE,
            steps = 0,
            defaultValue = DEFAULT_SEAMLESS_DIM,
            onValueChange = { draftDim = (it * 100f).roundToInt() / 100f },
            onValueChangeFinished = {
                if (draftDim != settings.seamlessDim) {
                    model.updateSettings { it.copy(seamlessDim = draftDim) }
                }
            },
        )
    }
}

@Composable
private fun UiScalePreference(model: AuraViewModel) {
    val settings = model.settings.value
    val presets = UiScalePreset.entries
    Column {
        GlassDropdownPreference(
            title = tr("ui_scale", "界面整体缩放"),
            items = presets.map { preset -> preset.percent?.let { "$it%" } ?: tr("custom", "自定义") },
            selectedIndex = settings.uiScalePreset.ordinal,
            backdrop = LocalToolbarBackdrop.current,
        ) { index ->
            model.updateSettings { it.copy(uiScalePreset = presets[index]) }
        }
        BlurAnimatedVisibility(
            visible = settings.uiScalePreset == UiScalePreset.CUSTOM,
            label = "ui-scale-custom-slider",
        ) {
            val savedPercent = settings.customUiScalePercentHundredths
            var draftPercent by remember(savedPercent) { mutableIntStateOf(savedPercent) }
            val range = UI_SCALE_PERCENT_HUNDREDTHS_RANGE
            EditableSliderPreference(
                title = tr("ui_scale_custom", "自定义缩放比例"),
                value = draftPercent / 100f,
                valueText = String.format(Locale.US, "%.2f%%", draftPercent / 100f),
                valueRange = (range.first / 100f)..(range.last / 100f),
                steps = if (LocalAppUiStyle.current == AppUiStyle.ONE) range.last - range.first - 1 else 0,
                defaultValue = DEFAULT_UI_SCALE_PERCENT.toFloat(),
                onValueChange = { draftPercent = (it * 100).roundToInt() },
                onValueChangeFinished = {
                    if (draftPercent != savedPercent) {
                        model.updateSettings { it.copy(customUiScalePercentHundredths = draftPercent) }
                    }
                },
            )
        }
    }
}

@Composable
private fun ColorModePreviewTile(
    drawableRes: Int,
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val primaryColor = MiuixTheme.colorScheme.primary
    val borderColor by animateColorAsState(
        targetValue = if (selected) primaryColor else Color.Transparent,
        animationSpec = tween(180),
        label = "color-mode-border",
    )
    val labelColor by animateColorAsState(
        targetValue = if (selected) primaryColor else MiuixTheme.colorScheme.onBackground,
        animationSpec = tween(180),
        label = "color-mode-label",
    )
    val outerShape = RoundedCornerShape(28.dp)
    val innerShape = RoundedCornerShape(23.dp)
    val interactionSource = remember { MutableInteractionSource() }

    Column(
        modifier = modifier
            .semantics { this.selected = selected }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.RadioButton,
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .border(width = 2.5.dp, color = borderColor, shape = outerShape)
                .padding(5.dp)
                .clip(innerShape),
        ) {
            Image(
                painter = painterResource(drawableRes),
                contentDescription = label,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = label,
            style = MiuixTheme.textStyles.body1,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = labelColor,
        )
    }
}
