#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Aura+ v5: 结构化清理 AuraViewModel 中所有重复的跨源辅助定义。
策略: 找到从第一个 "private fun applyPlaybackSource" 定义开始的连续区段,
保留第一组(异步版 applyPlaybackSource + mapSongToPlaybackSourceAsync),
删除其后所有重复的 applyPlaybackSource / mapSongToPlaybackSource(同步版) 定义块,
直到遇到 "private fun mediaItem(" 为止 —— 该区段整体重写为规范版本。

直接把从首个 applyPlaybackSource 注释头到 mediaItem( 之前的所有内容,
替换成干净的规范实现, 一次到位, 不依赖脆弱的精确文本匹配。
"""
import os
import sys
from pathlib import Path

REPO = Path(os.environ.get("GITHUB_WORKSPACE", ".")).resolve()
p = "app/src/main/java/btm/m/auraplayer/AuraViewModel.kt"
t = (REPO / p).read_text(encoding="utf-8")

start_marker = "/** Aura+: 按「播放音源」设置把队列云端歌曲映射到目标平台"
end_marker = "    private fun mediaItem(\n        song: Song,\n        sourceId: Long = 0L,"

first = t.find(start_marker)
if first < 0:
    print("MISS start marker")
    sys.exit(0)
# end: 最后一个 mediaItem( 完整定义前(我们替换到第一个出现在 first 之后的 mediaItem 定义)
end = t.find(end_marker, first)
if end < 0:
    print("MISS end marker")
    sys.exit(0)

clean = '''    /** Aura+: 按「播放音源」设置把队列云端歌曲映射到目标平台; 失败或未匹配则保留原音源。仅映射前 16 首, 避免长队列阻塞。 */
    private fun applyPlaybackSource(queue: List<Song>): List<Song> {
        val target = settings.value.playbackSource
        if (target.isEmpty()) return queue
        if (queue.none { it.cloud }) return queue
        queue.take(16).forEach { song ->
            val currentProvider = when {
                song.provider == PROVIDER_QQ -> PROVIDER_QQ
                song.provider == PROVIDER_KUGOU -> PROVIDER_KUGOU
                else -> if (song.cloud) "netease" else ""
            }
            if (song.cloud && currentProvider != target) mapSongToPlaybackSourceAsync(song, target, 0L)
        }
        return queue
    }

    /**
     * Aura+ v2: 异步跨源解析。入队时先保持原音源并把 URI 换成 aura://pendingcross/<原key>,
     * 在 IO 协程里做跨源匹配; 匹配成功后把队列里对应 item 热替换为目标平台真实 URI(保留播放进度);
     * 匹配失败则恢复原 URI。播放器解析层(service 侧)对 pendingcross 做一次性兜底同步解析。
     */
    private fun mapSongToPlaybackSourceAsync(song: Song, target: String, sourceId: Long) {
        val player = controller ?: return
        var index = -1
        for (i in 0 until player.mediaItemCount) {
            if (player.getMediaItemAt(i).mediaId == song.key) { index = i; break }
        }
        if (index < 0) return
        val originalUri = song.uri
        btm.m.auraplayer.data.PlaybackPendingIndex.register(song, target)
        val pendingUri = "aura://pendingcross/" + android.util.Base64.encodeToString(
            song.key.toByteArray(Charsets.UTF_8),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
        ).trim()
        val pendingItem = mediaItem(
            song.copy(uri = pendingUri),
            sourceId,
            qualityOverride = btm.m.auraplayer.playback.StreamQuality.STANDARD,
        )
        runCatching { player.replaceMediaItem(index, pendingItem) }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val mapped = runCatching {
                btm.m.auraplayer.data.CrossSourceResolver.resolve(song, target) { keyword ->
                    when (target) {
                        PROVIDER_KUGOU -> app.kugou.searchSongs(keyword, 1, 15).map { k ->
                            Song(
                                id = 0,
                                title = k.title,
                                artist = k.artist,
                                album = k.album,
                                duration = k.durationMs,
                                uri = "aura://kugou/" + k.hash + "?albumAudioId=" + k.albumAudioId +
                                    (if (k.lyricRef.isNotEmpty()) "&lyricRef=" + k.lyricRef else ""),
                                artwork = k.artwork,
                                cloud = true,
                                provider = PROVIDER_KUGOU,
                                vip = k.vip,
                                albumRemoteId = k.albumAudioId,
                            )
                        }
                        PROVIDER_QQ -> qqApiSnapshot().searchCategory(keyword, SearchCategory.SONG, 0, false)
                            .items.mapNotNull { it.song }.filter { it.provider == PROVIDER_QQ }
                        else -> app.api.searchCategory(keyword, SearchCategory.SONG, 0, false)
                            .items.mapNotNull { it.song }
                    }
                }
            }.getOrNull()
            val currentPlayer = controller ?: return@launch
            var currentIndex = -1
            for (i in 0 until currentPlayer.mediaItemCount) {
                if (currentPlayer.getMediaItemAt(i).mediaId == song.key) { currentIndex = i; break }
            }
            if (currentIndex < 0) return@launch
            val finalSong = mapped ?: song.copy(uri = originalUri)
            if (mapped == null) {
                btm.m.auraplayer.data.CrossSourceResolver.markUnavailable(song.key, target)
            }
            val finalItem = mediaItem(finalSong, sourceId)
            runCatching { currentPlayer.replaceMediaItem(currentIndex, finalItem) }
        }
    }

'''
# first 处是注释头; 注释头之前可能有 "private fun mediaItem(song: Song): MediaItem = ..." 单行版, 保留
t2 = t[:first] + clean.lstrip("\n").rstrip() + "\n\n" + t[end:]
(REPO / p).write_text(t2, encoding="utf-8")
count_after = t2.count("private fun applyPlaybackSource")
count_async = t2.count("private fun mapSongToPlaybackSourceAsync")
count_sync = t2.count("private fun mapSongToPlaybackSource(")
print("OK v5_structural_cleanup: applyPlaybackSource=%d async=%d sync=%d" % (count_after, count_async, count_sync))
if count_after != 1 or count_sync != 0 or count_async != 1:
    print("WARNING: unexpected counts")
print("AURA_V5_DONE")
