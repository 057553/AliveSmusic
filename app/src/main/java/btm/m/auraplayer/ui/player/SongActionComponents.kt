package btm.m.auraplayer.ui.player

import android.content.SharedPreferences
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.isKugou
import btm.m.auraplayer.data.isQq
import btm.m.auraplayer.data.qqMid
import btm.m.auraplayer.download.MusicDownloads
import btm.m.auraplayer.playback.*
import btm.m.auraplayer.ui.*
import com.kyant.backdrop.Backdrop
import btm.m.auraplayer.ui.hyperGlassSurface
import btm.m.auraplayer.ui.usesHyperGlass
import btm.m.auraplayer.ui.drawLiquidGlassBackdrop
import btm.m.auraplayer.ui.usesMochiGlass
import btm.m.auraplayer.ui.softGlassSurface
import btm.m.auraplayer.ui.usesSoftGlass
import com.kyant.backdrop.effects.*
import com.kyant.backdrop.highlight.Highlight
import kotlinx.coroutines.CancellationException
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.glass.GlassBottomSheetDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun sheetForeground(): Color = when (LocalAppUiStyle.current) {
    AppUiStyle.ONE -> Color(rememberActiveOneUiPalette().text)
    else -> if (MiuixTheme.colorScheme.surface.luminance() > .5f) Color(0xFF191919) else Color.White
}

/** Same sampling and edge light as glass dialogs, with a neutral surface in either theme. */
@Composable
internal fun Modifier.neutralSheetMaterial(backdrop: Backdrop?): Modifier {
    val shape = RoundedCornerShape(topStart = 40.dp, topEnd = 40.dp)
    val light = MiuixTheme.colorScheme.surface.luminance() > .5f
    Modifier.aliveAwareGlassSurface(
        backdrop, shape, if (light) Color(0xFFF5F5F5) else Color(0xFF202022),
    )?.let { return it }
    if (usesHyperGlass()) {
        return hyperGlassSurface(
            backdrop,
            shape,
            material = GlassBottomSheetDefaults.material(),
            stroke = GlassBottomSheetDefaults.stroke(),
            shadow = null,
            fill = GlassBottomSheetDefaults.containerColor(),
        )
    }
    if (usesSoftGlass()) return softGlassSurface(backdrop, shape, thick = true)
    if (LocalAppUiStyle.current == AppUiStyle.ONE) {
        val palette = rememberActiveOneUiPalette()
        val shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
        return clip(shape).background(Color(palette.card), shape)
    }
    val solidSurface = if (light) Color(0xFFF5F5F5) else Color(0xFF202022)
    val tint = solidSurface.copy(alpha = .80f)
    val overlay = if (usesMochiGlass()) tint.copy(alpha = .30f) else tint
    return if (backdrop == null || !LocalAdvancedMaterialEnabled.current) {
        clip(shape).background(if (!LocalAdvancedMaterialEnabled.current) solidSurface else tint, shape)
    } else drawLiquidGlassBackdrop(
        backdrop = backdrop, shape = { shape },
        effects = { vibrancy(); blur(8.dp.toPx()); lens(14.dp.toPx(), 22.dp.toPx(), chromaticAberration = true) },
        highlight = { Highlight.Default.copy(alpha = .55f) },
        onDrawSurface = { drawRect(overlay) },
        thick = true,
    )
}

internal fun streamQuality(stream: StreamInfo?): CloudQuality? {
    stream ?: return null
    val quality = StreamQuality.entries.firstOrNull { it.level == stream.level } ?: return null
    return CloudQuality(quality, AudioDetails(stream.codec, stream.sampleRate, stream.bits, stream.bitrate))
}

internal enum class SheetItemPosition { SINGLE, TOP, MIDDLE, BOTTOM }

private fun sheetGroupShape(position: SheetItemPosition): RoundedCornerShape = when (position) {
    SheetItemPosition.SINGLE -> RoundedCornerShape(22.dp)
    SheetItemPosition.TOP -> RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomStart = 6.dp, bottomEnd = 6.dp)
    SheetItemPosition.MIDDLE -> RoundedCornerShape(6.dp)
    SheetItemPosition.BOTTOM -> RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 22.dp, bottomEnd = 22.dp)
}

