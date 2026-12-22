package btm.m.auraplayer.playback

import android.content.Context
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import java.io.File
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicReference

internal fun playbackAudioCacheKey(
    provider: String,
    trackId: String,
    quality: String,
    scope: String = "",
): String? = when (provider) {
    "netease", "qqmusic", "kugou" ->
        if (scope.isNotBlank()) "aura://$provider/$trackId?quality=$quality&scope=$scope"
        else "aura://$provider/$trackId?quality=$quality"
    else -> null
}

internal fun playbackAudioCacheFlags(flags: Int): Int =
    (flags and DataSpec.FLAG_DONT_CACHE_IF_LENGTH_UNKNOWN.inv()) or DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION

/**
 * v91: pure trial-clip heuristic used by both live probes and fully-cached entries.
 * Returns a human-readable reason when [lengthBytes] for an item expected to last [expectedMs]
 * can only be a short preview clip; null when the size looks normal or is unknown.
 */
internal fun looksLikeTrialAudioLength(lengthBytes: Long, expectedMs: Long, bitrate: Int): String? {
    if (lengthBytes <= 0L || expectedMs < 90_000L) return null
    if (bitrate > 0) {
        val estimatedMs = lengthBytes * 8_000L / bitrate
        if (estimatedMs in 1L..65_000L && estimatedMs * 100L < expectedMs * 55L) {
            return "估算时长=${estimatedMs}ms 远短于曲目=${expectedMs}ms（码率 ${bitrate}bps）"
        }
        // 已知码率且大小正常：不再用隐含码率兜底，避免误伤低码率播客。
        return null
    }
    val impliedBps = lengthBytes * 8_000.0 / expectedMs.toDouble()
    if (impliedBps in 1.0..28_000.0) {
        return "文件字节=${lengthBytes} 曲目=${expectedMs}ms 隐含码率=${impliedBps.toInt()}bps"
    }
    return null
}

internal fun migratePlaybackAudioCache(legacy: File, persistent: File): File = when {
    persistent.isDirectory || !legacy.isDirectory -> persistent
    legacy.renameTo(persistent) -> persistent
    else -> legacy
}

/** Disk cache for online audio. The cache key is the stable Aura URI and includes quality. */
object PlaybackAudioCache {
    private const val DEFAULT_MAX_BYTES = 2048L * 1024 * 1024
    private const val TRIAL_KEYS_PREF = "__trial_keys__"
    private val holder = AtomicReference<SimpleCache?>(null)
    private val trialKeys = java.util.Collections.synchronizedSet(HashSet<String>())
    private val streamMetaMemory = java.util.concurrent.ConcurrentHashMap<String, StreamInfo>()

    private fun streamMetaPrefs(context: Context) =
        context.applicationContext.getSharedPreferences("aura.playback.stream_meta", Context.MODE_PRIVATE)

    internal fun saveStreamInfo(context: Context, key: String, info: StreamInfo) {
        if (key.isBlank()) return
        streamMetaMemory[key] = info
        val encoded = org.json.JSONObject()
            .put("level", info.level)
            .put("codec", info.codec)
            .put("bitrate", info.bitrate)
            .put("sampleRate", info.sampleRate)
            .put("bits", info.bits)
            .put("isTrial", info.isTrial)
            .toString()
        streamMetaPrefs(context).edit().putString(key, encoded).apply()
    }

    internal fun readStreamInfo(context: Context, key: String): StreamInfo? {
        if (key.isBlank()) return null
        streamMetaMemory[key]?.let { return it }
        val raw = streamMetaPrefs(context).getString(key, null) ?: return null
        return runCatching {
            val o = org.json.JSONObject(raw)
            StreamInfo(
                level = o.optString("level"),
                codec = o.optString("codec"),
                bitrate = o.optInt("bitrate"),
                sampleRate = o.optInt("sampleRate"),
                bits = o.optInt("bits"),
                isTrial = o.optBoolean("isTrial"),
            ).also { streamMetaMemory[key] = it }
        }.getOrNull()
    }

    internal fun removeStreamInfo(context: Context, key: String) {
        if (key.isBlank()) return
        streamMetaMemory.remove(key)
        streamMetaPrefs(context).edit().remove(key).apply()
    }

    internal fun markTrialKey(context: Context, key: String) {
        if (key.isBlank()) return
        trialKeys.add(key)
        val prefs = streamMetaPrefs(context)
        val persisted = HashSet(prefs.getStringSet(TRIAL_KEYS_PREF, emptySet()).orEmpty())
        if (persisted.add(key)) prefs.edit().putStringSet(TRIAL_KEYS_PREF, persisted).apply()
    }

    internal fun clearTrialKey(context: Context, key: String) {
        if (key.isBlank()) return
        trialKeys.remove(key)
        val prefs = streamMetaPrefs(context)
        val persisted = HashSet(prefs.getStringSet(TRIAL_KEYS_PREF, emptySet()).orEmpty())
        if (persisted.remove(key)) prefs.edit().putStringSet(TRIAL_KEYS_PREF, persisted).apply()
    }

    internal fun isTrialKey(context: Context, key: String): Boolean {
        if (key.isBlank()) return false
        if (key in trialKeys) return true
        val persisted = streamMetaPrefs(context).getStringSet(TRIAL_KEYS_PREF, null) ?: return false
        if (key in persisted) {
            trialKeys.add(key)
            return true
        }
        return false
    }

