// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.AuraViewModel
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 心动：酷狗个性化推荐歌曲，支持全部播放、随机播放与换一批。 */
@Composable
internal fun KugouGuessPage(model: AuraViewModel, padding: PaddingValues) {
    val songs = model.kugouGuessSongs
    LaunchedEffect(model.cloudEnabled) { model.refreshKugouGuess() }
    // 和收藏页一样把列表滚动交给页面级 ScrollBehavior，大标题才会跟着收成顶栏小标题。
    val pageScroll = LocalPageScroll.current

    WheelLazyColumn(
        // 必须占满可用高度，否则列表短时滚动联动不成立，大标题收不起来，
        // 顶栏看起来就和收藏页不是一个动效。
        modifier = Modifier
            .fillMaxSize()
            .then(if (pageScroll != null) Modifier.nestedScroll(pageScroll.nestedScrollConnection) else Modifier),
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        item("guess_header") {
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
                    GuessChip(tr("refresh", "换一批")) { model.refreshKugouGuess(force = true) }
                    Spacer(Modifier.weight(1f))
                    if (songs.isNotEmpty()) {
                        Text(
                            "${
                                tr("song_count_prefix", "共")
                            }${songs.size}${tr("song_count_unit", "首")}",
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        if (songs.isEmpty()) {
            item("guess_state") {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        when {
                            model.kugouGuessLoading -> tr("loading", "加载中…")
                            model.kugouGuessFailed -> tr("heartbeat_failed", "获取心动推荐失败，点「换一批」重试")
                            else -> tr("heartbeat_empty", "暂无心动推荐")
                        },
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
        items(songs, key = { "guess-${it.key}" }) { song ->
            SongRow(
                song = song,
                model = model,
                onClick = { model.playFromListTap(songs, songs.indexOf(song)) },
            )
        }
        item("guess_bottom_space") { Spacer(Modifier.fillMaxWidth().padding(bottom = 8.dp)) }
    }
}

@Composable
internal fun GuessChip(label: String, primary: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(999.dp)
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .clip(shape)
            .background(
                if (primary) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.surfaceContainer
            )
            .pressBloom(interaction, shape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .defaultMinSize(minHeight = 34.dp)
            .padding(horizontal = 15.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (primary) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface,
        )
    }
}
