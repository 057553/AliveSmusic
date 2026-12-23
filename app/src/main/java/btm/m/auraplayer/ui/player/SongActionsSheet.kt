package btm.m.auraplayer.ui.player

import btm.m.auraplayer.ui.AuraMotion

import androidx.compose.foundation.Image
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.R
import btm.m.auraplayer.data.*
import btm.m.auraplayer.ui.*
import com.kyant.backdrop.Backdrop
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.AddFolder
import top.yukonga.miuix.kmp.icon.symbol.Album2
import top.yukonga.miuix.kmp.icon.symbol.ContactsCircle
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Favorites
import top.yukonga.miuix.kmp.icon.symbol.FavoritesFill
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.Hide
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Layers
import top.yukonga.miuix.kmp.icon.symbol.Merge
import top.yukonga.miuix.kmp.icon.symbol.Playlist
import top.yukonga.miuix.kmp.icon.symbol.UploadCloud
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.preference.ArrowPreference
import java.util.UUID

internal data class SongActionRequest(val song: Song, val backdrop: Backdrop?, val remove: (() -> Unit)? = null)
internal val LocalSongActions = staticCompositionLocalOf<(SongActionRequest) -> Unit> { {} }
internal val LocalOpenTagEditor = staticCompositionLocalOf<(Song) -> Unit> { {} }

