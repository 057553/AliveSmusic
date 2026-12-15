#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Aura+ v4: 删除 AuraViewModel 中重复的旧版 applyPlaybackSource/mapSongToPlaybackSourceAsync 块。
v2 补丁在 "vm_index_lookup2" 时只替换了第二个定义的函数体, 但旧的同步 applyPlaybackSource + 
mapSongToPlaybackSource(旧命名)重复块仍留在文件里, 造成 Conflicting overloads。
本脚本按行级特征删除重复定义。
"""
import os
import sys
from pathlib import Path

REPO = Path(os.environ.get("GITHUB_WORKSPACE", ".")).resolve()
p = "app/src/main/java/btm/m/auraplayer/AuraViewModel.kt"
t = (REPO / p).read_text(encoding="utf-8")

old_dup = '''    /** Aura+: 按「播放音源」设置把队列云端歌曲映射到目标平台; 失败或未匹配则保留原音源。仅映射前 16 首, 避免长队列阻塞。 */
    private fun applyPlaybackSource(queue: List<Song>): List<Song> {
        val target = settings.value.playbackSource
        if (target.isEmpty()) return queue
        if (queue.none { it.cloud }) return queue
        return queue.mapIndexed { index, song ->
            if (index >= 16) song else mapSongToPlaybackSource(song, target)
        }
    }

    /**
     * Aura+ v2: 异步跨源解析。入队时先保持原音源并把 URI 换成 aura://pendingcross/<原key>,
     * 在 IO 协程里做跨源匹配; 匹配成功后把队列里对应 item 热替换为目标平台真实 URI(保留播放进度);
     * 匹配失败则恢复原 URI。播放器解析层(service 侧)对 pendingcross 做一次性兜底同步解析。
     */
    private fun mapSongToPlaybackSourceAsync(song: Song, target: String, sourceId: Long) {
        val player = controller ?: return
        val index = player.currentMediaItems.indexOfFirst { it.mediaId == song.key }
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

new_dup = '''    private fun mediaItem(song: Song): MediaItem = mediaItem(song, 0L, false, null)
'''

if old_dup in t:
    t = t.replace(old_dup, new_dup, 1)
    (REPO / p).write_text(t, encoding="utf-8")
    print("OK v4_dedup_vm")
elif "mapSongToPlaybackSource(" in t and "mapSongToPlaybackSourceAsync" in t:
    # 结构变了, 输出上下文帮助诊断
    idx = t.find("private fun applyPlaybackSource")
    print("AMBIGUOUS: manual inspection needed")
    print(t[idx:idx+400] if idx >= 0 else "applyPlaybackSource not found")
else:
    print("SKIP v4_dedup_vm: duplicate block not found (already removed)")
print("AURA_V4_DONE")
