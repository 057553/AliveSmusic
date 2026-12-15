#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Aura+ patch for AliveSmusic (057553 fork).
云页(CLOUD tab)多平台展示 + 独立播放音源(跨源匹配播放)。
Fail-soft: 每个锚点独立替换, 失败跳过并在摘要中报告, 不中断其余改动。幂等: 重复执行输出 already_applied。
"""
import os
import sys
from pathlib import Path

REPO = Path(os.environ.get("GITHUB_WORKSPACE", ".")).resolve()
report = []

def _unescape(s: str) -> str:
    return s.replace("\\n", "\n").replace("\\t", "\t").replace('\\"', '"')

def read(rel: str) -> str:
    return (REPO / rel).read_text(encoding="utf-8")

def write(rel: str, text: str) -> None:
    (REPO / rel).write_text(text, encoding="utf-8")

def sub(text: str, old: str, new: str, label: str):
    old = _unescape(old)
    new = _unescape(new)
    if new.strip() in text and label != "nocheck":
        report.append(f"SKIP {label}: already applied")
        return text, False
    if old in text:
        report.append(f"OK   {label}")
        return text.replace(old, new, 1), True
    report.append(f"MISS {label}: anchor not found")
    return text, False

# ============ 1. AuraSettings.kt: 新字段 + 规范化 + 持久化 ============
p = "app/src/main/java/btm/m/auraplayer/data/AuraSettings.kt"
t = read(p)
t, _ = sub(t, '''    /** Which cloud provider(s) the Cloud tab shows: "netease", "qq", "kugou" or "all". */
    val cloudSource: String = "kugou",''',
'''    /** Which cloud provider(s) the Cloud tab shows: "netease", "qq", "kugou" or "all". */
    val cloudSource: String = "kugou",
    /** Aura+: providers displayed on the Cloud tab (subset of netease/qq/kugou). Empty = legacy single-source behavior. */
    val cloudDisplaySources: Set<String> = emptySet(),
    /** Aura+: independent playback provider for cloud songs; "" = follow display source. */
    val playbackSource: String = "",''', "settings_fields")

t, _ = sub(t, '''            cloudSource = prefs.getString("cloudSource", "kugou")!!.takeIf { it in setOf("netease", "qq", "kugou", "all") } ?: "kugou",''',
'''            cloudSource = prefs.getString("cloudSource", "kugou")!!.takeIf { it in setOf("netease", "qq", "kugou", "all") } ?: "kugou",
            cloudDisplaySources = (prefs.getStringSet("cloudDisplaySources", null) ?: emptySet())
                .filter { it == "netease" || it == "qq" || it == "kugou" }.toSortedSet(),
            playbackSource = prefs.getString("playbackSource", "")!!.takeIf { it == "netease" || it == "qq" || it == "kugou" } ?: "",''', "settings_decode")

t, _ = sub(t, '''        ).let { loaded ->
            val source = loaded.cloudSource.takeIf { it in setOf("netease", "qq", "kugou", "all") } ?: "kugou"
            loaded.copy(
                kugouOnly = source == "kugou",''',
'''        ).let { loaded ->
            val source = loaded.cloudSource.takeIf { it in setOf("netease", "qq", "kugou", "all") } ?: "kugou"
            loaded.copy(
                cloudDisplaySources = loaded.cloudDisplaySources.filter { it == "netease" || it == "qq" || it == "kugou" }.toSortedSet(),
                playbackSource = loaded.playbackSource.takeIf { it == "netease" || it == "qq" || it == "kugou" } ?: "",
                kugouOnly = source == "kugou",''', "settings_read_norm")

t, _ = sub(t, '''        val v = transform(value).let {
            val source = it.cloudSource.takeIf { s -> s in setOf("netease", "qq", "kugou", "all") } ?: "kugou"
            it.copy(
                kugouOnly = source == "kugou",''',
'''        val v = transform(value).let {
            val source = it.cloudSource.takeIf { s -> s in setOf("netease", "qq", "kugou", "all") } ?: "kugou"
            it.copy(
                cloudDisplaySources = it.cloudDisplaySources.filter { d -> d == "netease" || d == "qq" || d == "kugou" }.toSortedSet(),
                playbackSource = it.playbackSource.takeIf { s -> s == "netease" || s == "qq" || s == "kugou" } ?: "",
                kugouOnly = source == "kugou",''', "settings_update_norm")

t, _ = sub(t, '''            .putString("cloudSource", v.cloudSource).putString("cloudSearchSource", v.cloudSearchSource)''',
'''            .putString("cloudSource", v.cloudSource).putString("cloudSearchSource", v.cloudSearchSource)
            .putStringSet("cloudDisplaySources", v.cloudDisplaySources)
            .putString("playbackSource", v.playbackSource)''', "settings_persist")
write(p, t)

# ============ 2. CloudHubPage.kt: 云页按多选集合渲染 ============
p = "app/src/main/java/btm/m/auraplayer/ui/CloudHubPage.kt"
t = read(p)
t, _ = sub(t, '''    val showNetease = !settings.kugouOnly && source != "qq" && source != "kugou"
    val showQq = !settings.kugouOnly && source != "netease" && source != "kugou"
    val showKugou = settings.kugouOnly || (source != "netease" && source != "qq")''',
'''    val auraDisplaySources = run {
        val multi = settings.cloudDisplaySources.filter { it == "netease" || it == "qq" || it == "kugou" }
        if (multi.isNotEmpty() && !settings.kugouOnly) multi.toSortedSet() else setOf(source)
    }
    val showNetease = !settings.kugouOnly && ("netease" in auraDisplaySources)
    val showQq = !settings.kugouOnly && ("qq" in auraDisplaySources)
    val showKugou = settings.kugouOnly || ("kugou" in auraDisplaySources)''', "cloudhub_multisource")
write(p, t)

# ============ 3. CrossSourceResolver.kt: 新文件(跨源匹配器) ============
p = "app/src/main/java/btm/m/auraplayer/data/CrossSourceResolver.kt"
if not (REPO / p).exists():
    write(p, '''package btm.m.auraplayer.data

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Aura+ 跨源匹配: 把其它平台的云端歌曲映射到目标平台的 Song。
 * 策略: 标题 Dice 相似度 + 歌手相似度加权 + 时长差修正, 达到阈值才采纳;
 * 结果进程内缓存, 同一首歌只搜索一次; 匹配失败返回 null, 调用方回退原音源。
 */
object CrossSourceResolver {

    private val cache = ConcurrentHashMap<String, Song?>()

    fun normalizeText(raw: String): String = raw
        .replace(Regex("[（(【\\\\[][^）)\\\\]】]*[）)\\\\]】]"), " ")
        .replace(Regex("(?i)feat\\\\.?.*$"), " ")
        .replace(Regex("[\\\\s\\u3000]+"), " ")
        .trim()
        .lowercase(Locale.US)

    private fun bigrams(text: String): Set<String> {
        val cleaned = normalizeText(text)
        if (cleaned.length < 2) return if (cleaned.isEmpty()) emptySet() else setOf(cleaned)
        return (0 until cleaned.length - 1).map { cleaned.substring(it, it + 2) }.toSet()
    }

    private fun similarity(a: String, b: String): Int {
        val x = bigrams(a)
        val y = bigrams(b)
        if (x.isEmpty() || y.isEmpty()) return 0
        val inter = x.count { it in y }
        return inter * 200 / (x.size + y.size)
    }

    private fun providerOf(song: Song): String = when {
        song.provider == PROVIDER_QQ -> PROVIDER_QQ
        song.provider == PROVIDER_KUGOU -> PROVIDER_KUGOU
        song.cloud -> "netease"
        else -> ""
    }

    /**
     * @param search 按关键词在目标平台搜索并返回候选 Song 列表(由调用方注入对应平台 API)。
     */
    suspend fun resolve(
        original: Song,
        target: String,
        search: suspend (String) -> List<Song>,
    ): Song? {
        if (!original.cloud) return null
        if (providerOf(original) == target) return original
        val cacheKey = original.key + "@" + target
        if (cache.containsKey(cacheKey)) return cache[cacheKey]
        var best: Song? = null
        var bestScore = 0
        val queries = buildList {
            val title = original.title.trim()
            val artist = original.artist.trim()
            if (title.isNotEmpty() && artist.isNotEmpty()) add(artist + " " + title)
            if (title.isNotEmpty()) add(title)
        }
        queryLoop@ for (query in queries) {
            val candidates = runCatching { search(query) }.getOrNull().orEmpty()
            for (candidate in candidates) {
                if (providerOf(candidate) != target) continue
                if (candidate.title.isBlank()) continue
                var score = similarity(original.title, candidate.title) * 55 / 100 +
                    similarity(original.artist, candidate.artist) * 45 / 100
                val durationDiff = abs(candidate.duration - original.duration)
                when {
                    original.duration > 0 && durationDiff <= 3000 -> score += 12
                    original.duration > 0 && durationDiff <= 8000 -> score += 5
                    original.duration > 0 && durationDiff > 25000 -> score -= 18
                }
                if (durationDiff > 45000) continue
                if (score > bestScore) {
                    bestScore = score
                    best = candidate
                }
            }
            if (bestScore >= 70) break@queryLoop
        }
        val result = if (bestScore >= 62) best else null
        cache[cacheKey] = result
        return result
    }
}
''')
    report.append("OK   cross_source_resolver_new_file")
else:
    report.append("SKIP cross_source_resolver_new_file: exists")

# ============ 4. AuraViewModel.kt: 播放入口跨源拦截 ============
p = "app/src/main/java/btm/m/auraplayer/AuraViewModel.kt"
t = read(p)
t, _ = sub(t, '''        if (queue.isEmpty()) return
        val player = controller ?: run { error = tr("player_connecting", "播放服务正在连接，请稍后重试"); return }
        cancelHeartbeat()''',
'''        if (queue.isEmpty()) return
        val player = controller ?: run { error = tr("player_connecting", "播放服务正在连接，请稍后重试"); return }
        val auraQueue = applyPlaybackSource(queue)
        cancelHeartbeat()''', "viewmodel_play_intercept")

t, _ = sub(t, '''        registerSongs(queue)
        val items = queue.map { mediaItem(it, sourceId) }''',
'''        registerSongs(auraQueue)
        val items = auraQueue.map { mediaItem(it, sourceId) }''', "viewmodel_play_use_mapped")

t, _ = sub(t, '''    private fun mediaItem(
        song: Song,
        sourceId: Long = 0L,''',
'''    /** Aura+: 按「播放音源」设置把队列云端歌曲映射到目标平台; 失败或未匹配则保留原音源。仅映射前 16 首, 避免长队列阻塞。 */
    private fun applyPlaybackSource(queue: List<Song>): List<Song> {
        val target = settings.value.playbackSource
        if (target.isEmpty()) return queue
        if (queue.none { it.cloud }) return queue
        return queue.mapIndexed { index, song ->
            if (index >= 16) song else mapSongToPlaybackSource(song, target)
        }
    }

    private fun mapSongToPlaybackSource(song: Song, target: String): Song {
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

    private fun mediaItem(
        song: Song,
        sourceId: Long = 0L,''', "viewmodel_helpers")
write(p, t)

# ============ 5. SettingsPages.kt: 设置界面(展示平台组合 + 播放音源) ============
p = "app/src/main/java/btm/m/auraplayer/ui/SettingsPages.kt"
t = read(p)
t, _ = sub(t, '''                if (source == "all") {
                    model.updateSettings {
                        it.copy(
                            cloudSource = "all",
                            kugouOnly = false,
                            cloudDisabled = false,
                        )
                    }
                } else {
                    model.updateSettings { it.copy(cloudDisplaySources = emptySet()) }
                    model.selectMusicSource(source)
                }
            }''',
'''                if (source == "all") {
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
            }''', "settings_ui_group")
write(p, t)

# ============ 摘要 ============
summary = "Aura+ patch summary:\\n" + "\\n".join(report)
print(summary)
missing = [r for r in report if r.startswith("MISS")]
if missing:
    print(f"WARNING: {len(missing)} anchor(s) missed, changes skipped for those anchors.")
    sys.exit(0)
print("AURA_PATCH_DONE")