@Composable
internal fun SongActionsSheet(model: AuraViewModel, request: SongActionRequest, show: Boolean,
                              dismiss: () -> Unit, onDismissFinished: () -> Unit,
                              openPage: (String) -> Unit = {}) {
    val song = request.song
    // 仅酷狗模式下不显示网易云音乐云盘上传入口。
    val showCloudUpload = !song.cloud && model.showLocalCloudUpload && !model.settings.value.kugouOnly
    val editTags = LocalOpenTagEditor.current
    val foreground = sheetForeground()
    val expressive = if (LocalAppUiStyle.current == AppUiStyle.MATERIAL) {
        LocalAuraExpressiveScheme.current?.toPlayerExpressiveColors()
    } else null
    var artists by remember(song.key) { mutableStateOf(song.creditedArtists()) }
    var playlistOpen by remember(song.key) { mutableStateOf(false) }
    var playlistMounted by remember(song.key) { mutableStateOf(false) }
    var audioInfoOpen by remember(song.key) { mutableStateOf(false) }
    var blockConfirmOpen by remember(song.key) { mutableStateOf(false) }
    LaunchedEffect(show) {
        if (!show) {
            audioInfoOpen = false
            blockConfirmOpen = false
        }
    }
    LaunchedEffect(song.key) { artists = model.resolveSongArtists(song) }
    val historyRevision = model.history.revision
    val favorite = model.isFavorite(song)
    val favScale by animateFloatAsState(
        targetValue = if (favorite) 1f else 0.9f,
        animationSpec = AuraMotion.standard(),
        label = "favoriteScale",
    )
    val isOneUi = expressive == null && LocalAppUiStyle.current == AppUiStyle.ONE
    @Composable fun action(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, summary: String? = null,
                            enabled: Boolean = true, position: SheetItemPosition = SheetItemPosition.SINGLE, onClick: () -> Unit) {
        if (expressive != null || isOneUi) {
            SheetActionRow(icon, title, summary, enabled, expressive = expressive, position = position, onClick = onClick)
        } else {
            ArrowPreference(title, summary = summary,
                titleColor = BasicComponentColors(foreground, foreground.copy(alpha = .35f)),
                summaryColor = BasicComponentColors(foreground.copy(alpha = .68f), foreground.copy(alpha = .3f)),
                startAction = { Image(icon, null, Modifier.padding(end = 14.dp).size(24.dp), colorFilter = ColorFilter.tint(foreground)) },
                insideMargin = PaddingValues(horizontal = 20.dp, vertical = 12.dp), enabled = enabled, onClick = onClick)
        }
    }
    @Composable fun divider() {
        when {
            isOneUi -> HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), thickness = 0.75.dp, color = androidx.compose.ui.graphics.Color(rememberActiveOneUiPalette().divider))
            expressive == null -> HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), color = foreground.copy(alpha = .14f))
            else -> Spacer(Modifier.height(10.dp))
        }
    }
    val sheetModifier = if (expressive != null) {
        val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        Modifier.clip(sheetShape).background(expressive.surfaceContainerLow, sheetShape)
    } else {
        Modifier.neutralSheetMaterial(request.backdrop)
    }
    OverlayBottomSheet(show = show, onDismissRequest = dismiss, onDismissFinished = onDismissFinished,
        modifier = sheetModifier, backgroundColor = androidx.compose.ui.graphics.Color.Transparent,
        insideMargin = DpSize(0.dp, 0.dp), dragHandleColor = expressive?.dragHandleColor ?: foreground.copy(alpha = .45f), allowDismiss = !model.downloadBusy) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp)) {
            if (expressive != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(expressive.surfaceContainerHigh)
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Artwork(song.artwork, Modifier.size(56.dp), cornerRadius = 16.dp)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(song.title, color = expressive.onSurface, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(listOf(song.artist, song.album).filter(String::isNotBlank).joinToString(" · "), color = expressive.secondaryInk,
                            fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = { model.toggleFavorite(song) }, modifier = Modifier.size(44.dp)) {
                        Image(painterResource(if (favorite) R.drawable.ic_player_favorite_on else R.drawable.ic_player_favorite),
                            if (favorite) tr("unfavorite", "取消收藏") else tr("favorite", "收藏"),
                            Modifier.size(24.dp).graphicsLayer { scaleX = favScale; scaleY = favScale },
                            colorFilter = ColorFilter.tint(if (favorite) expressive.primary else expressive.onSurface))
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(song.artwork, Modifier.size(58.dp), cornerRadius = ListArtworkCornerRadius)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(song.title, color = foreground, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(listOf(song.artist, song.album).filter(String::isNotBlank).joinToString(" · "), color = foreground.copy(alpha = .68f),
                            fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = { model.toggleFavorite(song) }, modifier = Modifier.size(48.dp)) {
                        Image(painterResource(if (favorite) R.drawable.ic_player_favorite_on else R.drawable.ic_player_favorite),
                            if (favorite) tr("unfavorite", "取消收藏") else tr("favorite", "收藏"),
                            Modifier.size(26.dp).graphicsLayer { scaleX = favScale; scaleY = favScale }, colorFilter = ColorFilter.tint(foreground))
                    }
                }
            }
            divider()
            val groupModifier = if (expressive != null) Modifier.fillMaxWidth().padding(horizontal = 16.dp) else Modifier.fillMaxWidth()
            Column(groupModifier, verticalArrangement = Arrangement.spacedBy(if (expressive != null) 2.dp else 0.dp)) {
                if (song.netease) SongDownloadPreference(model, song, show, request.backdrop, expressive = expressive, position = SheetItemPosition.TOP)
                action(MiuixIcons.Symbol.Layers.toImageVector(), tr("play_next", "下一首播放"),
                    position = if (song.netease) SheetItemPosition.MIDDLE else SheetItemPosition.TOP) { model.enqueueNext(song); dismiss() }
                action(MiuixIcons.Symbol.Playlist.toImageVector(), tr("add_to_queue", "添加到播放队列"), position = SheetItemPosition.MIDDLE) { model.enqueue(song); dismiss() }
                action(MiuixIcons.Symbol.AddFolder.toImageVector(), tr("add_to_playlist", "收藏到歌单"),
                    position = if (showCloudUpload || request.remove != null) SheetItemPosition.MIDDLE else SheetItemPosition.BOTTOM) { playlistMounted = true; playlistOpen = true }
                if (showCloudUpload) {
                    action(
                        MiuixIcons.Symbol.UploadCloud.toImageVector(),
                        tr("netease_cloud_upload", "上传到音乐云盘"),
                        enabled = model.neteaseCloudUploadProgress == null,
                        position = if (request.remove != null) SheetItemPosition.MIDDLE else SheetItemPosition.BOTTOM,
                    ) {
                        model.uploadLocalSongsToNetease(listOf(song))
                        dismiss()
                    }
                }
                request.remove?.let { remove ->
                    action(MiuixIcons.Symbol.Delete.toImageVector(), tr("remove_from_playlist", "从歌单移除"), position = SheetItemPosition.BOTTOM) { remove(); dismiss() }
                }
            }
            divider()
            Column(groupModifier, verticalArrangement = Arrangement.spacedBy(if (expressive != null) 2.dp else 0.dp)) {
                action(MiuixIcons.Symbol.Album2.toImageVector(), tr("album", "专辑"), song.album, song.albumId > 0 || !song.cloud,
                    position = SheetItemPosition.TOP) { model.openSongAlbum(song); dismiss() }
                val artistPosition = SheetItemPosition.MIDDLE
                if (artists.size > 1) SheetDropdown(MiuixIcons.Symbol.ContactsCircle.toImageVector(), tr("artist", "艺术家"), song.artist, request.backdrop,
                    DropdownEntry(artists.map { artist -> DropdownItem(artist.name, enabled = !song.cloud || artist.id > 0,
                        icon = { Artwork(artist.artwork, it.size(30.dp), circular = true) },
                        onClick = { model.openSongArtist(song, artist); dismiss() }) }), expressive = expressive, position = artistPosition)
                else action(MiuixIcons.Symbol.ContactsCircle.toImageVector(), tr("artist", "艺术家"), song.artist, song.artistId > 0 || !song.cloud,
                    position = artistPosition) {
                    artists.firstOrNull()?.let { artist -> model.openSongArtist(song, artist) } ?: model.openSongArtist(song)
                    dismiss()
                }
                if (song.cloud) {
                    action(
                        MiuixIcons.Symbol.Merge.toImageVector(),
                        tr("production_team", "制作团队"),
                        position = SheetItemPosition.BOTTOM,
                    ) {
                        model.rememberSongForCredits(song)
                        dismiss()
                        openPage(songCreditsRoute(song))
                    }
                } else {
                    action(MiuixIcons.Symbol.File.toImageVector(), tr("tag_editor", "标签编辑器"), position = SheetItemPosition.MIDDLE) { dismiss(); editTags(song) }
                    action(MiuixIcons.Symbol.Info.toImageVector(), tr("audio_info", "音频信息"), position = SheetItemPosition.BOTTOM) { audioInfoOpen = true }
                }
            }
            if (!song.cloud) {
                divider()
                Column(groupModifier) {
                    SheetActionRow(
                        icon = MiuixIcons.Symbol.Hide.toImageVector(),
                        title = tr("block_song", "屏蔽该歌曲"),
                        expressive = expressive,
                        position = SheetItemPosition.SINGLE,
                        destructive = true,
                        onClick = { blockConfirmOpen = true },
                    )
                }
            }
        }
    }
    if (playlistMounted) SongPlaylistPicker(model, song, playlistOpen, request.backdrop,
        dismiss = { playlistOpen = false }, onDismissFinished = { playlistMounted = false })
    if (!song.cloud) {
        AudioInfoDialog(
            song = song,
            show = audioInfoOpen,
            playingFormat = model.audioFormat.takeIf { model.current?.key == song.key },
            onDismissRequest = { audioInfoOpen = false },
        )
        WindowDialog(
            show = blockConfirmOpen,
            title = tr("block_song_confirm_title", "屏蔽该歌曲？"),
            summary = tr(
                "block_song_confirm_summary",
                "屏蔽后，「%s」将不会在本地音乐库中显示，你可以在“设置 - 音频 - 扫描 - 已屏蔽的歌曲”中随时取消屏蔽。",
            ).format(song.title.ifBlank { tr("unknown_title", "未命名歌曲") }),
            titleTextAlign = TextAlign.Start,
            summaryTextAlign = TextAlign.Start,
            onDismissRequest = { blockConfirmOpen = false },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GlassDialogButton(
                    onClick = { blockConfirmOpen = false },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(tr("cancel", "取消"))
                }
                GlassDialogButton(
                    onClick = {
                        blockConfirmOpen = false
                        model.blockSong(song)
                        dismiss()
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text(tr("block_song_confirm_action", "屏蔽"))
                }
            }
        }
    }
}

