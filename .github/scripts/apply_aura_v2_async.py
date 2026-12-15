#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Aura+ v2 patch: 跨源播放完全异步化。
把 ViewModel 里的同步 runBlocking 搜索替换为:
1) 播放入队保持原音源 + 标记 pending Aura+ 替换;
2) viewModelScope 异步解析, 完成后无感热替换队列中的对应 MediaItem(保留进度);
3) PlaybackService 解析层兜底: 遇 pending 的 aura://pendingcross/ 歌曲时在 loader 线程同步解析一次。
幂等, fail-soft。
"""
import os
import sys
from pathlib import Path

REPO = Path(os.environ.get("GITHUB_WORKSPACE", ".")).resolve()
report = []

def read(rel):
    return (REPO / rel).read_text(encoding="utf-8")

def write(rel, text):
    (REPO / rel).write_text(text, encoding="utf-8")

def sub(text, old, new, label):
    if new.strip() in text and label != "nocheck":
        report.append("SKIP " + label + ": already applied")
        return text, False
    if old in text:
        report.append("OK   " + label)
        return text.replace(old, new, 1), True
    report.append("MISS " + label + ": anchor not found")
    return text, False

# ============ 1. AuraViewModel: 同步映射 -> 异步热替换 ============
p = "app/src/main/java/btm/m/auraplayer/AuraViewModel.kt"
t = read(p)

old_block = '''    private fun mapSongToPlaybackSource(song: Song, target: String): Song {
        if (!song.cloud) return song
        val currentProvider = when {
            song.provider == PROVIDER_QQ -> PROVIDER_QQ
            song.provider == PROVIDER_KUGOU -> PROVIDER_KUGOU
            else -> "netease"
        }
        if (currentProvider == target) return song
        return runBlocking {
            runCatching {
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
                } ?: song
            }.getOrDefault(song)
        }
    }
'''

new_block = '''    /**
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
            val currentIndex = currentPlayer.currentMediaItems.indexOfFirst { it.mediaId == song.key }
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
t, ok1 = sub(t, old_block, new_block, "vm_async_map")

old_apply = '''        return queue.mapIndexed { index, song ->
            if (index >= 16) song else mapSongToPlaybackSource(song, target)
        }
    }
'''
new_apply = '''        val sourceId = 0L
        queue.take(16).forEach { song ->
            val currentProvider = when {
                song.provider == PROVIDER_QQ -> PROVIDER_QQ
                song.provider == PROVIDER_KUGOU -> PROVIDER_KUGOU
                else -> if (song.cloud) "netease" else ""
            }
            if (song.cloud && currentProvider != target) mapSongToPlaybackSourceAsync(song, target, sourceId)
        }
        return queue
    }
'''
t, ok2 = sub(t, old_apply, new_apply, "vm_async_apply")
write(p, t)

# ============ 2. CrossSourceResolver: 增加 markUnavailable 与可用性检查 ============
p = "app/src/main/java/btm/m/auraplayer/data/CrossSourceResolver.kt"
t = read(p)
old_c = '''    private val cache = ConcurrentHashMap<String, Song?>()
'''
new_c = '''    private val cache = ConcurrentHashMap<String, Song?>()
    private val unavailable = ConcurrentHashMap<String, Boolean>()

    fun markUnavailable(songKey: String, target: String) {
        unavailable[songKey + "@" + target] = true
    }

    fun isKnownUnavailable(songKey: String, target: String): Boolean =
        unavailable[songKey + "@" + target] == true
'''
t, ok3 = sub(t, old_c, new_c, "resolver_unavailable")
old_r = '''        val cacheKey = original.key + "@" + target
        if (cache.containsKey(cacheKey)) return cache[cacheKey]
'''
new_r = '''        val cacheKey = original.key + "@" + target
        if (cache.containsKey(cacheKey)) return cache[cacheKey]
        if (isKnownUnavailable(original.key, target)) return null
'''
t, ok4 = sub(t, old_r, new_r, "resolver_check_unavailable")
write(p, t)

# ============ 3. PlaybackService: pendingcross 兜底解析(loader 线程) ============
p = "app/src/main/java/btm/m/auraplayer/playback/PlaybackService.kt"
t = read(p)
old_s = '''            } else if (spec.uri.scheme == "aura" && spec.uri.host == "kugou") {'''
new_s = '''            } else if (spec.uri.scheme == "aura" && spec.uri.host == "pendingcross") {
                // Aura+ 兜底: ViewModel 异步替换未完成时, loader 线程同步解析一次。
                // pendingcross/<base64(key)> 的目标音源由 ViewModel 侧 pendingProviderMap 静态索引提供。
                val encoded = spec.uri.lastPathSegment ?: throw java.io.IOException("INVALID_PENDING")
                val key = try {
                    String(android.util.Base64.decode(encoded, android.util.Base64.URL_SAFE), Charsets.UTF_8)
                } catch (e: Exception) { throw java.io.IOException("INVALID_PENDING") }
                val target = btm.m.auraplayer.data.PlaybackPendingIndex.targetFor(key)
                    ?: throw java.io.IOException("PENDING_NO_TARGET")
                val original = btm.m.auraplayer.data.PlaybackPendingIndex.songFor(key)
                    ?: throw java.io.IOException("PENDING_NO_SONG")
                if (btm.m.auraplayer.data.CrossSourceResolver.isKnownUnavailable(key, target)) {
                    throw java.io.IOException("PENDING_UNAVAILABLE")
                }
                val app2 = application as AuraApplication
                val mapped = kotlinx.coroutines.runBlocking {
                    runCatching {
                        btm.m.auraplayer.data.CrossSourceResolver.resolve(original, target) { keyword ->
                            when (target) {
                                btm.m.auraplayer.data.PROVIDER_KUGOU -> app2.kugou.searchSongs(keyword, 1, 15).map { k ->
                                    btm.m.auraplayer.data.KugouApiBridge.toSong(k)
                                }
                                btm.m.auraplayer.data.PROVIDER_QQ -> app2.qq.searchCategory(keyword, btm.m.auraplayer.data.SearchCategory.SONG, 0, false)
                                    .items.mapNotNull { it.song }.filter { it.provider == btm.m.auraplayer.data.PROVIDER_QQ }
                                else -> app2.api.searchCategory(keyword, btm.m.auraplayer.data.SearchCategory.SONG, 0, false)
                                    .items.mapNotNull { it.song }
                            }
                        }
                    }.getOrNull()
                } ?: throw java.io.IOException("PENDING_UNRESOLVED")
                if (mapped == original) throw java.io.IOException("PENDING_UNRESOLVED")
                spec.withUri(android.net.Uri.parse(mapped.uri))
            } else if (spec.uri.scheme == "aura" && spec.uri.host == "kugou") {'''
t, ok5 = sub(t, old_s, new_s, "service_pending_fallback")
write(p, t)

# ============ 4. PlaybackPendingIndex + KugouApiBridge: 新文件(静态索引与转换桥) ============
p = "app/src/main/java/btm/m/auraplayer/data/PlaybackPendingIndex.kt"
if not (REPO / p).exists():
    write(p, '''package btm.m.auraplayer.data

import java.util.concurrent.ConcurrentHashMap

/**
 * Aura+ 进程内 pending 索引: ViewModel 在发起异步跨源映射前登记
 * (key -> 原 Song + 目标音源), 供 PlaybackService 的 pendingcross 兜底解析读取。
 */
object PlaybackPendingIndex {

    private data class Entry(val song: Song, val target: String)

    private val entries = ConcurrentHashMap<String, Entry>()

    fun register(song: Song, target: String) {
        entries[song.key] = Entry(song, target)
        if (entries.size > 256) {
            val drop = entries.keys.take(entries.size - 256)
            drop.forEach { entries.remove(it) }
        }
    }

    fun songFor(key: String): Song? = entries[key]?.song

    fun targetFor(key: String): String? = entries[key]?.target
}

/** KugouSong -> Song 的转换桥, 供 PlaybackService 兜底路径复用(避免反射私有 ViewModel 逻辑)。 */
object KugouApiBridge {
    fun toSong(k: btm.m.auraplayer.data.KugouSong): Song = Song(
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
''')
    report.append("OK   pending_index_new_file")
else:
    report.append("SKIP pending_index_new_file: exists")

summary = "Aura+ v2 patch summary:\\n" + "\\n".join(report)
print(summary)
missing = [r for r in report if r.startswith("MISS")]
if missing:
    print("WARNING: %d anchor(s) missed" % len(missing))
print("AURA_V2_DONE")
