package btm.m.auraplayer.data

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
    private val unavailable = ConcurrentHashMap<String, Boolean>()

    fun markUnavailable(songKey: String, target: String) {
        unavailable[songKey + "@" + target] = true
    }

    fun isKnownUnavailable(songKey: String, target: String): Boolean =
        unavailable[songKey + "@" + target] == true

    fun normalizeText(raw: String): String = raw
        .replace(Regex("[（(【\\[][^）)\\]】]*[）)\\]】]"), " ")
        .replace(Regex("(?i)feat\\.?.*$"), " ")
        .replace(Regex("[\\s\u3000]+"), " ")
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
        if (isKnownUnavailable(original.key, target)) return null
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