@Composable
internal fun SheetActionRow(
    icon: ImageVector,
    title: String,
    summary: String? = null,
    enabled: Boolean = true,
    expressive: PlayerExpressiveColors? = null,
    position: SheetItemPosition = SheetItemPosition.SINGLE,
    isDropdown: Boolean = false,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val errorColor = MiuixTheme.colorScheme.error
    if (expressive != null) {
        val disabledAlpha = if (enabled) 1f else .38f
        val iconContainerColor = if (destructive) errorColor.copy(alpha = 0.14f * disabledAlpha) else expressive.secondaryContainer.copy(alpha = disabledAlpha)
        val iconTint = if (destructive) errorColor.copy(alpha = disabledAlpha) else expressive.onSecondaryContainer.copy(alpha = disabledAlpha)
        val titleTextColor = if (destructive) errorColor.copy(alpha = disabledAlpha) else expressive.onSurface.copy(alpha = disabledAlpha)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(sheetGroupShape(position))
                .background(expressive.surfaceContainer)
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(iconContainerColor),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(19.dp),
                    colorFilter = ColorFilter.tint(iconTint),
                )
            }
            Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
                Text(
                    text = title,
                    color = titleTextColor,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        color = expressive.secondaryInk.copy(alpha = disabledAlpha),
                        fontSize = 12.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val arrowTint = expressive.onSurfaceVariant.copy(alpha = if (enabled) .75f else .35f)
            if (isDropdown) {
                DropdownArrowEndAction(arrowTint)
            } else if (!destructive) {
                Image(
                    imageVector = MiuixIcons.Symbol.ChevronForward.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(DropdownDefaults.ArrowSize),
                    colorFilter = ColorFilter.tint(arrowTint),
                )
            }
        }
        return
    }
    if (LocalAppUiStyle.current == AppUiStyle.ONE) {
        val palette = rememberActiveOneUiPalette()
        val disabledAlpha = if (enabled) 1f else .42f
        val iconContainerColor = if (destructive) errorColor.copy(alpha = 0.14f * disabledAlpha) else Color(palette.chip).copy(alpha = disabledAlpha)
        val iconTint = if (destructive) errorColor.copy(alpha = disabledAlpha) else Color(palette.onChip).copy(alpha = disabledAlpha)
        val titleTextColor = if (destructive) errorColor.copy(alpha = disabledAlpha) else Color(palette.text).copy(alpha = disabledAlpha)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(iconContainerColor),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(19.dp),
                    colorFilter = ColorFilter.tint(iconTint),
                )
            }
            Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
                Text(
                    text = title,
                    color = titleTextColor,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        color = Color(palette.subText).copy(alpha = disabledAlpha),
                        fontSize = 12.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val arrowTint = Color(palette.subText).copy(alpha = if (enabled) .75f else .35f)
            if (isDropdown) {
                DropdownArrowEndAction(arrowTint)
            } else if (!destructive) {
                Image(
                    imageVector = MiuixIcons.Symbol.ChevronForward.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(DropdownDefaults.ArrowSize),
                    colorFilter = ColorFilter.tint(arrowTint),
                )
            }
        }
        return
    }
    val foreground = sheetForeground()
    val resolvedTitleColor = if (destructive) errorColor else foreground
    val resolvedIconColor = if (destructive) errorColor else foreground
    BasicComponent(
        title = title,
        summary = summary,
        titleColor = BasicComponentColors(resolvedTitleColor, resolvedTitleColor.copy(alpha = .35f)),
        summaryColor = BasicComponentColors(foreground.copy(alpha = .68f), foreground.copy(alpha = .3f)),
        startAction = { Image(icon, null, Modifier.padding(end = 14.dp).size(24.dp), colorFilter = ColorFilter.tint(resolvedIconColor)) },
        endActions = {
            if (isDropdown) DropdownArrowEndAction(foreground.copy(alpha = .7f))
        },
        insideMargin = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        onClick = onClick,
        enabled = enabled,
    )
}

@Composable
internal fun SheetDropdown(
    icon: ImageVector,
    title: String,
    summary: String,
    backdrop: Backdrop?,
    entry: DropdownEntry,
    expressive: PlayerExpressiveColors? = null,
    position: SheetItemPosition = SheetItemPosition.SINGLE,
) {
    GlassIconDropdownMenu(entry, backdrop, trigger = { toggle, enabled ->
        SheetActionRow(
            icon = icon,
            title = title,
            summary = summary,
            enabled = enabled,
            expressive = expressive,
            position = position,
            isDropdown = true,
            onClick = toggle,
        )
    })
}

