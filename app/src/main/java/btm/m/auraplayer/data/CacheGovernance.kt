package btm.m.auraplayer.data

import android.content.ComponentCallbacks2
import android.content.Context
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.BuildConfig
import btm.m.auraplayer.lyrics.LlmTranslator
import btm.m.auraplayer.playback.PlaybackAudioCache
import btm.m.auraplayer.playback.PlaybackPreferences
import btm.m.auraplayer.spatialcover.SpatialCoverManager
import coil3.SingletonImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal enum class MemoryPressure { RUNNING_LOW, UI_HIDDEN, COMPLETE }

internal data class MemoryTrimPlan(
    val clearImageMemory: Boolean = false,
    val clearLlmMemory: Boolean = false,
    val trimSpatialCoverMemory: Boolean = false,
    val snapshotPlayback: Boolean = false,
    val persistPlaybackBlocking: Boolean = false,
)

internal fun memoryTrimPlan(pressure: MemoryPressure): MemoryTrimPlan = when (pressure) {
    // 前台运行低内存只丢翻译这类可重建内存，不清封面/空间封面，避免播放中反复解码导致掉帧。
    MemoryPressure.RUNNING_LOW -> MemoryTrimPlan(clearLlmMemory = true)
    MemoryPressure.UI_HIDDEN -> MemoryTrimPlan(clearImageMemory = true, trimSpatialCoverMemory = true, snapshotPlayback = true)
    MemoryPressure.COMPLETE -> MemoryTrimPlan(
        clearImageMemory = true,
        clearLlmMemory = true,
        trimSpatialCoverMemory = true,
        snapshotPlayback = true,
        persistPlaybackBlocking = true,
    )
}

internal fun memoryPressureFromTrimLevel(level: Int): MemoryPressure? = when {
    level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> MemoryPressure.COMPLETE
    level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> MemoryPressure.UI_HIDDEN
    level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> MemoryPressure.RUNNING_LOW
    else -> null
}

internal data class AppCacheResetPlan(
    val clearCloudMetadata: Boolean = false,
    val clearCloudLyrics: Boolean = false,
    val clearArtworkDisk: Boolean = false,
    val clearSpatialCover: Boolean = false,
    val clearSingTemps: Boolean = false,
)

/** 应用升级后，派生缓存与旧版本渲染/接口结构可能不兼容；仅清可重建缓存，不动下载与设置。 */
internal fun appCacheResetPlan(lastVersionCode: Int, currentVersionCode: Int): AppCacheResetPlan? =
    if (lastVersionCode > 0 && lastVersionCode != currentVersionCode) AppCacheResetPlan(
        clearCloudMetadata = true,
        clearCloudLyrics = true,
        clearArtworkDisk = true,
        clearSpatialCover = true,
        clearSingTemps = true,
    ) else null

internal object CacheGovernor {
    private const val PREFS = "aura.cache_meta"
    private const val KEY_LAST_VERSION = "last_version_code"
    private const val SING_TEMP_MAX_AGE_MS = 24L * 60 * 60 * 1000

    fun onTrimMemory(app: AuraApplication, level: Int) {
        val pressure = memoryPressureFromTrimLevel(level) ?: return
        val plan = memoryTrimPlan(pressure)
        if (plan.clearImageMemory) {
            runCatching { SingletonImageLoader.get(app).memoryCache?.clear() }
        }
        if (plan.clearLlmMemory) {
            runCatching { LlmTranslator.clearMemoryCache() }
        }
        if (plan.trimSpatialCoverMemory) {
            runCatching { SpatialCoverManager.trimMemory() }
        }
    }

    /** 后台低频缓存治理：清残留临时文件、按预算裁剪大缓存，避免磁盘/堆无界增长。 */
    suspend fun runHousekeeping(appContext: Context) = withContext(Dispatchers.IO) {
        val app = appContext.applicationContext as? AuraApplication ?: return@withContext
        runCatching { cleanStaleTempFiles(app) }
        runCatching {
            val prefs = PlaybackPreferences(app)
            PlaybackAudioCache.trimToLimit(app, prefs.audioCacheMaxMb * 1024L * 1024L)
            // Record / spatial caches are bounded at write time; touching them here also prunes orphan dirs.
            SpatialCoverManager.pruneOrphanEntries(app)
            app.auraSing.cache.trimToLimit()
        }
    }

    /** 版本变化时清理派生缓存；返回 true 表示本次确实执行了升级清理。 */
    suspend fun resetCachesAfterUpdate(appContext: Context): Boolean = withContext(Dispatchers.IO) {
        val app = appContext.applicationContext as? AuraApplication ?: return@withContext false
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lastVersion = prefs.getInt(KEY_LAST_VERSION, 0)
        val current = BuildConfig.VERSION_CODE
        val plan = appCacheResetPlan(lastVersion, current)
        if (plan == null) {
            if (lastVersion == 0) prefs.edit().putInt(KEY_LAST_VERSION, current).apply()
            return@withContext false
        }
        runCatching { LlmTranslator.clearMemoryCache() }
        if (plan.clearCloudMetadata) {
            runCatching {
                app.cacheDir.resolve("cloud-metadata").listFiles().orEmpty().forEach { it.deleteRecursively() }
            }
        }
        if (plan.clearCloudLyrics) {
            runCatching {
                app.cacheDir.resolve("cloud-lyrics").listFiles().orEmpty().forEach { it.deleteRecursively() }
                app.cacheDir.resolve("cloud-lyrics-v2").listFiles().orEmpty().forEach { it.deleteRecursively() }
            }
        }
        if (plan.clearArtworkDisk) {
            runCatching { SingletonImageLoader.get(app).diskCache?.clear() }
            runCatching { SingletonImageLoader.get(app).memoryCache?.clear() }
        }
        if (plan.clearSpatialCover) {
            runCatching { SpatialCoverManager.clearAllCache(app) }
        }
        if (plan.clearSingTemps) runCatching { cleanStaleTempFiles(app, maxAgeMs = 0L) }
        prefs.edit().putInt(KEY_LAST_VERSION, current).apply()
        android.util.Log.i("AuraCache", "version reset $lastVersion → $current plan=$plan")
        true
    }

    private fun cleanStaleTempFiles(app: AuraApplication, maxAgeMs: Long = SING_TEMP_MAX_AGE_MS) {
        val now = System.currentTimeMillis()
        // 分离临时目录里有完整音频解码文件，过期可整批清；其余缓存目录只清半写入的临时文件。
        app.cacheDir.resolve("aura_sing_tmp").listFiles().orEmpty().forEach { file ->
            if (file.isFile && (maxAgeMs <= 0L || now - file.lastModified() > maxAgeMs)) {
                runCatching { file.delete() }
            }
        }
        listOf(
            app.cacheDir.resolve("cloud-metadata"),
            app.filesDir.resolve("spatial_cover_cache"),
        ).forEach { dir ->
            dir.listFiles().orEmpty().forEach { file ->
                if (file.isFile && (file.name.endsWith(".tmp") || file.name.endsWith(".part"))) {
                    runCatching { file.delete() }
                }
            }
        }
    }
}
