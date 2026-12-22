// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.isKugou
import btm.m.auraplayer.data.isQq
import btm.m.auraplayer.data.kugouHash
import btm.m.auraplayer.data.netease
import btm.m.auraplayer.playback.LyricTranslationSource
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import java.io.File

data class ResolvedLyrics(
    val primaryLines: List<LyricLine>,
    val llmLines: List<LyricLine>? = null,
    val networkLines: List<LyricLine>? = null,
) {
    val hasDualTranslationSources: Boolean
        get() = llmLines != null &&
            networkLines != null &&
            llmLines.any { !it.translation.isNullOrBlank() } &&
            networkLines.any { !it.translation.isNullOrBlank() }

    fun select(preferred: LyricTranslationSource): List<LyricLine> = when {
        hasDualTranslationSources && preferred == LyricTranslationSource.NETWORK -> networkLines!!
        llmLines != null -> llmLines
        networkLines != null -> networkLines
        else -> primaryLines
    }
}

/** Aura's lifecycle adapter around HyperChanger/HyperMusicCover's original providers and parser. */
class LyricsRepository(
    private val context: Context,
    private val llmConfigProvider: () -> LlmTranslationConfig = { LlmTranslationConfig() },
    private val llmApiKeyProvider: () -> String = { "" },
    private val preferEmbeddedLyricsProvider: () -> Boolean = { true },
    private val lyricLibraryProvider: () -> LyricLibraryStore? = { null },
    private val preferLyricLibraryProvider: () -> Boolean = { true },
) {
    private val cache = object : LinkedHashMap<String, ResolvedLyrics>(24, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolvedLyrics>) = size > 24
    }

    // Bumped from "cloud-lyrics" so results written by older matchers (before exact-id routing
    // and validation) are not read as if they belonged to this song for another 14 days.
    private val diskCacheDir by lazy { context.cacheDir.resolve("cloud-lyrics-v2") }
    /** 云歌词磁盘缓存删除/容量清理专用 IO 作用域，避免 UI 主线程做文件 IO。 */
    private val diskIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val matchPrefs by lazy { context.getSharedPreferences("aura_lyrics_match", Context.MODE_PRIVATE) }
    private val diskLock = Any()
    private val pendingInvalidations = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val invalidationSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val pendingClearTasks = java.util.concurrent.atomic.AtomicInteger(0)
    private data class Answer(val rank: Int, val lines: List<LyricLine>, val exact: Boolean)

    internal fun updateResolvedLyrics(songKey: String, resolved: ResolvedLyrics) {
        synchronized(cache) { cache[songKey] = resolved }
    }

    fun manualSource(songKey: String?): LyricsMatchSource {
        if (songKey.isNullOrBlank()) return LyricsMatchSource.AUTO
        return runCatching {
            LyricsMatchSource.fromPreference(matchPrefs.getString("src:$songKey", null))
        }.getOrDefault(LyricsMatchSource.AUTO)
    }

    /** 保存手动歌词来源；INVALIDATE 旧缓存后下次解析优先该来源，失败自动回退。 */
    fun setManualSource(songKey: String?, source: LyricsMatchSource) {
        if (songKey.isNullOrBlank()) return
        runCatching {
            if (source == LyricsMatchSource.AUTO) matchPrefs.edit().remove("src:$songKey").apply()
            else matchPrefs.edit().putString("src:$songKey", source.preferenceValue).apply()
        }
        invalidate(songKey)
    }

    private fun LyricsMatchSource.toOnlineSource(): OnlineLyrics.Src? = when (this) {
        LyricsMatchSource.AUTO -> null
        LyricsMatchSource.QQ -> OnlineLyrics.Src.QQ
        LyricsMatchSource.NETEASE -> OnlineLyrics.Src.NETEASE
        LyricsMatchSource.KUGOU -> OnlineLyrics.Src.KUGOU
        LyricsMatchSource.KUWO -> OnlineLyrics.Src.KUWO
        LyricsMatchSource.LRCLIB -> OnlineLyrics.Src.LRCLIB
    }

    fun invalidate(songKey: String) {
        synchronized(cache) { cache.remove(songKey) }
        val token = invalidationSeq.incrementAndGet()
        pendingInvalidations[songKey] = token
        runCatching {
            diskIoScope.launch {
                try {
                    synchronized(diskLock) {
                        // 仅当失效标记仍属于本次请求时删除旧文件；失效后新写入的文件不受影响。
                        if (pendingInvalidations[songKey] == token) {
                            runCatching { diskCacheFile(songKey).delete() }
                            pendingInvalidations.remove(songKey, token)
                        }
                    }
                } catch (_: Throwable) {
                    pendingInvalidations.remove(songKey, token)
                }
            }
        }.onFailure { pendingInvalidations.remove(songKey, token) }
    }

    fun clear() {
        synchronized(cache) { cache.clear() }
        pendingClearTasks.incrementAndGet()
        runCatching {
            diskIoScope.launch {
                try {
                    synchronized(diskLock) {
                        runCatching { diskCacheDir.listFiles().orEmpty().filter(File::isFile).forEach { it.delete() } }
                    }
                } finally {
                    pendingClearTasks.decrementAndGet()
                }
            }
        }.onFailure { pendingClearTasks.decrementAndGet() }
    }

    fun lyrics(song: Song): Flow<List<LyricLine>> = resolveLyrics(song).map { it.select(LyricTranslationSource.LLM) }

    fun resolveLyrics(song: Song): Flow<ResolvedLyrics> = flow {
        synchronized(cache) { cache[song.key] }?.let { emit(it); return@flow }
        val preferLibrary = preferLyricLibraryProvider()
        val libraryLines = if (preferLibrary) {
            withContext(Dispatchers.IO) {
                lyricLibraryProvider()?.lookup(song.title, song.artist, song.duration).orEmpty()
            }
        } else {
            emptyList()
        }
        var own = if (libraryLines.isNotEmpty()) {
            libraryLines
        } else {
            withContext(Dispatchers.IO) {
                if (song.cloud) readDiskLyrics(song) else local(song)
            }
        }
        val fromLibrary = libraryLines.isNotEmpty()
        val preferEmbedded = !song.cloud && preferEmbeddedLyricsProvider()
        val fromCloudDiskCache = !fromLibrary && song.cloud && own.isNotEmpty()
        var ownExact = fromCloudDiskCache
        var llmVersion: List<LyricLine>? = null
        var networkVersion: List<LyricLine>? = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }

        suspend fun publish(cacheMemory: Boolean = false, persistCloud: Boolean = false) {
            val primary = own
            val resolved = ResolvedLyrics(
                primaryLines = primary,
                llmLines = llmVersion,
                networkLines = networkVersion ?: primary.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } },
            )
            if (primary.isNotEmpty()) {
                if (cacheMemory) updateResolvedLyrics(song.key, resolved)
                if (persistCloud && song.cloud && !fromLibrary) {
                    withContext(Dispatchers.IO) { writeDiskLyrics(song, primary) }
                }
            }
            emit(resolved)
        }

        suspend fun tryTranslate() {
            val llmConfig = llmConfigProvider()
            val llmApiKey = llmApiKeyProvider()
            if (!llmConfig.enabled || LlmLyricLanguageSupport.isSameLanguage(llmConfig, own)) return
            val translated = LlmTranslator.translate(
                songKey = song.key,
                songTitle = song.title,
                artist = song.artist,
                albumTitle = song.album,
                lines = own,
                config = llmConfig,
                apiKey = llmApiKey,
                cacheRoot = context.cacheDir,
            ) ?: return
            llmVersion = translated
            publish(cacheMemory = true)
        }

        if (own.isNotEmpty()) publish(cacheMemory = true)
        if (fromLibrary || fromCloudDiskCache || (preferEmbedded && own.isNotEmpty())) {
            tryTranslate()
            return@flow
        }

        val query = songQuery(song)
        if (query == null) {
            if (own.isNotEmpty()) tryTranslate()
            // 云端歌词只要通过校验就落盘缓存，避免名字匹配命中的歌词每次重播都要重新走网络。
        publish(cacheMemory = own.isNotEmpty(), persistCloud = own.isNotEmpty())
            return@flow
        }

        // 手动匹配：先按用户选定来源查找；命中则不再被自动源覆盖，未命中才继续自动回退。
        val manual = manualSource(song.key)
        val manualSrc = manual.toOnlineSource()
        if (manualSrc != null) {
            val found = withContext(Dispatchers.IO) {
                runCatching { runInterruptible { OnlineLyrics.ask(manualSrc, query) } }.getOrNull()
            }
            val manualRows = found?.let { parseChecked(song, it.body, it.translation, it.roma) }.orEmpty()
            if (manualRows.isNotEmpty()) {
                own = manualRows
                ownExact = false
                networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
                publish(cacheMemory = false)
                tryTranslate()
                return@flow
            }
            Xp.log("[MCLyric] manual source ${manual.preferenceValue} missed for \"${song.title}\"; fallback to auto")
        }

        // Same race and 400ms database grace as LyricSource.race; rich ID sources do not
        // delay the catalogue fallback. The original five-provider matching stays intact.
        supervisorScope {
            val answers = Channel<Answer>(Channel.UNLIMITED)
            val jobs = mutableListOf<Job>()
            fun request(rank: Int, exact: Boolean, block: () -> List<LyricLine>) {
                jobs += launch(Dispatchers.IO) {
                    val rows = try { runInterruptible { block() } } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { emptyList() }
                    answers.trySend(Answer(rank, rows, exact))
                }
            }
            val neteaseSong = song.netease
            val pkg = when {
                neteaseSong -> "com.netease.cloudmusic"
                song.isKugou -> "com.kugou.android"
                else -> "btm.m.auraplayer"
            }
            val order = OnlineLyrics.order(pkg)
            if (neteaseSong) {
                // Catalog id first, then the community TTML keyed by the same id, and only then
                // another catalogue by name. The official lyric carries the catalogue's own
                // recording and timings; a community deck is a transcription and must not be
                // allowed to outrank it.
                request(0, true) {
                    NcmLyrics.lyricsOf(song.id.toString(), android.os.SystemClock.uptimeMillis())?.let {
                        parseChecked(song, it.body, it.translation, it.roma)
                    }.orEmpty()
                }
                listOf(
                    "https://raw.githubusercontent.com/amll-dev/amll-ttml-db/main/ncm-lyrics/${song.id}.ttml",
                    "https://cdn.jsdelivr.net/gh/amll-dev/amll-ttml-db@main/ncm-lyrics/${song.id}.ttml",
                ).forEach { url -> request(1, true) { parseChecked(song, Http.get(url, "AuraTtml").body) } }
                request(1, true) { parseChecked(song, TtmlHub.lookup(context, "ncm-lyrics", song.id.toString()).orEmpty().ifBlank { null }) }
                request(2, false) {
                    OnlineLyrics.ask(OnlineLyrics.Src.QQ, query)?.let {
                        parseChecked(song, it.body, it.translation, it.roma)
                    }.orEmpty()
                }
            } else {
                order.take(2).forEachIndexed { index, source ->
                    // A QQ/酷狗 song knows its own recording's id/hash: ask that catalogue by id
                    // first rather than letting a same-name cover win a name search.
                    val ownCatalogue = (source == OnlineLyrics.Src.QQ && song.isQq && query.qqId != null) ||
                        (source == OnlineLyrics.Src.KUGOU && song.isKugou && query.kugouHash != null)
                    request(if (ownCatalogue) 0 else index + 1, ownCatalogue) {
                        OnlineLyrics.ask(source, query)?.let {
                            parseChecked(song, it.body, it.translation, it.roma)
                        }.orEmpty()
                    }
                }
            }
            var rank = if (own.isEmpty() || !preferEmbedded) Int.MAX_VALUE else -1
            var grace: Answer? = null
            val overallDeadline = android.os.SystemClock.uptimeMillis() + 8000L
            var deadline = overallDeadline
            var pending = jobs.size
            try {
                while (pending > 0) {
                    val left = deadline - android.os.SystemClock.uptimeMillis()
                    if (left <= 0) break
                    val answer = withTimeoutOrNull(left) { answers.receive() }
                    if (answer == null) {
                        val ready = grace ?: break
                        val rows = LyricParse.splitInlineTranslations(ready.lines)
                        own = if (own.isEmpty()) rows else LyricParse.borrow(own, rows, true, true).lines
                        rank = minOf(rank, ready.rank)
                        if (own.isNotEmpty() && rank == ready.rank) ownExact = ready.exact
                        grace = null
                        networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
                        publish()
                        deadline = overallDeadline
                        continue
                    }
                    pending--
                    if (answer.lines.isEmpty()) continue
                    if (own.isEmpty() && song.cloud && answer.rank > 0 && pending > 0) {
                        if (grace == null || answer.rank < grace.rank) grace = answer
                        deadline = minOf(deadline, android.os.SystemClock.uptimeMillis() + 400L)
                        continue
                    }
                    val rows = LyricParse.splitInlineTranslations(answer.lines)
                    own = if (answer.rank < rank) {
                        val merged = LyricParse.borrow(rows, own, true, true).lines
                        rank = answer.rank
                        ownExact = answer.exact
                        merged
                    } else LyricParse.borrow(own, rows, true, true).lines
                    networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
                    publish(cacheMemory = answer.rank == 0 && answer.exact)
                }
                grace?.let { answer ->
                    val rows = LyricParse.splitInlineTranslations(answer.lines)
                    val wasEmpty = own.isEmpty()
                    own = if (wasEmpty) rows else LyricParse.borrow(own, rows, true, true).lines
                    if (wasEmpty) ownExact = answer.exact
                    networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
                    publish()
                }
                val missedPrimary = own.isEmpty()
                if (missedPrimary) {
                    // Same lower-priority sources, sequentially, only after the fast pair misses.
                    for (source in order.drop(2)) {
                        currentCoroutineContext().ensureActive()
                        val found = withContext(Dispatchers.IO) { runInterruptible { OnlineLyrics.ask(source, query) } } ?: continue
                        own = parseChecked(song, found.body, found.translation, found.roma)
                        if (own.isNotEmpty()) {
                            ownExact = false
                            networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
                            publish(cacheMemory = true)
                            break
                        }
                    }
                }
                if (own.isEmpty() && !preferLibrary) {
                    val fallbackLibrary = withContext(Dispatchers.IO) {
                        lyricLibraryProvider()?.lookup(song.title, song.artist, song.duration).orEmpty()
                    }
                    if (fallbackLibrary.isNotEmpty()) {
                        own = fallbackLibrary
                        ownExact = false
                        networkVersion = own.takeIf { lines -> lines.any { !it.translation.isNullOrBlank() } }
                        publish(cacheMemory = true)
                    }
                }
                if (own.isNotEmpty()) {
                    if (!missedPrimary) {
                        for (source in order.drop(2)) {
                            val translations = own.none { !it.translation.isNullOrBlank() } && LyricParse.foreign(own)
                            val romas = own.none { !it.roma.isNullOrBlank() } && LyricParse.romanisable(own)
                            if (!translations && !romas) break
                            currentCoroutineContext().ensureActive()
                            val found = withContext(Dispatchers.IO) { runInterruptible { OnlineLyrics.ask(source, query) } } ?: continue
                            val other = parseChecked(song, found.body, found.translation, found.roma)
                            val loan = LyricParse.borrow(own, other, translations, romas)
                            if (loan.translations > 0 || loan.romas > 0) {
                                own = loan.lines
                                if (own.any { !it.translation.isNullOrBlank() }) {
                                    networkVersion = own
                                }
                                publish()
                            }
                        }
                    }
                    tryTranslate()
                }
            } finally { jobs.forEach { it.cancel() }; answers.close() }
        }
        publish(cacheMemory = own.isNotEmpty(), persistCloud = own.isNotEmpty() && ownExact)
    }

    /** The cleaned search query plus whatever exact recording ids the player already knows. */
    private fun songQuery(song: Song): NcmLyrics.Query? {
        val qqId = if (song.isQq) song.id.takeIf { it > 0L }?.toString() else null
        val kugou = if (song.isKugou) song.kugouHash.takeIf { it.isNotBlank() } else null
        val kugouRef = if (song.isKugou) {
            runCatching { Uri.parse(song.uri).getQueryParameter("lyricRef") }.getOrNull()?.takeIf { it.isNotBlank() }
        } else null
        return NcmLyrics.build(song.title, song.artist, song.album, song.duration, qqId, kugou, kugouRef)
    }

    /** Parse a source's body only when it still belongs to this recording. */
    private fun parseChecked(song: Song, body: String?, translation: String? = null, roma: String? = null): List<LyricLine> {
        if (body.isNullOrBlank()) return emptyList()
        if (!LyricText.titleTagMatches(body, song.title)) {
            Xp.log("[MCLyric] rejected a lyric whose [ti] header is not \"${song.title}\"")
            return emptyList()
        }
        val lines = LyricParse.parse(body, translation, roma)
        if (lines.isEmpty()) return emptyList()
        if (!fitsDuration(song, lines)) {
            Xp.log("[MCLyric] rejected a lyric timed past ${song.duration}ms for \"${song.title}\"")
            return emptyList()
        }
        return lines
    }

    private fun fitsDuration(song: Song, lines: List<LyricLine>): Boolean {
        if (song.duration <= 0L || lines.isEmpty()) return true
        val last = lines.maxOf { maxOf(it.start, it.end) }
        return last <= song.duration + DURATION_SLACK_MS
    }

    private fun diskCacheFile(songKey: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(songKey.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(diskCacheDir, "$digest.json")
    }

    private fun encodeLine(line: LyricLine): org.json.JSONObject = org.json.JSONObject().apply {
        put("t", line.text)
        line.translation?.let { put("tr", it) }
        line.roma?.let { put("r", it) }
        put("s", line.start)
        put("e", line.end)
        if (line.opposite) put("o", true)
        line.sylStart?.let { arr -> put("ss", org.json.JSONArray().apply { arr.forEach(::put) }) }
        line.sylEnd?.let { arr -> put("se", org.json.JSONArray().apply { arr.forEach(::put) }) }
        line.charEnd?.let { arr -> put("ce", org.json.JSONArray().apply { arr.forEach(::put) }) }
        put("wt", line.hasRealWordTiming())
        line.bg?.let { put("bg", encodeLine(it)) }
    }

    private fun decodeLine(obj: org.json.JSONObject): LyricLine {
        fun intArray(key: String): IntArray? {
            val arr = obj.optJSONArray(key) ?: return null
            return IntArray(arr.length()) { arr.getInt(it) }
        }
        return LyricLine(
            obj.getString("t"),
            if (obj.has("tr")) obj.optString("tr").takeIf { it.isNotEmpty() } else null,
            if (obj.has("r")) obj.optString("r").takeIf { it.isNotEmpty() } else null,
            obj.getInt("s"),
            obj.getInt("e"),
            obj.optBoolean("o", false),
            intArray("ss"),
            intArray("se"),
            intArray("ce"),
            // 旧版磁盘缓存没有 wt 字段：按旧行为视为有逐字，随 14 天缓存自然过期刷新。
            if (obj.has("wt")) obj.optBoolean("wt", true) else true,
        ).apply {
            obj.optJSONObject("bg")?.let { bg = decodeLine(it) }
        }
    }

    private fun readDiskLyrics(song: Song): List<LyricLine> = runCatching {
        if (pendingClearTasks.get() > 0 || pendingInvalidations.containsKey(song.key)) return@runCatching emptyList()
        val file = diskCacheFile(song.key)
        if (!file.isFile) return@runCatching emptyList()
        val obj = org.json.JSONObject(file.readText())
        if (obj.optInt("schema", 0) != CACHE_SCHEMA) {
            file.delete()
            return@runCatching emptyList()
        }
        val age = System.currentTimeMillis() - obj.optLong("savedAt", 0L)
        if (age < 0L || age > 14L * 24 * 60 * 60 * 1000) {
            file.delete()
            return@runCatching emptyList()
        }
        val arr = obj.getJSONArray("lines")
        val lines = List(arr.length()) { decodeLine(arr.getJSONObject(it)) }
        if (lines.isEmpty() || !fitsDuration(song, lines)) {
            file.delete()
            return@runCatching emptyList()
        }
        if (pendingClearTasks.get() > 0 || pendingInvalidations.containsKey(song.key)) return@runCatching emptyList()
        lines
    }.getOrDefault(emptyList())

    private fun writeDiskLyrics(song: Song, lines: List<LyricLine>) {
        if (lines.isEmpty() || !fitsDuration(song, lines)) return
        runCatching {
            synchronized(diskLock) {
                diskCacheDir.mkdirs()
                val target = diskCacheFile(song.key)
                val tmp = File(diskCacheDir, "${target.name}.tmp")
                val tokenAtStart = pendingInvalidations[song.key]
                val arr = org.json.JSONArray().apply { lines.forEach { put(encodeLine(it)) } }
                tmp.writeText(
                    org.json.JSONObject()
                        .put("schema", CACHE_SCHEMA)
                        .put("savedAt", System.currentTimeMillis())
                        .put("duration", song.duration)
                        .put("lines", arr)
                        .toString(),
                )
                // 编码期间若该歌曲已被再次失效，丢弃这次写入，避免旧歌词重新落盘。
                if (pendingInvalidations[song.key].let { it != null && it != tokenAtStart }) {
                    tmp.delete()
                    return@synchronized
                }
                java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                if (tokenAtStart != null) pendingInvalidations.remove(song.key, tokenAtStart)
                val files = diskCacheDir.listFiles { f -> f.extension == "json" }.orEmpty().sortedBy { it.lastModified() }
                var totalBytes = files.sumOf { it.length() }
                val maxBytes = 8L * 1024 * 1024
                for (old in files) {
                    if (totalBytes <= maxBytes) break
                    val len = old.length()
                    if (old.delete()) totalBytes -= len
                }
            }
        }
    }

    internal fun matchLocalLyrics(song: Song, matches: (String) -> Boolean): String? {
        if (song.cloud) return null
        fun snippet(lines: List<LyricLine>): String? = lines.firstNotNullOfOrNull { line ->
            listOfNotNull(line.text, line.translation, line.roma, line.bg?.text).firstOrNull(matches)
        }

        return snippet(embeddedLocalLyrics(song, copyWhenMissingLyrics = false))
            ?: snippet(sidecarLyrics(song))
            ?: snippet(lyricLibraryProvider()?.lookup(song.title, song.artist, song.duration).orEmpty())
    }

    private fun local(song: Song): List<LyricLine> {
        if (song.cloud) return emptyList()
        return embeddedLocalLyrics(song).ifEmpty { sidecarLyrics(song) }
    }

    private fun parseLocal(song: Song, raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        if (!LyricText.titleTagMatches(raw, song.title)) {
            Xp.log("[MCLyric] rejected a local lyric whose [ti] header is not \"${song.title}\"")
            return emptyList()
        }
        val parsed = LyricParse.splitInlineTranslations(LyricParse.parse(raw))
        if (parsed.isEmpty() || !fitsDuration(song, parsed)) return emptyList()
        return parsed
    }

    private fun embeddedLocalLyrics(song: Song, copyWhenMissingLyrics: Boolean = true): List<LyricLine> {
        val embedded = runCatching {
            btm.m.auraplayer.tags.LocalAudioTags.embeddedLyrics(context, song, copyWhenMissingLyrics)
        }.getOrDefault("")
        return parseLocal(song, embedded)
    }

    private fun sidecarLyrics(song: Song): List<LyricLine> {
        return runCatching {
            val uri = Uri.parse(song.uri)
            val path = if (uri.scheme == "file") uri.path else context.contentResolver
                .query(uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            if (path.isNullOrBlank()) return@runCatching emptyList()
            for (extension in listOf("ttml", "yrc", "lrc")) {
                val file = File(path.substringBeforeLast('.') + ".$extension")
                if (file.isFile && file.canRead() && file.length() <= 1024 * 1024) {
                    val parsed = parseLocal(song, LyricText.read(file))
                    if (parsed.isNotEmpty()) return@runCatching parsed
                }
            }
            emptyList()
        }.getOrDefault(emptyList())
    }

    private companion object {
        const val CACHE_SCHEMA = 2
        /** A lyric may outlast its recording's metadata slightly (fade-out / trailing marker). */
        const val DURATION_SLACK_MS = 45_000L
    }
}