/** The clicked song owns its request and confirmation, independently of playback. */
@Composable
internal fun SongDownloadPreference(
    model: AuraViewModel,
    song: Song,
    active: Boolean,
    backdrop: Backdrop?,
    expressive: PlayerExpressiveColors? = null,
    position: SheetItemPosition = SheetItemPosition.SINGLE,
) {
    val context = LocalContext.current
    var levels by remember(song.key) { mutableStateOf<List<CloudQuality>>(emptyList()) }
    var loading by remember(song.key) { mutableStateOf(true) }
    var failed by remember(song.key) { mutableStateOf(false) }
    var retry by remember(song.key) { mutableIntStateOf(0) }
    var selected by remember(song.key) { mutableStateOf<CloudQuality?>(null) }
    var downloadFailed by remember(song.key) { mutableStateOf(false) }
    // Reading completed-download preferences invalidates both the menu and confirmation.
    val downloadRevision = remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val prefs = MusicDownloads.completedPreferences(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> downloadRevision.intValue++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(active, song.key, retry) {
        if (!active || !song.cloud) return@LaunchedEffect
        loading = true; failed = false
        try {
            levels = when {
                song.isQq -> model.app.qq.qualityDetails(song.qqMid())
                song.isKugou -> {
                    val uri = android.net.Uri.parse(song.uri)
                    val hash = uri.lastPathSegment.orEmpty()
                    val albumAudioId = uri.getQueryParameter("albumAudioId").orEmpty()
                    if (hash.isBlank()) emptyList() else model.app.kugou.qualityDetails(hash, albumAudioId)
                }
                else -> model.app.api.qualityDetails(song.id)
            }
        }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    val actual = if (model.current?.key == song.key) streamQuality(model.streamInfo) else streamQuality(PlaybackStreams.forSong(song))
    val options = (levels + listOfNotNull(actual)).distinctBy { it.quality }
    val revision = downloadRevision.intValue
    fun downloaded(quality: StreamQuality) = MusicDownloads.isDownloaded(context, song, quality)
    val current = options.firstOrNull { it.quality == model.quality } ?: options.lastOrNull()
    fun label(value: CloudQuality) = (if (downloaded(value.quality)) tr("downloaded", "已下载") + " · " else "") + cloudDownloadText(value, song)
    SheetDropdown(MiuixIcons.Symbol.Download.toImageVector(), tr("download", "下载"),
        current?.let(::label) ?: if (loading) tr("loading", "加载中…") else tr("select_quality", "选择音质"), backdrop,
        DropdownEntry(buildList {
            addAll(qualityDropdownItems(options, current?.quality ?: model.quality, ::label) {
                selected = it; downloadFailed = false
            })
            if (loading && isEmpty()) add(DropdownItem(tr("loading", "加载中…"), enabled = false))
            if (failed || !loading && options.isEmpty()) add(DropdownItem(tr("quality_retry", "获取音质失败，点击重试"), onClick = { retry++ }))
        }), expressive = expressive, position = position)
    val choice = selected
    WindowDialog(choice != null,
        title = (if (choice != null && downloaded(choice.quality)) tr("download_again", "是否再次下载") else tr("download_confirm", "即将下载")) + " ${song.title}",
        titleTextAlign = TextAlign.Start, summaryTextAlign = TextAlign.Start,
        summary = if (downloadFailed) tr("download_unavailable", "下载失败，此音质可能需要会员或购买，请选择其他音质重试") else choice?.let { cloudDownloadText(it, song) },
        onDismissRequest = { if (!model.downloadBusy) selected = null }) {
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ selected = null }, Modifier.weight(1f), enabled = !model.downloadBusy) { Text(tr("cancel", "取消")) }
            GlassDialogButton({ if (choice != null) model.download(song, choice.quality) {
                if (it) selected = null else downloadFailed = true
            } }, Modifier.weight(1f), enabled = !model.downloadBusy && choice != null, colors = ButtonDefaults.buttonColorsPrimary()) {
                Text(if (model.downloadBusy) tr("preparing_download", "正在准备…") else tr("download", "下载"))
            }
        }
    }
}
