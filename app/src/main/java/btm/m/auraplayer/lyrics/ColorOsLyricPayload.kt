// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import org.json.JSONObject

/**
 * ColorOS / OPPO 锁屏逐字歌词 —— 播放器主动发布 lyricInfo 协议构造器（借鉴 PEACE-MUSIC）。
 *
 * 做法：把当前歌曲的完整歌词时间轴构造成 JSON 字符串，写进本 App 平台 MediaSession 的
 * MediaMetadata["lyricInfo"]（见 androidx.media3.session.PlatformLyricsAccess）。
 * ColorOS SystemUI 原生读取该字段渲染锁屏歌词，逐字扫光进度取自 PlaybackState，
 * 不需要逐行改写 title，也不随播放进度反复更新 metadata。
 *
 * 三条 lane（全部用绝对播放时间 mm:ss.mmm）：
 *  - lyric            逐行 LRC，原生系统列表必需
 *  - rawLyric         逐字增强 LRC：<绝对ms>字，供卡拉OK逐字扫光
 *  - translationLyric 逐行翻译，起点对齐主句；罗马音/粤拼不是翻译，禁止写入
 */
internal object ColorOsLyricPayload {
    /** payload 上限 256KiB（协议建议），超限放弃注入，避免撑爆 Binder/Parcel */
    private const val MAX_JSON_BYTES = 256 * 1024
    private const val PROVIDER = "btm.m.auraplayer"

    /**
     * 构造 lyricInfo JSON。
     * @param lines      已解析的歌词（含逐字时间轴与翻译）
     * @param name       歌名
     * @param artist     歌手
     * @param songId     稳定歌曲 ID（本 App 用 song.key）
     * @param album      专辑名
     * @param generation 换曲单调递增代次，用于拒绝迟到的旧 payload
     * @return JSON 字符串；无有效歌词行或超限时返回 null
     */
    fun build(
        lines: List<LyricLine>,
        name: String,
        artist: String,
        songId: String,
        album: String,
        generation: Int,
    ): String? {
        val valid = lines.filter { it.text.isNotBlank() && it.start >= 0 }.sortedBy { it.start }
        if (valid.isEmpty()) return null
        val lyricSb = StringBuilder()
        val rawSb = StringBuilder()
        val transSb = StringBuilder()
        var hasWordTiming = false
        var hasTranslation = false

        for (line in valid) {
            val head = fmt(line.start.toLong())
            // 逐行 lane
            lyricSb.append('[').append(head).append(']').append(line.text.trim()).append('\n')

            // 逐字 lane：只发布源文件自带的真实逐字时间轴；纯 LRC 的合成逐字不写入 rawLyric。
            // syllable k 覆盖字符 [charEnd[k-1], charEnd[k])
            if (line.hasRealWordTiming()) {
                val starts = line.syllableStarts
                val ends = line.syllableEnds
                val chars = line.characterEnds
                val text = line.text
                if (starts != null && ends != null && chars != null &&
                    starts.size == chars.size && ends.size == starts.size && text.isNotEmpty()
                ) {
                    val sb = StringBuilder()
                    sb.append('[').append(head).append(']')
                    var lastEnd = line.start.toLong()
                    var count = 0
                    for (k in starts.indices) {
                        // 负起点在 ColorOS 协议里属于无效时间戳，跳过该字避免破坏整行解析。
                        if (starts[k] < 0) continue
                        val from = if (k == 0) 0 else chars[k - 1]
                        val to = chars[k].coerceAtMost(text.length)
                        if (from < 0 || from >= to || from >= text.length) continue
                        sb.append('<').append(fmt(starts[k].toLong())).append('>')
                        sb.append(text, from, to)
                        lastEnd = maxOf(lastEnd, ends[k].toLong())
                        count++
                    }
                    if (count > 0) {
                        // 末尾标签：标记最后一个字的视觉结束点（协议建议）
                        val end = maxOf(lastEnd, line.end.toLong())
                        if (end > 0) sb.append('<').append(fmt(end)).append('>')
                        sb.append('\n')
                        rawSb.append(sb)
                        hasWordTiming = true
                    }
                }
            }

            // 翻译 lane：只放真实翻译，绝不放罗马音/粤拼；多行翻译压平为一行，避免出现无时间戳续行。
            val translation = line.translation?.trim().orEmpty()
                .replace(Regex("\\s*\\r?\\n\\s*"), " / ")
            if (translation.isNotEmpty()) {
                transSb.append('[').append(head).append(']').append(translation).append('\n')
                hasTranslation = true
            }
        }

        val root = JSONObject().apply {
            put("songName", name)
            put("artist", artist)
            put("songId", songId)
            put("album", album)
            put("lyricType", 0)
            put("lyric", lyricSb.toString())
            if (hasWordTiming) put("rawLyric", rawSb.toString())
            if (hasTranslation) put("translationLyric", transSb.toString())
            put("provider", PROVIDER)
            put("source", "alivesmusic-v3")
            put("trackKey", "$songId|$name|$artist|${valid.size}")
            put("sessionGeneration", generation)
            put("noLyric", false)
        }
        val json = root.toString()
        return if (json.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) json else null
    }

    /** 毫秒 → mm:ss.mmm */
    private fun fmt(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val m = safe / 60_000
        val s = (safe % 60_000) / 1000
        val milli = safe % 1000
        return "%02d:%02d.%03d".format(m, s, milli)
    }
}