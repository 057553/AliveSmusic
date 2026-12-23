package btm.m.auraplayer.ui.player

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.R
import btm.m.auraplayer.data.creditedArtists
import btm.m.auraplayer.data.isKugou
import btm.m.auraplayer.data.isQq
import btm.m.auraplayer.data.netease
import btm.m.auraplayer.lyrics.LyricSize
import btm.m.auraplayer.playback.*
import btm.m.auraplayer.sing.AuraSingTrackState
import btm.m.auraplayer.ui.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Album2
import top.yukonga.miuix.kmp.icon.symbol.AppRecording
import top.yukonga.miuix.kmp.icon.symbol.ContactsCircle
import top.yukonga.miuix.kmp.icon.symbol.EditSubtitle
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Merge
import top.yukonga.miuix.kmp.icon.symbol.Playlist
import top.yukonga.miuix.kmp.icon.symbol.SearchDevice
import top.yukonga.miuix.kmp.icon.symbol.Timer
import top.yukonga.miuix.kmp.icon.symbol.VolumeUp
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.preference.ArrowPreference
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun PlayerActionsSheet(
    model: AuraViewModel,
    show: Boolean,
    menuBackdrop: com.kyant.backdrop.Backdrop,
    lyricSizeInMoreSheet: Boolean,
    singAndTranslationInMoreSheet: Boolean,
    onAddToPlaylist: () -> Unit = {},
    onAudioOutput: () -> Unit = {},
    dismiss: () -> Unit,
    openPage: (String) -> Unit,
    closePlayer: () -> Unit,
    onBusy: (Boolean) -> Unit,
    expressive: PlayerExpressiveColors? = null,
) {
    val effectiveExpressive = expressive ?: if (LocalAppUiStyle.current == AppUiStyle.MATERIAL) {
        LocalAuraExpressiveScheme.current?.toPlayerExpressiveColors()
    } else null
    val song = model.current ?: return
    val appContext = LocalContext.current.applicationContext as AuraApplication
    val effects = appContext.effects
    val effectsState by effects.state.collectAsState()
    val singEngine = appContext.auraSing
    val singState by singEngine.uiState.collectAsState()
    // Both menus include the actual stream when the catalogue has not arrived yet.
    val levels = model.qualityDetails.ifEmpty { streamQuality(model.streamInfo)?.let(::listOf).orEmpty() }
    var artists by remember(song.key) { mutableStateOf(song.creditedArtists()) }
    var audioInfoOpen by remember(song.key) { mutableStateOf(false) }
    LaunchedEffect(show, song.key) { if (show) artists = model.resolveSongArtists(song) }
    LaunchedEffect(show, song.key) { if (show && song.cloud) model.refreshQualities() }
    LaunchedEffect(show) { onBusy(show); if (!show) audioInfoOpen = false }
    DisposableEffect(Unit) { onDispose { onBusy(false) } }
    val foreground = sheetForeground()
    val titleColors = BasicComponentColors(foreground, foreground.copy(alpha = .35f))
    val summaryColors = BasicComponentColors(foreground.copy(alpha = .68f), foreground.copy(alpha = .3f))
    @Composable fun leading(icon: ImageVector) { Image(icon, null, Modifier.padding(end = 14.dp).size(24.dp), colorFilter = ColorFilter.tint(foreground)) }
    val isOneUi = effectiveExpressive == null && LocalAppUiStyle.current == AppUiStyle.ONE
    @Composable fun action(icon: ImageVector, title: String, summary: String? = null, enabled: Boolean = true,
                            position: SheetItemPosition = SheetItemPosition.SINGLE, click: () -> Unit) {
        if (effectiveExpressive != null || isOneUi) {
            SheetActionRow(icon, title, summary, enabled, expressive = effectiveExpressive, position = position, onClick = click)
        } else {
            ArrowPreference(title, summary = summary, titleColor = titleColors, summaryColor = summaryColors,
                startAction = { leading(icon) }, insideMargin = PaddingValues(horizontal = 20.dp, vertical = 12.dp), enabled = enabled, onClick = click)
        }
    }
    @Composable fun divider() {
        when {
            isOneUi -> HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 5.dp), thickness = 0.75.dp, color = Color(rememberActiveOneUiPalette().divider))
            effectiveExpressive == null -> HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 5.dp), color = foreground.copy(alpha = .13f))
            else -> Spacer(Modifier.height(10.dp))
        }
    }
    val sheetModifier = if (effectiveExpressive != null) {
        val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        Modifier.clip(sheetShape).background(effectiveExpressive.surfaceContainerLow, sheetShape)
    } else {
        Modifier.neutralSheetMaterial(menuBackdrop)
    }
    OverlayBottomSheet(show = show, onDismissRequest = dismiss, backgroundColor = Color.Transparent,
        modifier = sheetModifier,
        insideMargin = DpSize(0.dp, 0.dp),
        dragHandleColor = effectiveExpressive?.dragHandleColor ?: foreground.copy(alpha = .45f)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp)) {
            if (effectiveExpressive != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(effectiveExpressive.surfaceContainerHigh)
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Artwork(song.artwork, Modifier.size(56.dp), cornerRadius = 16.dp)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(song.title, color = effectiveExpressive.onSurface, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(listOf(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" · "),
                            color = effectiveExpressive.secondaryInk, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else {
                Row(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(song.artwork, Modifier.size(58.dp), cornerRadius = ListArtworkCornerRadius)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(song.title, color = foreground, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(listOf(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" · "),
                            color = foreground.copy(alpha = .7f), fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            divider()
            val group1Modifier = if (effectiveExpressive != null) Modifier.fillMaxWidth().padding(horizontal = 16.dp) else Modifier.fillMaxWidth()
            Column(group1Modifier, verticalArrangement = Arrangement.spacedBy(if (effectiveExpressive != null) 2.dp else 0.dp)) {
                if (song.cloud) {
                    if (song.netease) {
                        SongDownloadPreference(model, song, show, menuBackdrop, expressive = effectiveExpressive, position = SheetItemPosition.TOP)
                    }
                    val current = model.streamInfo?.let { stream -> levels.firstOrNull { it.quality.level == stream.level } }
                        ?: levels.firstOrNull { it.quality == model.quality }
                    val summary = current?.let { cloudQualityText(it, model.streamInfo?.takeIf { s -> s.level == it.quality.level }, model.audioFormat, song.isQq, song.isKugou) }
                        ?: model.streamInfo?.let { stream -> StreamQuality.entries.firstOrNull { it.level == stream.level }?.let { cloudQualityText(CloudQuality(it, AudioDetails()), stream, model.audioFormat, song.isQq, song.isKugou) } }
                        ?: if (model.qualityLoading) tr("loading", "加载中…") else qualityName(model.quality, song.isQq, song.isKugou)
                    SheetDropdown(MiuixIcons.Symbol.AppRecording.toImageVector(), tr("select_quality", "选择音质"), summary, menuBackdrop,
                        DropdownEntry(buildList {
                            if (model.qualityError) add(DropdownItem(tr("quality_retry", "获取音质失败，点击重试"), onClick = model::refreshQualities))
                            addAll(qualityDropdownItems(levels, current?.quality ?: model.quality, { cloudQualityText(it, isQq = song.isQq, isKugou = song.isKugou) }) { model.selectQuality(it.quality) })
                            if (isEmpty()) add(DropdownItem(if (model.qualityLoading) tr("loading", "加载中…") else tr("quality_unavailable", "此歌曲暂无可用音质"), enabled = false))
                        }), expressive = effectiveExpressive, position = if (song.netease) SheetItemPosition.MIDDLE else SheetItemPosition.TOP)
                }
                action(MiuixIcons.Symbol.VolumeUp.toImageVector(), tr("audio_effects", "音效"), presetName(effectsState.current),
                    position = if (song.cloud) SheetItemPosition.BOTTOM else SheetItemPosition.SINGLE) { dismiss(); closePlayer(); openPage("audio_effects") }
            }
            divider()
            Column(group1Modifier, verticalArrangement = Arrangement.spacedBy(if (effectiveExpressive != null) 2.dp else 0.dp)) {
                val outputName = rememberActiveAudioOutputName(show)
                action(MiuixIcons.Symbol.SearchDevice.toImageVector(), tr("audio_output", "音频输出"), outputName, position = SheetItemPosition.SINGLE) {
                    onAudioOutput()
                }
            }
            divider()
            Column(group1Modifier, verticalArrangement = Arrangement.spacedBy(if (effectiveExpressive != null) 2.dp else 0.dp)) {
                action(MiuixIcons.Symbol.Playlist.toImageVector(), tr("add_to_playlist", "收藏到歌单"), position = SheetItemPosition.SINGLE) {
                    dismiss()
                    onAddToPlaylist()
                }
            }
            fun openCollectionFromSheet(launch: () -> Unit) {
                dismiss()
                val beforeId = model.activeCollectionId
                launch()
                closePlayer()
                val afterId = model.activeCollectionId
                if (afterId > 0L && (afterId != beforeId || model.collection != null)) {
                    openPage("collection:$afterId")
                }
            }
            divider()
            Column(group1Modifier, verticalArrangement = Arrangement.spacedBy(if (effectiveExpressive != null) 2.dp else 0.dp)) {
                action(MiuixIcons.Symbol.Album2.toImageVector(), tr("album", "专辑"), song.album, !song.cloud || song.albumId > 0, position = SheetItemPosition.TOP) {
                    openCollectionFromSheet { model.openSongAlbum(song) }
                }
                val artistPos = SheetItemPosition.MIDDLE
                if (artists.size > 1) {
                    SheetDropdown(MiuixIcons.Symbol.ContactsCircle.toImageVector(), tr("artist", "艺术家"), song.artist, menuBackdrop,
                        DropdownEntry(artists.map { artist ->
                            DropdownItem(artist.name, enabled = !song.cloud || artist.id > 0,
                                icon = { modifier -> Artwork(artist.artwork, modifier.size(30.dp), circular = true) },
                                onClick = { openCollectionFromSheet { model.openSongArtist(song, artist) } })
                        }), expressive = effectiveExpressive, position = artistPos)
                } else action(MiuixIcons.Symbol.ContactsCircle.toImageVector(), tr("artist", "艺术家"), song.artist, !song.cloud || song.artistId > 0, position = artistPos) {
                    // 单歌手也走带歌手信息的分支：用已解析出的歌手条目（含当前音源歌手 id），旧数据/换源遗留可自愈。
                    openCollectionFromSheet { artists.firstOrNull()?.let { artist -> model.openSongArtist(song, artist) } ?: model.openSongArtist(song) }
                }
                if (song.cloud) {
                    action(
                        MiuixIcons.Symbol.Merge.toImageVector(),
                        tr("production_team", "制作团队"),
                        position = SheetItemPosition.BOTTOM,
                    ) {
                        model.rememberSongForCredits(song)
                        dismiss()
                        closePlayer()
                        openPage(songCreditsRoute(song))
                    }
                } else {
                    action(MiuixIcons.Symbol.File.toImageVector(), tr("tag_editor", "标签编辑器"), position = SheetItemPosition.MIDDLE) {
                        dismiss(); closePlayer(); openPage(tagEditorRoute(song))
                    }
                    action(MiuixIcons.Symbol.Info.toImageVector(), tr("audio_info", "音频信息"), position = SheetItemPosition.BOTTOM) {
                        audioInfoOpen = true
                    }
                }
            }
            divider()
            Column(group1Modifier, verticalArrangement = Arrangement.spacedBy(if (effectiveExpressive != null) 2.dp else 0.dp)) {
                val timerEnd = model.sleepTimerEnd
                val timerRunning = model.sleepRemaining > 0
                val albumEnd = tr("sleep_timer_album_end", "当前专辑播完")
                val queueEnd = tr("sleep_timer_queue_end", "当前队列播完")
                val trackEnd = tr("sleep_timer_track_end", "播完当前曲")
                SheetDropdown(
                    icon = MiuixIcons.Symbol.Timer.toImageVector(),
                    title = tr("sleep_timer", "定时关闭"),
                    summary = when (timerEnd) {
                        SleepTimerEnd.ALBUM -> albumEnd
                        SleepTimerEnd.QUEUE -> queueEnd
                        SleepTimerEnd.TRACK -> trackEnd
                        null -> if (timerRunning) timerText(model.sleepRemaining) else tr("timer_off", "未开启")
                    },
                    backdrop = menuBackdrop,
                    entry = DropdownEntry(buildList {
                        add(DropdownItem(tr("cancel_timer", "取消定时关闭"),
                            selected = !timerRunning && timerEnd == null, onClick = { model.setSleepTimer(0) }))
                        add(DropdownItem(albumEnd, selected = timerEnd == SleepTimerEnd.ALBUM,
                            onClick = { model.setSleepTimerEnd(SleepTimerEnd.ALBUM) }))
                        add(DropdownItem(queueEnd, selected = timerEnd == SleepTimerEnd.QUEUE,
                            onClick = { model.setSleepTimerEnd(SleepTimerEnd.QUEUE) }))
                        add(DropdownItem(trackEnd, selected = timerEnd == SleepTimerEnd.TRACK,
                            onClick = { model.setSleepTimerEnd(SleepTimerEnd.TRACK) }))
                        for (minutes in listOf(5, 10, 15, 30, 45, 60, 90, 120)) {
                            add(DropdownItem("$minutes ${tr("minutes", "分钟")}",
                                selected = timerRunning && model.playbackPreferences.sleepMinutes == minutes,
                                onClick = { model.setSleepTimer(minutes) }))
                        }
                    }),
                    expressive = effectiveExpressive,
                    position = SheetItemPosition.TOP,
                )
                val showLyricSizeInMore = lyricSizeInMoreSheet || singAndTranslationInMoreSheet
                val speeds = listOf(.5f, .75f, 1f, 1.5f, 2f, 3f)
                SheetDropdown(MiuixIcons.Symbol.SearchDevice.toImageVector(), tr("playback_speed", "倍速播放"), speedText(model.playbackSpeed), menuBackdrop,
                    DropdownEntry(speeds.map { speed -> DropdownItem(speedText(speed), selected = speed == model.playbackSpeed, onClick = { model.changePlaybackSpeed(speed) }) }),
                    expressive = effectiveExpressive,
                    position = if (showLyricSizeInMore) SheetItemPosition.MIDDLE else SheetItemPosition.BOTTOM)
                if (singAndTranslationInMoreSheet) {
                    val translateIcon = ImageVector.vectorResource(R.drawable.ic_player_translate)
                    val micIcon = ImageVector.vectorResource(R.drawable.ic_player_mic)
                    val translationSummary = when {
                        model.showTranslation && model.showPronunciation -> tr("translation_summary_both", "翻译与发音已显示")
                        model.showTranslation -> tr("translation_summary_translation", "翻译已显示")
                        model.showPronunciation -> tr("translation_summary_pronunciation", "发音已显示")
                        else -> tr("translation_summary_off", "翻译与发音已关闭")
                    }
                    val translationItems = buildList {
                        add(DropdownItem(
                            if (model.showTranslation) tr("hide_translation", "隐藏翻译") else tr("show_translation", "显示翻译"),
                            selected = model.showTranslation,
                            onClick = { model.lyricsOptions(!model.showTranslation, model.showPronunciation) },
                        ))
                        add(DropdownItem(
                            if (model.showPronunciation) tr("hide_pronunciation", "隐藏发音") else tr("show_pronunciation", "显示发音"),
                            selected = model.showPronunciation,
                            onClick = { model.lyricsOptions(model.showTranslation, !model.showPronunciation) },
                        ))
                        if (model.hasDualTranslationSources) {
                            add(DropdownItem(
                                tr("translation_source_llm", "大模型翻译"),
                                selected = model.lyricTranslationSource == LyricTranslationSource.LLM,
                                onClick = { model.changeLyricTranslationSource(LyricTranslationSource.LLM) },
                            ))
                            add(DropdownItem(
                                tr("translation_source_network", "网络检索"),
                                selected = model.lyricTranslationSource == LyricTranslationSource.NETWORK,
                                onClick = { model.changeLyricTranslationSource(LyricTranslationSource.NETWORK) },
                            ))
                        }
                    }
                    SheetDropdown(
                        icon = translateIcon,
                        title = tr("lyric_translation_options", "翻译与发音"),
                        summary = translationSummary,
                        backdrop = menuBackdrop,
                        entry = DropdownEntry(translationItems),
                        expressive = effectiveExpressive,
                        position = SheetItemPosition.MIDDLE,
                    )
                    val singSummary = when {
                        singState.trackState is AuraSingTrackState.Separating -> {
                            val pct = ((singState.trackState as AuraSingTrackState.Separating).progress * 100f)
                                .roundToInt().coerceIn(0, 100)
                            tr("aura_sing_player_separating", "音轨分离中 %d%%").format(pct)
                        }
                        singState.trackState is AuraSingTrackState.MissingModels ->
                            tr("aura_sing_player_missing_model", "请先在 设置-音频-Aura Sing 下载模型")
                        singState.trackState is AuraSingTrackState.Failed ->
                            tr("aura_sing_player_failed", "音轨分离失败")
                        singState.activeInPlayer ->
                            tr("aura_sing_summary_on", "已开启 · 人声 %d%%")
                                .format((singState.vocalVolume * 100f).roundToInt().coerceIn(0, 100))
                        else -> tr("aura_sing_summary_off", "未开启")
                    }
                    val singItems = buildList {
                        add(DropdownItem(
                            if (singState.activeInPlayer) tr("aura_sing_disable", "关闭伴奏分离")
                            else tr("aura_sing_enable", "开启伴奏分离"),
                            selected = singState.activeInPlayer,
                            onClick = {
                                if (singState.activeInPlayer) {
                                    singEngine.deactivateInPlayer()
                                } else {
                                    if (!singEngine.settings.value.enabled) singEngine.setSettingEnabled(true)
                                    singEngine.activateInPlayer()
                                }
                            },
                        ))
                        if (singState.activeInPlayer) {
                            listOf(0, 25, 50, 75).forEach { pct ->
                                val target = pct / 100f
                                add(DropdownItem(
                                    if (pct == 0) tr("aura_sing_vocal_zero", "纯伴奏（人声 0%）")
                                    else tr("aura_sing_vocal_volume", "人声 %d%%").format(pct),
                                    selected = abs(singState.vocalVolume - target) < .03f,
                                    onClick = { singEngine.setVocalVolume(target) },
                                ))
                            }
                            add(DropdownItem(
                                tr("aura_sing_vocal_original", "人声 100%（恢复原声）"),
                                selected = false,
                                onClick = { singEngine.deactivateInPlayer() },
                            ))
                        }
                    }
                    SheetDropdown(
                        icon = micIcon,
                        title = tr("aura_sing_title", "Aura Sing"),
                        summary = singSummary,
                        backdrop = menuBackdrop,
                        entry = DropdownEntry(singItems),
                        expressive = effectiveExpressive,
                        position = if (showLyricSizeInMore) SheetItemPosition.MIDDLE else SheetItemPosition.BOTTOM,
                    )
                }
                if (showLyricSizeInMore) {
                    SheetDropdown(
                        icon = MiuixIcons.Symbol.EditSubtitle.toImageVector(),
                        title = tr("lyrics_size", "歌词大小"),
                        summary = lyricSizeLabel(model.lyricSize),
                        backdrop = menuBackdrop,
                        entry = DropdownEntry(LyricSize.entries.map { size ->
                            DropdownItem(
                                lyricSizeLabel(size),
                                selected = size == model.lyricSize,
                                onClick = { model.changeLyricSize(size) },
                            )
                        }),
                        expressive = effectiveExpressive,
                        position = SheetItemPosition.BOTTOM,
                    )
                }
            }
        }
    }
    if (!song.cloud) {
        AudioInfoDialog(
            song = song,
            show = audioInfoOpen,
            playingFormat = model.audioFormat.takeIf { model.current?.key == song.key },
            onDismissRequest = { audioInfoOpen = false },
        )
    }

}

internal fun qualityDropdownItems(
    levels: List<CloudQuality>,
    selected: StreamQuality,
    label: (CloudQuality) -> String,
    onSelected: (CloudQuality) -> Unit,
): List<DropdownItem> = canonicalQualityOrder(levels).map { level ->
    DropdownItem(label(level), selected = level.quality == selected, onClick = { onSelected(level) })
}

internal fun cloudQualityText(value: CloudQuality, stream: StreamInfo? = null, format: androidx.media3.common.Format? = null, isQq: Boolean = false, isKugou: Boolean = false): String {
    var audio = value.audio
    if (stream != null) audio = audio.copy(codec = stream.codec.ifBlank { audio.codec }, sampleRate = stream.sampleRate.takeIf { it > 0 } ?: audio.sampleRate,
        bitrate = stream.bitrate.takeIf { it > 0 } ?: audio.bitrate, bits = stream.bits.takeIf { it > 0 } ?: audio.bits).withFormat(format)
    return buildList {
        add(qualityName(value.quality, isQq, isKugou)); if (audio.codec.isNotBlank()) add(audio.codec.uppercase())
        val specs = buildList {
            if (audio.sampleRate > 0) add("${java.text.DecimalFormat("0.###").format(audio.sampleRate / 1000.0)} ${tr("khz", "kHz")}")
            if (audio.bits > 0) add("${audio.bits}-${tr("bit", "bit")}")
            if (audio.bitrate > 0) add("${audio.bitrate / 1000}${tr("kbps", "kb/s")}")
        }
        if (specs.isNotEmpty()) add(specs.joinToString(" / "))
    }.joinToString(" · ")
}

internal fun cloudDownloadText(value: CloudQuality, song: btm.m.auraplayer.data.Song): String {
    val bytes = if (value.audio.bitrate > 0 && song.duration > 0)
        value.audio.bitrate.toLong() * song.duration / 1000L / 8L else 0L
    val size = if (bytes > 0) String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f)) else "—"
    return "${qualityName(value.quality, song.isQq, song.isKugou)} · $size"
}
private fun timerText(ms: Long) = "${(ms + 999) / 60_000}:${((ms + 999) / 1000 % 60).toString().padStart(2, '0')}"
private fun speedText(speed: Float) = speed.toString().removeSuffix(".0") + "×"
