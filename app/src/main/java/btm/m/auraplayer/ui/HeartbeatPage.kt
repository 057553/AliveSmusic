// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.Song
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val HEARTBEAT_LIMIT = 30

/**
 * 当前生效的云端音源（底栏「心动」页用）。与首页/收藏页的口径一致：
 * 明确的单音源优先（默认音乐服务、首页内容）；「全部（聚合）」或本地首页时按已登录音源推断。
 */
internal fun heartbeatSource(model: AuraViewModel): String {
    val settings = model.settings.value
    for (candidate in listOf(settings.cloudSource, settings.homeContent)) {
        if (candidate == "qq" || candidate == "netease" || candidate == "kugou") return candidate
    }
    return when {
        model.account != null -> "netease"
        model.qqAccount != null || model.app.qqCookie.isNotBlank() -> "qq"
        model.kugouLoggedIn -> "kugou"
        else -> "netease"
    }
}

/** 心动：按当前音乐服务展示个性化推荐。此前整页写死酷狗，QQ/网易云音源下会播到酷狗歌曲并提示未登录酷狗。 */
@Composable
internal fun HeartbeatPage(model: AuraViewModel, padding: PaddingValues, open: (String) -> Unit) {
    when (heartbeatSource(model)) {
        "kugou" -> KugouGuessPage(model, padding)
        "qq" -> SourceHeartbeatPage(model, padding, source = "qq", onLogin = { open("qq_login") })
        else -> SourceHeartbeatPage(model, padding, source = "netease", onLogin = { open("login") })
    }
}

private class HeartbeatFeedState {
    var songs by mutableStateOf<List<Song>>(emptyList())
    var loading by mutableStateOf(true)
    var failed by mutableStateOf(false)
    var batch by mutableIntStateOf(0)
}

@Composable
private fun SourceHeartbeatPage(
    model: AuraViewModel,
    padding: PaddingValues,
    source: String,
    onLogin: () -> Unit,
) {
    val state = remember(source) { HeartbeatFeedState() }
    val loggedIn = if (source == "qq") {
        model.qqAccount != null || model.app.qqCookie.isNotBlank()
    } else {
        model.account != null
    }
    val sessionKey = if (source == "qq") {
        model.qqAccount?.userId ?: if (model.app.qqCookie.isNotBlank()) 1L else 0L
    } else {
        model.account?.userId ?: 0L
    }
    LaunchedEffect(source, sessionKey, state.batch) {
        if (!loggedIn) {
            state.songs = emptyList()
            state.loading = false
            state.failed = false
            return@LaunchedEffect
        }
        state.loading = true
        state.failed = false
        try {
            val previous = state.songs.mapTo(hashSetOf()) { it.key }
            val loaded = runCatching {
                if (source == "qq") model.loadQqHeartbeatSongs(state.batch, previous)
                else model.fetchCloudDailySongs(refresh = state.batch > 0)
            }.getOrNull().orEmpty()
            if (loaded.isNotEmpty()) {
                val fresh = loaded.distinctBy { it.key }
                state.songs = (if (state.batch > 0) fresh.sortedBy { it.key in previous } else fresh).take(HEARTBEAT_LIMIT)
                state.failed = false
            } else if (state.songs.isEmpty()) {
                state.failed = true
            }
        } finally {
            state.loading = false
        }
    }
    val songs = state.songs
    val pageScroll = LocalPageScroll.current
    WheelLazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .then(if (pageScroll != null) Modifier.nestedScroll(pageScroll.nestedScrollConnection) else Modifier),
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        item("heartbeat_header_$source") {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp)
                    .padding(top = 2.dp, bottom = 8.dp),
            ) {
                Text(
                    tr("heartbeat_summary", "根据你的听歌口味推荐，可随时换一批"),
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GuessChip(tr("play_all", "播放全部"), primary = true) {
                        if (songs.isNotEmpty()) model.play(songs, 0, shuffle = false)
                    }
                    GuessChip(tr("shuffle", "随机播放")) {
                        if (songs.isNotEmpty()) model.play(songs, 0, shuffle = true)
                    }
                    GuessChip(tr("refresh", "换一批")) {
                        if (loggedIn) state.batch++ else onLogin()
                    }
                    Spacer(Modifier.weight(1f))
                    if (songs.isNotEmpty()) {
                        Text(
                            "${tr("song_count_prefix", "共")}${songs.size}${tr("song_count_unit", "首")}",
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        if (songs.isEmpty()) {
            item("heartbeat_state_$source") {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    val text = when {
                        !loggedIn -> if (source == "qq") tr("qq_login_required", "请先登录 QQ音乐") else tr("login_required", "请先登录网易云音乐")
                        state.loading -> tr("loading", "加载中…")
                        state.failed -> tr("heartbeat_failed", "获取心动推荐失败，点「换一批」重试")
                        else -> tr("heartbeat_empty", "暂无心动推荐")
                    }
                    Text(
                        text,
                        color = if (!loggedIn) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        fontSize = 13.sp,
                        modifier = if (!loggedIn) Modifier.clickable(onClick = onLogin) else Modifier,
                    )
                }
            }
        }
        items(songs, key = { "heartbeat-$source-${it.key}" }) { song ->
            SongRow(
                song = song,
                model = model,
                onClick = { model.playFromListTap(songs, songs.indexOf(song)) },
            )
        }
        item("heartbeat_bottom_space_$source") { Spacer(Modifier.fillMaxWidth().padding(bottom = 8.dp)) }
    }
}