    @Synchronized
    fun get(context: Context): SimpleCache {
        holder.get()?.let { return it }
        val configuredBytes = runCatching {
            PlaybackPreferences(context.applicationContext).audioCacheMaxMb * 1024L * 1024L
        }.getOrDefault(DEFAULT_MAX_BYTES)
        val cache = SimpleCache(
            migratePlaybackAudioCache(legacyDirectory(context), persistentDirectory(context)),
            LeastRecentlyUsedCacheEvictor(configuredBytes),
            StandaloneDatabaseProvider(context.applicationContext),
        )
        holder.set(cache)
        return cache
    }

    fun isFullyCached(context: Context, key: String): Boolean {
        if (key.isBlank() || isTrialKey(context, key)) return false
        val cache = get(context)
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        return length > 0L && cache.isCached(key, 0L, length)
    }

    /** v91: content length of a cached entry (0 when absent/unknown), used to spot fully cached trial clips. */
    internal fun cachedLength(context: Context, key: String): Long {
        if (key.isBlank()) return 0L
        return ContentMetadata.getContentLength(get(context).getContentMetadata(key))
    }

    /** Returns an already-cached NetEase quality at or above [minQuality], preferring [preferred]. */
    fun findCachedQuality(
        context: Context,
        songId: Long,
        preferred: StreamQuality,
        minQuality: StreamQuality,
    ): StreamQuality? {
        if (songId <= 0L) return null
        if (isFullyCached(context, key(context, songId, preferred))) return preferred
        for (candidate in StreamQuality.entries.asReversed()) {
            if (candidate.ordinal < minQuality.ordinal) break
            if (candidate == preferred) continue
            if (isFullyCached(context, key(context, songId, candidate))) return candidate
        }
        return null
    }

    /** Returns an already-cached QQ Music quality at or above [minQuality], preferring [preferred]. */
    fun findCachedQqQuality(
        context: Context,
        mid: String,
        preferred: StreamQuality,
        minQuality: StreamQuality,
    ): StreamQuality? {
        if (mid.isBlank()) return null
        if (isFullyCached(context, qqKey(context, mid, preferred.level))) return preferred
        for (candidate in StreamQuality.entries.asReversed()) {
            if (candidate.ordinal < minQuality.ordinal) break
            if (candidate == preferred) continue
            if (isFullyCached(context, qqKey(context, mid, candidate.level))) return candidate
        }
        return null
    }

    @Synchronized
    fun trimToLimit(context: Context, maxBytes: Long) {
        val cache = holder.get() ?: return
        if (cache.cacheSpace <= maxBytes) return
        val entries = cache.keys.map { key ->
            val lastTouch = cache.getCachedSpans(key).maxOfOrNull { it.lastTouchTimestamp } ?: 0L
            key to lastTouch
        }.sortedBy { it.second }
        for ((key, _) in entries) {
            if (cache.cacheSpace <= maxBytes) break
            runCatching { cache.removeResource(key) }
        }
    }

    fun key(songId: Long, quality: StreamQuality): String = key(songId, quality.level)

    fun key(context: Context, songId: Long, quality: StreamQuality): String = key(context, songId, quality.level)

    internal fun key(songId: Long, level: String): String = checkNotNull(playbackAudioCacheKey("netease", "$songId", level))

    internal fun key(context: Context, songId: Long, level: String): String {
        val scope = (context.applicationContext as? btm.m.auraplayer.AuraApplication)?.neteaseAudioCacheScope().orEmpty()
        return checkNotNull(playbackAudioCacheKey("netease", "$songId", level, scope))
    }

    internal fun qqKey(context: Context, mid: String, level: String): String {
        val scope = (context.applicationContext as? btm.m.auraplayer.AuraApplication)?.qqAudioCacheScope().orEmpty()
        return checkNotNull(playbackAudioCacheKey("qqmusic", mid, level, scope))
    }

    fun size(context: Context): Long = holder.get()?.cacheSpace ?: listOf(persistentDirectory(context), legacyDirectory(context))
        .sumOf { directory -> directory.walkTopDown().filter(File::isFile).sumOf(File::length) }

    /** Copies a complete cached item, returning false when playback has only cached a partial range. */
    fun copyIfFullyCached(context: Context, key: String, output: File): Boolean {
        if (isTrialKey(context, key)) return false
        val cache = get(context)
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        if (length <= 0L || !cache.isCached(key, 0L, length)) return false
        val source = CacheDataSource.Factory().setCache(cache).setFlags(CacheDataSource.FLAG_BLOCK_ON_CACHE)
            .createDataSourceForDownloading()
        return runCatching {
            source.open(DataSpec.Builder().setUri(key).setPosition(0).setLength(length).build())
            output.parentFile?.mkdirs()
            output.outputStream().buffered().use { sink -> copy(source, sink) }
            source.close()
            output.length() == length
        }.getOrElse {
            runCatching { source.close() }
            output.delete()
            false
        }
    }

    @Synchronized
    fun clear(context: Context) {
        trialKeys.clear()
        streamMetaMemory.clear()
        streamMetaPrefs(context).edit().clear().apply()
        holder.get()?.let { cache -> cache.keys.toList().forEach(cache::removeResource) }
        if (holder.get() == null) {
            persistentDirectory(context).deleteRecursively()
            legacyDirectory(context).deleteRecursively()
        }
    }

    private fun legacyDirectory(context: Context) = context.cacheDir.resolve("audio-streams")
    private fun persistentDirectory(context: Context) = context.noBackupFilesDir.resolve("audio-streams")

    private fun copy(source: androidx.media3.datasource.DataSource, sink: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = source.read(buffer, 0, buffer.size)
            if (count == -1) break
            if (count > 0) sink.write(buffer, 0, count)
        }
    }
}