@Composable
internal fun SongPlaylistPicker(model: AuraViewModel, song: Song, show: Boolean, backdrop: Backdrop?,
                               dismiss: () -> Unit, onDismissFinished: () -> Unit) {
    val foreground = sheetForeground()
    val revision = model.history.revision
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    // 弹层每次重新打开都回到干净状态，避免上一次的「添加失败」残留到下一次。
    LaunchedEffect(show) { if (show) { busy = false; failed = false } }
    var name by remember { mutableStateOf("") }
    var createOpen by remember { mutableStateOf(false) }
    val currentSource = model.settings.value.cloudSource
    // 先看歌曲自己的音源：全局默认音源（如仍是酷狗）不能把 QQ/网易云的歌带进酷狗歌单分支，
    // 否则会提示「请先登录酷狗概念版」并拒绝添加。
    val targetSource = when {
        song.isKugou -> "kugou"
        song.isQq -> "qq"
        song.netease -> "netease"
        currentSource == "kugou" || currentSource == "qq" || currentSource == "netease" -> currentSource
        else -> "local"
    }
    val kugouOwn = model.kugouPlaylists.filter { it.specialType != 5 && model.isKugouOwnPlaylist(it) }
    val neteaseOwn = model.cloudPlaylists.filter { it.creatorId == model.account?.userId && it.specialType != 5 }
    val qqOwn = model.qqPlaylists.filter { it.specialType != 5 }
    OverlayBottomSheet(show, title = tr("add_to_playlist", "收藏到歌单"), onDismissRequest = { if (!busy) dismiss() },
        onDismissFinished = onDismissFinished, modifier = Modifier.neutralSheetMaterial(backdrop),
        backgroundColor = androidx.compose.ui.graphics.Color.Transparent, insideMargin = DpSize(0.dp, 0.dp), allowDismiss = !busy,
        dragHandleColor = foreground.copy(alpha = .45f)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp)) {
            when {
                !song.cloud -> {
                    model.history.playlists().forEach { playlist ->
                        BasicComponent(title = playlist.name, summary = tr("local_playlist", "本地歌单"), onClick = {
                            model.history.savePlaylists(model.history.playlists().map {
                                if (it.id == playlist.id) it.copy(songKeys = (it.songKeys + song.key).distinct()) else it
                            }); dismiss()
                        })
                    }
                    BasicComponent(title = tr("new_playlist", "新建歌单"), onClick = { createOpen = true })
                }
                targetSource == "kugou" -> {
                    if (!model.kugouLoggedIn) {
                        Text(tr("kugou_login_required", "请先登录酷狗概念版"), Modifier.padding(20.dp), color = foreground)
                    }
                    if (!song.isKugou) {
                        Text(
                            tr("playlist_wrong_source_kugou", "当前音源为酷狗概念版，这首歌不是酷狗歌曲，无法加入酷狗歌单"),
                            Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                            color = foreground.copy(alpha = .7f),
                        )
                    }
                    kugouOwn.forEach { playlist ->
                        BasicComponent(title = playlist.name, summary = tr("kugou_playlist", "酷狗歌单"),
                            enabled = !busy && song.isKugou,
                            startAction = { Artwork(playlist.artwork, Modifier.padding(end = 12.dp).size(44.dp), cornerRadius = ListArtworkCornerRadius) },
                            onClick = {
                                busy = true; failed = false
                                model.kugouAddSongToPlaylist(playlist, song) { success ->
                                    busy = false; failed = !success; if (success) dismiss()
                                }
                            })
                    }
                    if (model.kugouLoggedIn && kugouOwn.isEmpty() && !model.kugouLoading) {
                        Text(tr("no_playlists", "暂无可用歌单"), Modifier.padding(20.dp), color = foreground.copy(alpha = .68f))
                    }
                    BasicComponent(title = tr("new_playlist", "新建歌单"), enabled = song.isKugou, onClick = { createOpen = true })
                }
                targetSource == "qq" -> {
                    if (model.qqAccount == null && model.app.qqUin.isBlank()) {
                        Text(tr("qq_login_required", "请先登录 QQ音乐"), Modifier.padding(20.dp), color = foreground)
                    }
                    Text(
                        tr("qq_playlist_add_unsupported", "QQ音乐暂不支持从客户端添加歌单，歌单可在 QQ音乐 App 内管理"),
                        Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        color = foreground.copy(alpha = .68f),
                    )
                    qqOwn.forEach { playlist ->
                        BasicComponent(title = playlist.name, summary = tr("qq_playlist", "QQ音乐歌单"), enabled = false,
                            startAction = { Artwork(playlist.artwork, Modifier.padding(end = 12.dp).size(44.dp), cornerRadius = ListArtworkCornerRadius) },
                            onClick = {})
                    }
                }
                else -> {
                    if (model.account == null) {
                        Text(tr("login_required", "请先登录网易云音乐"), Modifier.padding(20.dp), color = foreground)
                    }
                    if (!song.netease) {
                        Text(
                            tr("playlist_wrong_source_netease", "当前音源为网易云音乐，这首歌不是网易云歌曲，无法加入网易云歌单"),
                            Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                            color = foreground.copy(alpha = .7f),
                        )
                    }
                    neteaseOwn.forEach { playlist ->
                        BasicComponent(title = playlist.name, summary = tr("cloud_playlist", "云端歌单"),
                            enabled = !busy && song.netease,
                            startAction = { Artwork(playlist.artwork, Modifier.padding(end = 12.dp).size(44.dp), cornerRadius = ListArtworkCornerRadius) },
                            onClick = { busy = true; failed = false; model.addSongToCloudPlaylist(playlist, song) { success ->
                                busy = false; failed = !success; if (success) dismiss()
                            } })
                    }
                    if (model.cloudPlaylistsHasMore || model.cloudPlaylistsLoading || model.cloudPlaylistsFailed)
                        CloudPagingFooter(model.cloudPlaylistsLoading, model.cloudPlaylistsFailed, model::loadMoreCloudPlaylists)
                    if (model.account != null && neteaseOwn.isEmpty() && !model.cloudPlaylistsLoading)
                        Text(tr("no_playlists", "暂无可用歌单"), Modifier.padding(20.dp), color = foreground.copy(alpha = .68f))
                    BasicComponent(title = tr("new_playlist", "新建歌单"), enabled = song.netease, onClick = { createOpen = true })
                }
            }
            if (busy) Text(tr("saving", "正在保存…"), Modifier.padding(20.dp), color = foreground)
            if (failed) {
                val detail = if (targetSource == "kugou") model.kugouAddError else ""
                Text(
                    tr("playlist_add_failed", "添加失败，请点击歌单重试") + if (detail.isNotBlank()) "（$detail）" else "",
                    Modifier.padding(20.dp),
                    color = foreground,
                )
            }
        }
    }
    WindowDialog(createOpen, title = tr("new_playlist", "新建歌单"), titleTextAlign = androidx.compose.ui.text.style.TextAlign.Start,
        onDismissRequest = { createOpen = false }) {
        AuraTextField(name, { name = it }, singleLine = true, label = tr("playlist_name", "歌单名称"), modifier = Modifier.fillMaxWidth())
        GlassDialogButton({
            when {
                !song.cloud -> {
                    model.history.savePlaylists(model.history.playlists() + LocalPlaylist(UUID.randomUUID().toString(), name.trim(), listOf(song.key)))
                    createOpen = false; dismiss()
                }
                targetSource == "kugou" && song.isKugou -> {
                    model.kugouCreatePlaylistAndAddSong(name.trim(), song) { ok ->
                        if (ok) { createOpen = false; dismiss() }
                    }
                }
                targetSource == "netease" && song.netease -> {
                    model.createCloudPlaylistAndAddSong(name.trim(), song) { ok ->
                        if (ok) { createOpen = false; dismiss() }
                    }
                }
            }
        }, Modifier.fillMaxWidth().padding(top = 12.dp), enabled = name.isNotBlank()) { Text(tr("create", "创建")) }
    }
}
