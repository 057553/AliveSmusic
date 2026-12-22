package btm.m.auraplayer.data

import android.content.Context
import android.util.Log
import com.md3music.premium.KugouApiService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Provider id stored on [Song.provider] / [CloudPlaylist.provider]. */
const val PROVIDER_KUGOU = "kugou"

private fun String.stripAudioSuffix(): String =
    replace(Regex("""\.(mp3|flac|m4a|wav|ogg|ape|wma|aac|opus)$""", RegexOption.IGNORE_CASE), "").trim()

/** 酷狗歌手 id 可能是数字串或非数字串：能转数字就用数字，否则用稳定正哈希占位（真实 id 始终保存在 SongArtist.remoteId）。 */
internal fun kugouArtistNumericId(raw: String): Long =
    raw.toLongOrNull()?.takeIf { it > 0L }
        ?: raw.takeIf { it.isNotBlank() }?.let { (it.hashCode().toLong() and 0x7fffffffL).takeIf { n -> n > 0L } ?: 1L }
        ?: 0L

val Song.isKugou: Boolean get() = cloud && provider == PROVIDER_KUGOU

/** 酷狗「我喜欢」的固定位 listid：`/user/playlist` 没回 listid 时的兜底（对齐 md3Music）。 */
const val KUGOU_LIKED_FALLBACK_LIST_ID = "2"

/** 酷狗歌曲主键 hash（aura://kugou/<hash>?...）。 */
val Song.kugouHash: String
    get() = uri.substringAfter("aura://kugou/", "").substringBefore('?')

/** 酷狗 /song/url 需要的 album_audio_id（即 MixSongID）。 */
val Song.kugouAlbumAudioId: String
    get() = runCatching { android.net.Uri.parse(uri).getQueryParameter("albumAudioId") }.getOrNull().orEmpty()

/**
 * /song/url 的解析结果。`trial` = true 表示上游只给了试听片段
 * （fail_process 含 buy，或 fileSize 不足 200 KB），这种地址不能当整曲缓存。
 */
data class KugouStream(val url: String, val trial: Boolean, val level: String)

/** 酷狗的一首歌。hash 是主键，albumAudioId 是 /song/url 的音源域 ID。 */
data class KugouSong(
    val hash: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: String,
    val artistId: String,
    val durationMs: Long,
    val artwork: String,
    val albumAudioId: String,
    val vip: Boolean,
    val lyricRef: String,
    /** 歌单记录 id：取消喜欢必须传它，hash 在上游会被静默忽略。 */
    val fileId: Long = 0L,
    /** 标题来自 album_info 的 title/name，或恰好等于专辑名——大概率是专辑名而非歌名，需要回填。 */
    val titleSuspect: Boolean = false,
    /** 完整歌手列表（含每位歌手的酷狗 singerid，存于 remoteId）；对唱/合唱时可逐个跳歌手页。 */
    val artists: List<SongArtist> = emptyList(),
) {
    /** 标题是否可信：非空、不是占位值，且解析时没被标为专辑名。 */
    private val titleTrusted: Boolean get() = !titleSuspect && title.isNotBlank() && title != "未知歌曲"

    /** 用 /audio 批量详情补齐歌单行里缺失的时长、音源 ID、封面与歌词引用。 */
    fun mergeFrom(other: KugouSong): KugouSong {
        // parseSong 会把空标题填成「未知歌曲」，这里必须把它当空值，否则详情里的真标题永远补不上来。
        // 自己可信就保留；否则用对方可信的值；两边都不可信时保留原值，绝不置空（上次清空导致满屏「未知歌曲」）。
        val mergedTitle = when {
            titleTrusted -> title
            other.titleTrusted -> other.title
            title.isNotBlank() -> title
            else -> other.title
        }
        return copy(
            title = mergedTitle,
            // 两边文本一致说明上游本来就这么给（同名主打歌的情况），停止怀疑，避免每次列表都去补查。
            titleSuspect = if (title.trim() == other.title.trim()) false
                else if (mergedTitle == other.title) other.titleSuspect else titleSuspect,
            artist = artist.takeIf { it.isNotBlank() && it != "未知歌手" } ?: other.artist,
            album = album.ifBlank { other.album },
            albumId = albumId.ifBlank { other.albumId },
            artistId = artistId.ifBlank { other.artistId },
            durationMs = if (durationMs > 0L) durationMs else other.durationMs,
            artwork = artwork.ifBlank { other.artwork },
            albumAudioId = albumAudioId.ifBlank { other.albumAudioId },
            lyricRef = lyricRef.ifBlank { other.lyricRef },
            fileId = if (fileId > 0L) fileId else other.fileId,
            artists = artists.ifEmpty { other.artists },
        )
    }
    fun toSong(): Song = Song(
        id = stableId(hash),
        title = title,
        artist = artist,
        album = album,
        albumId = albumId.toLongOrNull() ?: 0L,
        // 与 SongArtist.id 保持同一套数值映射：非数字 singerid 用稳定正哈希占位，避免跳转歌手页时 id 对不上。
        artistId = if (artistId.isBlank()) 0L else kugouArtistNumericId(artistId),
        duration = durationMs,
        uri = buildString {
            append("aura://kugou/").append(hash)
            append("?albumAudioId=").append(URLEncoder.encode(albumAudioId, "UTF-8"))
            if (lyricRef.isNotEmpty()) append("&lyricRef=").append(URLEncoder.encode(lyricRef, "UTF-8"))
        },
        artwork = artwork,
        cloud = true,
        provider = PROVIDER_KUGOU,
        vip = vip,
        albumRemoteId = albumId,
        artists = artists.ifEmpty {
            // 旧数据/简版接口只有单个歌手字段：用 artistId（酷狗 singerid）补一条可跳转的歌手信息。
            val name = artist.trim()
            if (name.isBlank() || name == "未知歌手" || artistId.isBlank()) emptyList()
            else listOf(SongArtist(kugouArtistNumericId(artistId), name, remoteId = artistId))
        },
    )

    companion object {
        /** hash 是 32 位十六进制字符串，转 Long 只用于展示/兼容旧接口，key 由 uri 决定。 */
        fun stableId(hash: String): Long =
            hash.takeIf { it.isNotBlank() }?.hashCode()?.toLong() ?: 0L
    }
}

data class KugouQrSession(val key: String, val url: String, val imageBase64: String = "")
data class KugouThirdPartySession(
    val provider: String,
    val imageBase64: String,
    val imageUrl: String,
    val raw: JSONObject,
)
data class KugouLoginResult(
    val ok: Boolean,
    val message: String,
    val userId: Long = 0L,
    val nickname: String = "",
    val avatar: String = "",
    val cookie: String = "",
)

/** 手机号绑定多个酷狗账号时的候选项。 */
data class KugouLoginAccount(
    val userid: String,
    val nickname: String = "",
    val avatar: String = "",
)

enum class KugouPhoneLoginStatus { SUCCESS, NEED_ACCOUNT, FAILED }

data class KugouPhoneLoginResult(
    val status: KugouPhoneLoginStatus,
    val message: String = "",
    val login: KugouLoginResult? = null,
    val accounts: List<KugouLoginAccount> = emptyList(),
)

/**
 * 酷狗概念版云端客户端。
 *
 * 真正的协议实现放在 libkugou_server.so（Rust，见 md3Music kugou_api_server）：
 * 本类只负责启动本地端口、拼 query、解析酷狗原始 JSON，并转换成 Aura 的模型。
 * 登录态以 cookie 字符串形式由 [cookieProvider] 提供，原样塞进 query 的 cookie 参数。
 */
class KugouApi(
    private val context: Context,
    private val cookieProvider: () -> String,
) {
    companion object {
        private const val TAG = "AuraKugou"
        private const val DEFAULT_TIMEOUT_SECONDS = 20L
        /** 酷狗接口的 quality 参数：128 / 320 / flac。 */
        fun qualityParam(level: String): String = when (level) {
            "standard" -> "128"
            "higher", "high", "exhigh" -> "320"
            "lossless", "hires", "jymaster", "spatial", "sky", "dolby", "vivid" -> "flac"
            else -> "128"
        }

        /** 歌名候选，按可信度从高到低；末尾几项在专辑块里也会同名出现。 */
        val songTitleKeys = listOf(
            "SongName", "songname", "song_name", "songName", "title",
            "ori_audio_name", "FileName", "filename", "audio_name", "audioName",
            "song_title", "songTitle", "songtitle", "audio_title", "title_name",
            "remark", "oriSongName", "name",
        )

        /**
         * 摊平顺序：专辑块在前，保持与撤回版一致。
         * `hash` / `album_audio_id` / `duration` / 封面这些决定能否播放的字段优先级不变，
         * 免得为了歌名改动取值来源，把播放弄坏。
         */
        val albumFirstBlocks = listOf("album_info", "albuminfo", "audio", "audio_info", "song_info", "base")

        /** 只含音频块与顶层的顺序，用来捞「肯定不是专辑信息」的歌名。 */
        val audioOnlyBlocks = listOf("audio", "audio_info", "song_info", "base")
    }

    private val service = KugouApiService()

    @Volatile
    private var port: Int = 0

    @Volatile
    private var startFailed = false

    @Volatile
    private var dfid: String = ""

    /** 云端歌单总版本号（乐观锁），/playlist/update 必填。 */
    @Volatile
    private var playlistTotalVer: Long = 0L

    private val client by lazy {
        CloudHttpClient.api.newBuilder()
            // 本地 Rust 服务只监听 127.0.0.1：绝不能走系统代理/VPN（否则环回会被代理黑洞，取源卡到超时），
            // 并用 callTimeout 给整次调用（含服务端内部重试）封顶，避免单次请求占住取源线程几十秒。
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    /** 启动（或复用）本地服务器；返回端口，0 表示不可用。 */
    private fun ensureStarted(): Int {
        val current = port
        if (current > 0) return current
        if (startFailed) return 0
        synchronized(this) {
            if (port > 0) return port
            if (startFailed) return 0
            if (!KugouApiService.ensureLoaded()) {
                startFailed = true
                return 0
            }
            val dataDir = File(context.filesDir, "kugou-server").apply { mkdirs() }
            val started = try {
                service.nativeStartNode(0, dataDir.absolutePath)
            } catch (e: Throwable) {
                Log.e(TAG, "酷狗本地服务启动异常", e)
                0
            }
            if (started <= 0) {
                startFailed = true
                Log.e(TAG, "酷狗本地服务启动失败")
                return 0
            }
            port = started
            Log.i(TAG, "酷狗本地服务已启动，端口 $started")
            return started
        }
    }

    private fun baseUrl(): String? {
        val p = ensureStarted()
        return if (p > 0) "http://127.0.0.1:$p" else null
    }

    /** 未登录态也要带 dfid：酷狗的搜索/试听接口按设备维度限流。进程内只注册一次。 */
    private fun ensureDfid() {
        if (dfid.isNotBlank()) return
        synchronized(this) {
            if (dfid.isNotBlank()) return
            val prefs = context.getSharedPreferences("aura.cloud", android.content.Context.MODE_PRIVATE)
            val saved = prefs.getString("kugouDfid", "").orEmpty()
            if (saved.isNotBlank()) {
                dfid = saved
                return
            }
            val base = baseUrl() ?: return
            runCatching {
                val request = Request.Builder().url("$base/login/device").get().build()
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful || body.isBlank()) return@use
                    val json = JSONObject(body)
                    val data = json.optJSONObject("data") ?: json
                    val value = data.optString("dfid").ifBlank { data.optString("deviceid") }
                    if (value.isNotBlank()) {
                        dfid = value
                        prefs.edit().putString("kugouDfid", value).apply()
                    }
                }
            }
        }
    }

    private fun effectiveCookie(): String {
        val base = cookieProvider().trim()
        val device = dfid.trim()
        if (device.isEmpty() || base.contains("dfid=")) return base
        return if (base.isEmpty()) "dfid=$device" else "$base; dfid=$device"
    }

    private suspend fun get(
        path: String,
        params: Map<String, String> = emptyMap(),
        noCache: Boolean = false,
        acceptAnyStatus: Boolean = false,
    ): JSONObject? = getWithCode(path, params, noCache, acceptAnyStatus).second

    /** 同 [get]，但同时返回 HTTP 状态码（网络异常为 0），供写操作区分「本地失败」与「上游拒绝」。 */
    private suspend fun getWithCode(
        path: String,
        params: Map<String, String> = emptyMap(),
        noCache: Boolean = false,
        acceptAnyStatus: Boolean = false,
    ): Pair<Int, JSONObject?> =
        withContext(Dispatchers.IO) {
            val base = baseUrl() ?: return@withContext 0 to null
            val builder = "$base$path".toHttpUrl().newBuilder()
            params.forEach { (k, v) -> if (v.isNotEmpty()) builder.addQueryParameter(k, v) }
            // 本地服务对 GET 响应有 120s 缓存（apicache）；写操作与登录流程必须绕过，
            // 否则同一首歌重复收藏 / 刚建歌单后立刻加歌会读到旧响应（表现为「添加失败」）。
            if (noCache) builder.addQueryParameter("t", System.currentTimeMillis().toString())
            ensureDfid()
            val cookie = effectiveCookie()
            if (cookie.isNotEmpty()) builder.addQueryParameter("cookie", cookie)
            val requestBuilder = Request.Builder()
                .url(builder.build())
                .header("Accept", "application/json")
            if (noCache) {
                requestBuilder.header("x-apicache-bypass", "1").header("Cache-Control", "no-cache")
            }
            try {
                client.newCall(requestBuilder.get().build()).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if ((!response.isSuccessful && !acceptAnyStatus) || body.isBlank()) {
                        Log.w(TAG, "GET $path -> HTTP ${response.code}, body=${body.take(200)}")
                        return@use response.code to null
                    }
                    response.code to runCatching { JSONObject(body) }.getOrNull()
                }
            } catch (e: Exception) {
                Log.w(TAG, "GET $path 失败: ${e.message}")
                0 to null
            }
        }

    // ------------------------------------------------------------------
    // 搜索
    // ------------------------------------------------------------------

    suspend fun searchSongs(keyword: String, page: Int, pageSize: Int, noCache: Boolean = false): List<KugouSong> {
        val json = get(
            "/search",
            mapOf(
                "keywords" to keyword,
                "page" to page.toString(),
                "pagesize" to pageSize.toString(),
                "type" to "song",
            ),
            noCache = noCache,
        ) ?: return emptyList()
        val data = json.optJSONObject("data") ?: json
        val list = data.optJSONArray("lists")
            ?: data.optJSONArray("songs")
            ?: data.optJSONArray("info")
            ?: return emptyList()
        return (0 until list.length()).mapNotNull { index ->
            val item = list.optJSONObject(index) ?: return@mapNotNull null
            parseSong(item)
        }
    }

    suspend fun searchLyricRef(keyword: String): String? {
        val json = get("/search", mapOf("keywords" to keyword, "type" to "lyric", "pagesize" to "10"))
            ?: return null
        val data = json.optJSONObject("data") ?: json
        val list = data.optJSONArray("lists") ?: data.optJSONArray("info") ?: return null
        val first = list.optJSONObject(0) ?: return null
        val ref = first.optString("lyrics").ifBlank { first.optString("Lyrics") }
        return ref.takeIf { it.isNotBlank() }
    }

    private fun parseSong(item: JSONObject): KugouSong? {
        val merged = mergeNested(item)
        val hash = firstNonBlank(
            merged, "hash", "FileHash", "Hash128", "SQFileHash", "HQFileHash", "hash_128", "hash_flac",
        ) ?: return null
        // 完整保留每位歌手的名字 + 酷狗歌手 id：对唱/合唱歌曲要能在「更多 → 艺术家」里逐个跳到对应歌手页。
        // 以前只取名字、只留第一位歌手的 id，多歌手条目全都拿不到可跳转的歌手 id。
        val artistCredits = buildList {
            fun addSingers(arr: JSONArray?) {
                if (arr == null) return
                for (i in 0 until arr.length()) {
                    val singer = arr.optJSONObject(i) ?: continue
                    val name = firstNonBlank(
                        singer, "name", "singerName", "singername", "SingerName", "singer_name", "author_name", "authorName",
                    )?.trim().orEmpty()
                    if (name.isBlank() || name == "未知歌手") continue
                    val sid = firstNonBlank(
                        singer, "id", "singerid", "SingerID", "singerId", "SingerId", "singer_id", "author_id",
                    ).orEmpty()
                    add(SongArtist(kugouArtistNumericId(sid), name, remoteId = sid))
                }
            }
            addSingers(merged.optJSONArray("Singers"))
            addSingers(merged.optJSONArray("singerinfo"))
        }.distinctBy { it.name.lowercase() to it.remoteId }
        val artists = artistCredits.map { it.name }
        val artistIdFromList = artistCredits.firstOrNull { it.remoteId.isNotBlank() }?.remoteId.orEmpty()
        // 候选顺序一个字都不删：有些接口唯一的文字字段就在专辑块里，删掉会整列变「未知歌曲」。
        // 先在「只含音频块+顶层」的视图里找一遍：找到就说明这是真歌名；找不到才退回完整视图
        // 拿专辑块的文字，并标记为可疑，交给 /audio 详情回填。
        val audioView = mergeAudioView(item)
        val audioTitle = firstNonBlankKey(audioView, songTitleKeys)?.second
        val rawTitle = audioTitle ?: firstNonBlankKey(merged, songTitleKeys)?.second.orEmpty()
        // 歌手页/歌单页的部分接口只给 "歌手 - 歌名" 这种拼串，没有单独的歌手字段，这里回退拆串。
        val artistFromTitle = rawTitle.takeIf { it.contains(" - ") }?.substringBefore(" - ")?.trim().orEmpty()
        val artist = artists.joinToString("、").ifBlank {
            firstNonBlank(merged, "SingerName", "singername", "author_name", "authorName", "singer_name", "author", "artist_name")
                .orEmpty()
        }.ifBlank { artistFromTitle }.ifBlank { "未知歌手" }
        val title = rawTitle.removePrefix("$artist - ").removePrefix("$artistFromTitle - ")
            .stripAudioSuffix()
            .ifBlank { rawTitle.substringAfter(" - ").stripAudioSuffix() }
            .ifBlank { rawTitle.stripAudioSuffix() }
        val albumName = firstNonBlank(merged, "AlbumName", "album_name", "albumname").orEmpty()
            // 收藏的专辑/部分歌单行只把专辑名放在专辑块的 name/title 里，顶层没有 album_name。
            // 只补空、不覆盖，且只读专辑块，避免把歌名误当专辑名。
            .ifBlank {
                firstNonBlank(
                    item.optJSONObject("album_info") ?: JSONObject(),
                    "album_name", "albumname", "AlbumName", "name", "title",
                ).orEmpty()
            }
            .ifBlank {
                firstNonBlank(
                    item.optJSONObject("albuminfo") ?: JSONObject(),
                    "album_name", "albumname", "AlbumName", "name", "title",
                ).orEmpty()
            }
        // 音频视图取不到歌名（说明只有专辑块给了文字），或者拿到的和专辑名一模一样
        // ——两种情况都判定为可疑标题，交给 /audio 详情回填；回填不到就保留原值，不置空。
        val titleSuspect = rawTitle.isNotBlank() &&
            (audioTitle == null || (albumName.isNotBlank() && title.trim() == albumName.trim()))
        val seconds = firstPositiveLong(
            merged, "Duration", "duration", "time_length", "timelength", "HQDuration",
            "SuperDuration", "timelen", "timelength_128", "timelength_320", "timelength_flac",
            "duration_flac", "duration_320", "duration_128", "duration_high",
        )
        val durationMs = when {
            seconds <= 0L -> 0L
            seconds > 10_000L -> seconds
            else -> seconds * 1000L
        }
        val albumId = firstNonBlank(merged, "AlbumID", "album_id", "albumid", "ori_album_id").orEmpty()
        val artistId = firstNonBlank(
            merged, "SingerID", "singerid", "SingerId", "AuthorID", "artist_id", "author_id",
        ).orEmpty().ifBlank { artistIdFromList }
        // 歌手页 / 我喜欢的歌单行只给 album_image、trans_param.union_cover 这类字段，
        // 少一个候选就整列变占位图。
        val artwork = merged.kugouImage(
            "Image", "sizable_cover", "album_sizable_cover", "album_image", "albumImage",
            "album_img", "albumimg", "img", "pic", "cover", "cover_url", "imgurl", "ImgUrl", "image",
        ).ifBlank { merged.optJSONObject("trans_param")?.kugouImage("union_cover").orEmpty() }
        val albumAudioId = firstNonBlank(
            merged, "album_audio_id", "AlbumAudioID", "MixSongID", "mixsongid", "add_mixsongid",
        ).orEmpty()
        val lyricRef = firstNonBlank(merged, "lyrics", "Lyrics", "Lyric").orEmpty()
        val privilege = merged.opt("privilege")
        val vip = when (privilege) {
            is JSONObject -> privilege.optInt("privilege", 0) != 0 || privilege.optInt("pay_type", 0) != 0
            else -> (merged.optInt("privilege", 0) != 0) || (merged.optInt("pay_type", 0) != 0)
        }
        return KugouSong(
            hash = hash,
            title = title.ifBlank { "未知歌曲" },
            artist = artist,
            album = albumName,
            albumId = albumId,
            artistId = artistId,
            durationMs = durationMs,
            artwork = artwork,
            albumAudioId = albumAudioId,
            vip = vip,
            lyricRef = lyricRef,
            fileId = firstPositiveLong(merged, "fileid", "FileID", "file_id", "FileId"),
            titleSuspect = titleSuspect,
            artists = artistCredits,
        )
    }

    /**
     * /audio 等接口把字段藏在 album_info/audio_info/base 里，做一层非破坏性展开。
     *
     * 块顺序保持专辑块在前（与撤回版一致）：`hash` / `album_audio_id` / `duration` / 封面
     * 这些决定能不能播放的字段，取值来源不变，免得为了改歌名把播放弄坏。
     */
    private fun mergeNested(item: JSONObject): JSONObject = flattenBlocks(item, albumFirstBlocks)

    /**
     * 只展开音频块与顶层的视图。这里捞到的歌名一定不来自 `album_info`
     * （专辑块里的 `title` / `name` / `subtitle` 存的是专辑名），
     * 用来判断上游到底有没有给出真正的歌名，不参与其它字段取值。
     */
    private fun mergeAudioView(item: JSONObject): JSONObject = flattenBlocks(item, audioOnlyBlocks, topSkipsBlank = true)

    private fun flattenBlocks(item: JSONObject, order: List<String>, topSkipsBlank: Boolean = false): JSONObject {
        val out = JSONObject()
        for (key in order) {
            val nested = item.optJSONObject(key) ?: continue
            nested.keys().forEach { k ->
                if (!out.has(k)) out.put(k, nested.opt(k))
            }
        }
        item.keys().forEach { k ->
            val v = item.opt(k)
            // 音频块视图里，顶层的空值不覆盖块内已有的文字，避免把真歌名擦掉后误判。
            if (topSkipsBlank && (v == null || v == JSONObject.NULL || v == "")) return@forEach
            out.put(k, v)
        }
        return out
    }

    // ------------------------------------------------------------------
    // 播放地址
    // ------------------------------------------------------------------

    /** 返回可直接播放的 CDN 地址；失败返回 null。level 传 StreamQuality.level。 */
    suspend fun songUrl(hash: String, albumAudioId: String, level: String): KugouStream? {
        var aid = albumAudioId
        if (aid.isBlank()) {
            aid = songsDetails(listOf(hash))[hash]?.albumAudioId.orEmpty()
        }
        // 切歌失败常见于音质档位无音源或 albumAudioId 过期：依次降档、空 aid 重试。
        // 原来的第三档 "normal" 经 qualityParam 会映射成和 standard 同样的 128，纯属重复请求，去掉。
        val levels = linkedSetOf(level, "higher", "standard").toList()
        // 试听片段只在前 30 秒有效，拖动到后面会直接失效；优先继续降档寻找完整音源，
        // 全部档位都只有试听时才回退到首个试听结果，避免把 30 秒片段当整首歌播放。
        var trialFallback: KugouStream? = null
        for (tryAid in listOf(aid, "").distinct()) {
            for (lv in levels) {
                val (stream, transportFailed) = requestSongUrl(hash, tryAid, lv)
                if (transportFailed) {
                    // 网络/本地取源服务本身不通：后面的档位与 aid 组合必然同样失败，立刻收手交给上层换源。
                    Log.w(TAG, "酷狗取源请求不通，中止后续档位探测: hash=$hash")
                    return trialFallback
                }
                if (stream == null) continue
                if (!stream.trial) {
                    if (lv != level) Log.i(TAG, "酷狗降档取源: $level -> $lv, hash=$hash")
                    return stream
                }
                if (trialFallback == null) trialFallback = stream
            }
        }
        // 兜底：老 /song/url 全失败时再试新版取源接口（md3Music 上游同款路由），
        // 参数保持一致；部分版权/音源域只在新接口放行。仍失败才返回 null。
        for (tryAid in listOf(aid, "").distinct()) {
            for (lv in linkedSetOf(level, "standard")) {
                val (stream, transportFailed) = requestSongUrl(hash, tryAid, lv, path = "/song/url/new")
                if (transportFailed) return trialFallback
                if (stream == null) continue
                if (!stream.trial) {
                    Log.i(TAG, "酷狗 /song/url/new 兜底成功: hash=$hash, level=$lv")
                    return stream
                }
                if (trialFallback == null) trialFallback = stream
            }
        }
        if (trialFallback != null) {
            Log.i(TAG, "酷狗仅返回试听片段: hash=$hash, level=$level")
            return trialFallback
        }
        Log.w(TAG, "酷狗所有档位均无音源: hash=$hash, aid=$aid, level=$level")
        return null
    }

    private suspend fun requestSongUrl(
        hash: String,
        albumAudioId: String,
        level: String,
        path: String = "/song/url",
    ): Pair<KugouStream?, Boolean> {
        val (code, json) = getWithCode(
            path,
            mapOf(
                "hash" to hash,
                "album_audio_id" to albumAudioId,
                "quality" to qualityParam(level),
                "ppage_id" to "356753938,823673182,967485191",
            ),
        )
        // code == 0 表示网络层/本地取源服务异常（没有拿到任何 HTTP 响应），区别于“该档位无音源”。
        if (code == 0) return null to true
        if (json == null) return null to false
        val data = json.opt("data").let { if (it is JSONObject) it else json }
        val url = when (val raw = data.opt("url")) {
            is String -> raw
            is JSONArray -> raw.optString(0)
            else -> ""
        }.ifBlank {
            // 新接口偶尔把地址放在 backup_url 数组里
            when (val raw = data.opt("backup_url")) {
                is String -> raw
                is JSONArray -> raw.optString(0)
                else -> ""
            }
        }
        if (url.isBlank()) {
            Log.w(TAG, "$path 无可用地址: hash=$hash, fail=${data.opt("fail_process")}")
            return null to false
        }
        // fail_process 含 buy、或文件过小，说明只拿到试听片段
        val fail = data.optJSONArray("fail_process")
        val trial = (fail != null && (0 until fail.length()).any { fail.optString(it) == "buy" }) ||
            data.optLong("fileSize", data.optLong("file_size", 0L)) in 1 until 200 * 1024
        if (trial) Log.w(TAG, "酷狗返回试听片段: hash=$hash")
        return KugouStream(url, trial, level) to false
    }

    /** Media3 的 ResolvingDataSource 是同步回调，这里提供阻塞入口（调用方已在 loader 线程）。 */
    fun songUrlBlocking(hash: String, albumAudioId: String, level: String): KugouStream? =
        kotlinx.coroutines.runBlocking { songUrl(hash, albumAudioId, level) }

    /**
     * 酷狗没有「可用音质列表」接口，这里逐档探测 /song/url，返回真正能拿到地址的档位。
     * 至少包含 standard，避免音质菜单空白。
     */
    suspend fun qualityDetails(hash: String, albumAudioId: String): List<btm.m.auraplayer.playback.CloudQuality> {
        var aid = albumAudioId
        if (aid.isBlank()) aid = songsDetails(listOf(hash))[hash]?.albumAudioId.orEmpty()
        val candidates = listOf(
            btm.m.auraplayer.playback.StreamQuality.LOSSLESS to ("FLAC" to 0),
            btm.m.auraplayer.playback.StreamQuality.HIGHER to ("MP3" to 320_000),
            btm.m.auraplayer.playback.StreamQuality.STANDARD to ("MP3" to 128_000),
        )
        val available = candidates.mapNotNull { (quality, audio) ->
            val (first, firstFailed) = requestSongUrl(hash, aid, quality.level)
            if (firstFailed) return@mapNotNull null
            val stream = first ?: requestSongUrl(hash, "", quality.level).first
            if (stream == null) null else btm.m.auraplayer.playback.CloudQuality(
                quality,
                btm.m.auraplayer.playback.AudioDetails(audio.first, 0, 0, audio.second),
            )
        }
        return available.ifEmpty {
            listOf(
                btm.m.auraplayer.playback.CloudQuality(
                    btm.m.auraplayer.playback.StreamQuality.STANDARD,
                    btm.m.auraplayer.playback.AudioDetails("MP3", 0, 0, 128_000),
                ),
            )
        }
    }

    // ------------------------------------------------------------------
    // 歌词
    // ------------------------------------------------------------------

    /**
     * 取歌词文本。优先用搜索返回的 lyricRef（"id,accesskey"），没有就按歌名重新搜索一次。
     * 返回 LRC 或已解密的 KRC 文本；失败返回 null。
     */
    suspend fun lyricText(song: Song): String? {
        val ref = runCatching {
            android.net.Uri.parse(song.uri).getQueryParameter("lyricRef")
        }.getOrNull().orEmpty()
        val resolved = ref.ifBlank {
            searchLyricRef("${song.title} ${song.artist}".trim()).orEmpty()
        }
        if (resolved.isBlank()) return null
        val parts = resolved.split(",")
        val id = parts.getOrNull(0).orEmpty()
        val accessKey = parts.getOrNull(1).orEmpty()
        if (id.isBlank()) return null
        val json = get(
            "/lyric",
            mapOf(
                "id" to id,
                "accesskey" to accessKey,
                "decode" to "1",
                "fmt" to "lrc",
                "client" to "android",
            ),
        ) ?: return null
        return json.optString("decodeContent").takeIf { it.isNotBlank() }
    }

    // ------------------------------------------------------------------
    // 登录（扫码）
    // ------------------------------------------------------------------

    suspend fun qrCreate(): KugouQrSession? {
        val keyJson = get("/login/qr/key", mapOf("timestamp" to System.currentTimeMillis().toString()))
            ?: return null
        val keyData = keyJson.optJSONObject("data") ?: keyJson
        val key = keyData.optString("qrcode").ifBlank { keyData.optString("key") }
        if (key.isBlank()) return null
        val createJson = get(
            "/login/qr/create",
            mapOf(
                "key" to key,
                "qrimg" to "true",
                "timestamp" to System.currentTimeMillis().toString(),
            ),
        ) ?: return null
        val data = createJson.optJSONObject("data") ?: createJson
        val url = data.optString("url")
        val image = data.optString("base64").ifBlank { data.optString("qrcode_img") }
        if (url.isBlank()) return null
        return KugouQrSession(key, url, image)
    }

    suspend fun qrCheck(key: String): KugouLoginResult {
        val json = get("/login/qr/check", mapOf("key" to key)) ?: return KugouLoginResult(false, "网络错误")
        return parseLoginJson(json)
    }

    // ---- QQ / 微信扫码登录（会话字段由本地 Rust 服务原样回传给上游） ----

    suspend fun qqQrCreate(): KugouThirdPartySession? {
        val json = get("/login/qq/qr/create", mapOf("timestamp" to nowMs())) ?: return null
        val data = json.optJSONObject("data") ?: json
        val image = firstNonBlank(data, "qrcode", "base64", "qrcode_img", "image").orEmpty()
        val url = data.optString("qrcodeurl").ifBlank { data.optString("url") }
        if (image.isBlank() && url.isBlank()) return null
        return KugouThirdPartySession("qq", image, url, data)
    }

    suspend fun qqQrCheck(raw: JSONObject): KugouLoginResult {
        val params = HashMap<String, String>()
        raw.keys().forEach { k -> raw.optString(k).takeIf { it.isNotEmpty() }?.let { params[k] = it } }
        params["timestamp"] = nowMs()
        val json = get("/login/qq/qr/check", params) ?: return KugouLoginResult(false, "网络错误")
        return parseLoginJson(json)
    }

    suspend fun wxQrCreate(): KugouThirdPartySession? {
        val json = get("/login/wx/create", mapOf("timestamp" to nowMs())) ?: return null
        val data = json.optJSONObject("data") ?: json
        var image = firstNonBlank(data, "base64", "qrcode_img", "image").orEmpty()
        var url = data.optString("qrcodeurl")
        val qrObj = data.optJSONObject("qrcode")
        if (qrObj != null) {
            url = url.ifBlank { qrObj.optString("qrcodeurl") }
            image = image.ifBlank { qrObj.optString("base64") }
        }
        val uuid = data.optString("uuid")
        if (uuid.isBlank() || (image.isBlank() && url.isBlank())) return null
        val raw = JSONObject().apply { put("uuid", uuid) }
        return KugouThirdPartySession("wx", image, url, raw)
    }

    suspend fun wxQrCheck(uuid: String): KugouLoginResult {
        val json = get("/login/wx/check", mapOf("uuid" to uuid, "timestamp" to nowMs()))
            ?: return KugouLoginResult(false, "网络错误")
        when (json.optInt("wx_errcode", json.optInt("errcode", 0))) {
            408 -> return KugouLoginResult(false, "等待扫码")
            404 -> return KugouLoginResult(false, "已扫码，请在微信确认")
            403 -> return KugouLoginResult(false, "已拒绝授权")
            402 -> return KugouLoginResult(false, "二维码已过期")
            405 -> {
                val code = json.optString("wx_code").ifBlank { json.optString("code") }
                if (code.isBlank()) return KugouLoginResult(false, "登录状态异常")
                val exchanged = get("/login/openplat", mapOf("code" to code, "timestamp" to nowMs()))
                    ?: return KugouLoginResult(false, "登录结果交换失败")
                return parseLoginJson(exchanged)
            }
        }
        if (json.optString("token").isNotBlank()) return parseLoginJson(json)
        return KugouLoginResult(false, "等待扫码")
    }

    // ---- 手机号验证码登录（对齐 md3Music 的 /captcha/sent + /login/cellphone） ----

    /** 发送登录短信验证码。返回 (是否成功, 提示文案)。 */
    suspend fun sendLoginCaptcha(mobile: String): Pair<Boolean, String> {
        val phone = mobile.trim()
        if (phone.length != 11) return false to "请输入11位手机号"
        val json = get("/captcha/sent", mapOf("mobile" to phone), noCache = true)
            ?: return false to "发送失败，请检查网络后重试"
        if (json.optInt("status", 0) == 1) return true to "验证码已发送"
        val message = firstNonBlank(json, "error_msg", "message", "msg").orEmpty()
            .ifBlank { "发送验证码失败，请稍后重试" }
        return false to message
    }

    /**
     * 手机号 + 验证码登录。一个手机号可能绑定多个账号：此时返回 NEED_ACCOUNT 与候选项，
     * 调用方选择后携带 [userid] 再登录一次。
     */
    suspend fun loginByCellphone(mobile: String, code: String, userid: String = ""): KugouPhoneLoginResult {
        val phone = mobile.trim()
        val captcha = code.trim()
        if (phone.length != 11) return KugouPhoneLoginResult(KugouPhoneLoginStatus.FAILED, "请输入11位手机号")
        if (captcha.isBlank()) return KugouPhoneLoginResult(KugouPhoneLoginStatus.FAILED, "请输入验证码")
        val params = mutableMapOf("mobile" to phone, "code" to captcha)
        if (userid.isNotBlank()) params["userid"] = userid
        // 多账号响应会被本地服务包装成非 2xx（HTTP 502 + error_code=34175），必须读取 body。
        val json = get("/login/cellphone", params, noCache = true, acceptAnyStatus = true)
            ?: return KugouPhoneLoginResult(KugouPhoneLoginStatus.FAILED, "网络错误，请稍后重试")
        val data = json.optJSONObject("data") ?: json
        val token = data.optString("token").ifBlank { json.optString("token") }
        val uid = data.optString("userid").ifBlank { json.optString("userid") }
        if (json.optInt("status", data.optInt("status", 0)) == 1 && token.isNotBlank() && uid.isNotBlank()) {
            return KugouPhoneLoginResult(KugouPhoneLoginStatus.SUCCESS, "登录成功", parseLoginJson(json))
        }
        val accounts = parseLoginAccounts(data).ifEmpty { parseLoginAccounts(json) }
        if (accounts.isNotEmpty()) {
            return KugouPhoneLoginResult(KugouPhoneLoginStatus.NEED_ACCOUNT, "该手机号绑定了多个账号，请选择要登录的账号", accounts = accounts)
        }
        val message = firstNonBlank(json, "error_msg", "message", "msg").orEmpty()
            .ifBlank { firstNonBlank(data, "error_msg", "message", "msg").orEmpty() }
            .ifBlank { "登录失败，请检查验证码后重试" }
        return KugouPhoneLoginResult(KugouPhoneLoginStatus.FAILED, message)
    }

    private fun parseLoginAccounts(obj: JSONObject): List<KugouLoginAccount> {
        val rows = obj.optJSONArray("info_list")
            ?: obj.optJSONArray("user_list")
            ?: obj.optJSONArray("userList")
            ?: obj.optJSONArray("lists")
            ?: obj.optJSONArray("list")
            ?: return emptyList()
        val out = ArrayList<KugouLoginAccount>()
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            val id = firstNonBlank(item, "userid", "user_id", "uid", "id").orEmpty()
            if (id.isBlank()) continue
            out.add(
                KugouLoginAccount(
                    userid = id,
                    nickname = stripHtml(firstNonBlank(item, "nickname", "nick_name", "username", "name").orEmpty()),
                    avatar = item.kugouImage("pic", "avatar", "head_img", "user_pic", "imgurl"),
                )
            )
        }
        return out.distinctBy { it.userid }
    }

    private fun parseLoginJson(json: JSONObject): KugouLoginResult {
        val data = json.optJSONObject("data") ?: json
        val token = data.optString("token").ifBlank { json.optString("token") }
        val userId = data.optString("userid").ifBlank { json.optString("userid") }
        if (token.isBlank() || userId.isBlank()) {
            val status = data.optInt("status", json.optInt("status", 0))
            val message = json.optString("message").ifBlank {
                when (status) {
                    1 -> "等待扫码"
                    2 -> "已扫码，请在手机上确认"
                    5 -> "已过期"
                    else -> "等待扫码"
                }
            }
            return KugouLoginResult(false, message)
        }
        data.optString("dfid").takeIf { it.isNotBlank() }?.let { dfid = it }
        val cookieText = buildString {
            append("token=").append(token)
            append("; userid=").append(userId)
            dfid.takeIf { it.isNotBlank() }?.let { append("; dfid=").append(it) }
        }
        return KugouLoginResult(
            ok = true,
            message = "登录成功",
            userId = userId.toLongOrNull() ?: 0L,
            nickname = data.optString("nickname").ifBlank { "酷狗用户" },
            avatar = data.optString("avatar"),
            cookie = cookieText,
        )
    }

    private fun nowMs(): String = System.currentTimeMillis().toString()

    // ------------------------------------------------------------------
    // 账号
    // ------------------------------------------------------------------

    suspend fun account(): CloudAccount? {
        val json = get("/user/detail") ?: return null
        val data = json.optJSONObject("data") ?: json
        val userId = firstNonBlank(data, "userid", "user_id", "uid")?.toLongOrNull() ?: 0L
        val nickname = stripHtml(firstNonBlank(data, "nickname", "nick_name", "username", "name").orEmpty())
        val avatar = data.kugouImage("pic", "avatar", "head_img", "user_pic", "imgurl")
        if (userId <= 0L && nickname.isBlank()) return null
        return CloudAccount(userId, nickname.ifBlank { "酷狗用户" }, avatar)
    }

    /**
     * 会员状态。上游真实结构是 `data.is_vip` 总开关 + `data.busi_vip[]` 各业务线
     * （每项带 `is_vip` / `vip_end_time` / `product_type`，`product_type == "svip"` 即概念版），
     * 之前按 `vip_info/vip_name` 找字段永远找不到，所以「会员状态」一直显示未开通。
     */
    suspend fun vipInfo(): CloudVipInfo {
        val json = get("/user/vip/detail") ?: return CloudVipInfo()
        val data = json.optJSONObject("data") ?: json
        var active = data.optInt("is_vip", 0) == 1
        var label = ""
        var tier = ""
        var expire = ""
        var latest: java.time.LocalDateTime? = null
        val busi = data.optJSONArray("busi_vip")
        if (busi != null) {
            for (i in 0 until busi.length()) {
                val item = busi.optJSONObject(i) ?: continue
                if (item.optInt("is_vip", 0) != 1) continue
                active = true
                val productType = item.optString("product_type")
                    .ifBlank { item.optString("productType") }
                val endTime = item.optString("vip_end_time")
                    .ifBlank { item.optString("end_time") }.ifBlank { item.optString("vip_end_time_str") }
                val parsed = parseKugouTime(endTime)
                if (productType == "svip") {
                    label = "概念版VIP"
                    tier = productType
                }
                if (parsed != null && (latest == null || parsed.isAfter(latest))) {
                    latest = parsed
                    expire = parsed.toLocalDate().toString()
                }
            }
        }
        if (!active) return CloudVipInfo()
        return CloudVipInfo(
            label = label.ifBlank { stripHtml(firstNonBlank(data, "vip_name", "vip_label").orEmpty()).ifBlank { "VIP" } },
            level = firstPositiveLong(data, "vip_level", "level").toInt(),
            tier = tier,
            active = true,
            expire = expire,
        )
    }

    /** `vip_end_time` 常见是 `2027-03-01 12:00:00`，也见过纯日期或带时区的写法。 */
    private fun parseKugouTime(raw: String): java.time.LocalDateTime? {
        val text = raw.trim().replace('T', ' ').take(19)
        return runCatching { java.time.LocalDateTime.parse(text.replace(' ', 'T')) }.getOrNull()
            ?: runCatching { java.time.LocalDate.parse(raw.trim()).atStartOfDay() }.getOrNull()
    }

    // ------------------------------------------------------------------
    // 歌单
    // ------------------------------------------------------------------

    /** 登录用户的歌单：type=0 自建、type=1 收藏；收藏的专辑以 source=2 混在列表里。 */
    suspend fun userPlaylists(page: Int = 1, pageSize: Int = 30, noCache: Boolean = false): List<KugouPlaylist> {
        val json = get("/user/playlist", mapOf("page" to "$page", "pagesize" to "$pageSize"), noCache = noCache) ?: return emptyList()
        val data = json.optJSONObject("data")
        val ver = data?.optLong("total_ver", 0L)?.takeIf { it > 0L }
            ?: json.optLong("total_ver", 0L)
        if (ver > 0L) playlistTotalVer = ver
        return json.rows("info", "list", "lists").toPlaylists()
    }

    suspend fun playlistInfo(globalCollectionId: String): KugouPlaylist? {
        if (globalCollectionId.isBlank()) return null
        val json = get("/playlist/detail", mapOf("ids" to globalCollectionId)) ?: return null
        return json.rows("info", "list").toPlaylists().firstOrNull()
    }

    suspend fun playlistSongs(globalCollectionId: String, page: Int, pageSize: Int): CloudPage<KugouSong> {
        if (globalCollectionId.isBlank()) return emptyPage(page, pageSize)
        val json = get(
            "/playlist/track/all",
            mapOf(
                "global_collection_id" to globalCollectionId,
                "page" to "$page",
                "pagesize" to "$pageSize",
            ),
        ) ?: return emptyPage(page, pageSize)
        val page = json.songPage(page, pageSize)
        return page.copy(items = fillMissingTitles(enrichTracks(page.items)))
    }

    /** 「我喜欢」歌单（specialType 5 的来源）。优先 is_def == 2 的默认歌单，其次按系统名匹配。 */
    suspend fun likedPlaylist(): KugouPlaylist? = runCatching {
        val all = userPlaylists(1, 60)
        all.firstOrNull { it.isDef == 2 } ?: all.firstOrNull { it.isLiked }
    }.getOrNull()

    /**
     * 业务成功判定，对齐 md3Music 的 `isBizOk`：本地服务返回的封套字段是 `error_code` + `status`
     * （不是酷狗开放接口的 `errcode`），两者缺失时也算成功。此前按 `errcode` 判定会误判失败，
     * 导致点星标后乐观更新被回滚，看起来「点了没反应」。
     */
    private fun isBizOk(json: JSONObject): Boolean {
        val errorCode = json.opt("error_code")
        if (errorCode != null && json.optInt("error_code", 0) != 0) return false
        val errcode = json.opt("errcode")
        if (errcode != null && json.optInt("errcode", 0) != 0) return false
        val status = json.opt("status")
        // 多数接口成功是 status=1；部分 cloudlist 接口回 200（HTTP 式成功码）。
        if (status != null && json.optInt("status", 1) !in setOf(1, 200)) return false
        return true
    }

    /** 最近一次 [addLikedTrack] 失败的上游信息（error_code + msg），成功时清空；供弹层显示。 */
    @Volatile var lastAddError: String = ""; private set

    /** `title|hash|album_id|album_audio_id`，逗号分隔多首（对齐 md3 的 buildTrackAddData）。 */
    private fun trackAddData(songs: List<Song>): String = songs.joinToString(",") { song ->
        listOf(
            song.title.replace('|', ' ').replace(',', ' '),
            song.kugouHash,
            song.albumRemoteId.ifBlank { song.albumId.takeIf { it > 0L }?.toString().orEmpty() }.ifBlank { "0" },
            song.kugouAlbumAudioId.ifBlank { "0" },
        ).joinToString("|")
    }

    /** 收藏到指定歌单：data 是 `歌名|hash|专辑id|album_audio_id` 的裸串。 */
    suspend fun addLikedTrack(listId: String, song: Song): Boolean {
        lastAddError = ""
        if (listId.isBlank()) { lastAddError = "歌单 id 为空"; return false }
        val hash = song.kugouHash
        if (hash.isBlank()) { lastAddError = "歌曲 hash 为空"; return false }
        val data = trackAddData(listOf(song))
        var lastMessage = ""
        // 本地服务有 GET 缓存，且上游偶发限流 / 短暂超时；写操作绕过缓存并重试一次。
        // acceptAnyStatus：本地服务把上游业务失败包成 HTTP 502 + JSON（带 error_code/msg），
        // 必须把 body 读出来才能判定与提示，不能直接当网络失败丢掉。
        repeat(2) { attempt ->
            val (http, json) = getWithCode("/playlist/tracks/add", mapOf("listid" to listId, "data" to data),
                noCache = true, acceptAnyStatus = true)
            val httpOk = http in 200..299
            if (json != null) {
                if (httpOk && isBizOk(json)) return true
                val message = firstNonBlank(json, "error_msg", "msg", "message", "info", "error").orEmpty()
                val code = json.optInt("error_code", json.optInt("errcode", 0))
                // 歌曲已经在歌单里时上游会返回非 1 的状态；目标已达成，按成功处理。
                if (message.contains("已在") || message.contains("已存在") || message.contains("已经")) return true
                Log.w(TAG, "playlist/tracks/add listid=$listId 失败 HTTP=$http status=${json.opt("status")} code=$code msg=$message body=${json.toString().take(300)}")
                lastMessage = when {
                    code != 0 -> "[$code] $message".trim()
                    message.isNotBlank() -> message
                    else -> "HTTP $http"
                }
                if (code != 0 && code !in setOf(3, 500, 503)) { lastAddError = lastMessage; return false }
            } else {
                Log.w(TAG, "playlist/tracks/add listid=$listId 未拿到响应 HTTP=$http")
                lastMessage = if (http == 0) "本地服务无响应" else "HTTP $http"
            }
            if (attempt == 0) kotlinx.coroutines.delay(350)
        }
        lastAddError = lastMessage
        return false
    }

    /** 取消收藏：上游按歌单记录 fileid 匹配，先反查 hash 对应的记录 id，找不到才退回 hash。 */
    suspend fun removeLikedTrack(listId: String, hash: String, recordFileId: Long = 0L): Boolean {
        if (listId.isBlank() || hash.isBlank()) return false
        val recordId = recordFileId.takeIf { it > 0L } ?: resolveLikedFileId(listId, hash)
        val key = recordId?.toString() ?: hash
        val json = get("/playlist/tracks/del", mapOf("listid" to listId, "fileids" to key), noCache = true) ?: return false
        return isBizOk(json)
    }

    /** 在「我喜欢」里按 hash 反查记录 fileid；最多翻 10 页（200/页）。 */
    private suspend fun resolveLikedFileId(listId: String, hash: String): Long? {
        for (page in 1..10) {
            val loaded = ownPlaylistSongs(listId, page, 200)
            if (loaded.items.isEmpty()) break
            loaded.items.firstOrNull { it.hash == hash }?.fileId?.takeIf { it > 0L }?.let { return it }
            if (!loaded.hasMore) break
        }
        return null
    }

    // ------------------------------------------------------------------
    // 歌单管理 / 导入 / 搜索建议
    // ------------------------------------------------------------------

    suspend fun createPlaylist(name: String): String? {
        if (name.isBlank()) return null
        val cookieUserId = effectiveCookie().split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("userid=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }
            ?: "0"
        val json = get(
            "/playlist/add",
            mapOf(
                "name" to name.trim(),
                "type" to "0",
                "source" to "1",
                "is_pri" to "0",
                "list_create_userid" to cookieUserId,
                "list_create_listid" to "0",
            ),
            noCache = true,
        ) ?: return null
        val data = json.optJSONObject("data") ?: json
        val listId = firstNonBlank(data, "listid", "list_id", "specialid", "global_collection_id")
            ?: firstNonBlank(json, "listid", "list_id")
        // Local service envelope is `error_code` + `status`; the old checks
        // treated a response containing only `error_code:0` as a failure.
        return listId ?: if (isBizOk(json)) "" else null
    }

    suspend fun renamePlaylist(listId: String, name: String): Boolean {
        if (listId.isBlank() || name.isBlank()) return false
        val json = get(
            "/playlist/update",
            mapOf(
                "listid" to listId,
                "name" to name.trim(),
                "type" to "0",
                "total_ver" to playlistTotalVer.toString(),
            ),
            noCache = true,
        ) ?: return false
        return isBizOk(json)
    }

    /**
     * 收藏别人的歌单：`type=1` + `list_create_*`。
     * `global_collection_id` 形如 `xxx_userid_listid`，第 3/4 段才是原作者与被收藏的 listid。
     */
    suspend fun collectPlaylist(name: String, globalCollectionId: String): String? {
        if (name.isBlank() || globalCollectionId.isBlank()) return null
        val parts = globalCollectionId.split('_')
        if (parts.size < 4) return null
        val json = get(
            "/playlist/add",
            mapOf(
                "name" to name.trim(),
                "type" to "1",
                "source" to "0",
                "is_pri" to "0",
                "list_create_userid" to parts[2],
                "list_create_listid" to parts[3],
                "list_create_gid" to globalCollectionId,
            ),
            noCache = true,
        ) ?: return null
        if (!isBizOk(json)) return null
        val data = json.optJSONObject("data") ?: json
        return firstNonBlank(data, "listid", "list_id", "global_collection_id") ?: ""
    }

    /** 删除歌单。删除端点的 type 语义与 update 相反：1 = 自建、0 = 取消收藏。 */
    suspend fun deletePlaylist(listId: String, collected: Boolean = false): Boolean {
        if (listId.isBlank()) return false
        val json = get(
            "/playlist/del",
            mapOf("listid" to listId, "type" to if (collected) "0" else "1"),
            noCache = true,
        ) ?: return false
        return isBizOk(json)
    }

    /** 链接导入：operation=add_task，task_type=0 为第三方歌单链接。 */
    suspend fun importPlaylistTask(url: String): JSONObject? {
        if (url.isBlank()) return null
        // Share sheets often paste "分享歌单… https://…" as one block; send only the URL.
        val link = Regex("""https?://[^\s]+""").find(url)?.value
            ?.trimEnd(')', ']', '}', '，', '。', ',', '.')
            ?: url.trim()
        return get(
            "/import/playlist",
            mapOf(
                "operation" to "add_task",
                "task_type" to "0",
                "source" to "3",
                "url" to link,
                "timestamp" to System.currentTimeMillis().toString(),
            ),
        )
    }

    suspend fun importPlaylist(url: String): String? {
        val json = importPlaylistTask(url) ?: return null
        val data = json.opt("data")
        val taskId = when (data) {
            is JSONObject -> firstNonBlank(data, "task_id", "taskid", "id")
            is JSONArray -> (0 until data.length()).firstNotNullOfOrNull { index ->
                data.optJSONObject(index)?.let { firstNonBlank(it, "task_id", "taskid", "id") }
            }
            else -> null
        } ?: firstNonBlank(json, "task_id", "taskid", "id")
        return taskId ?: ""
    }

    /** `ids` must be a comma/JSON list; the old `task_id` parameter is ignored upstream. */
    suspend fun importTaskStatus(taskId: String): Int =
        importTaskEntry(taskId)?.let { entry ->
            entry.optInt("status", entry.optInt("task_status", -1))
        } ?: -1

    /** Returns the task entry; status 3 = success, >=10 = failure, other = processing. */
    suspend fun importTaskEntry(taskId: String): JSONObject? {
        if (taskId.isBlank()) return null
        val json = get(
            "/import/playlist",
            mapOf(
                "operation" to "query_task_status",
                "ids" to taskId,
                "timestamp" to System.currentTimeMillis().toString(),
            ),
        ) ?: return null
        val data = json.opt("data")
        val entry = when (data) {
            is JSONArray -> (0 until data.length()).mapNotNull { data.optJSONObject(it) }
                .firstOrNull { it.optString("id").ifBlank { it.optString("task_id") } == taskId }
                ?: data.optJSONObject(0)
            is JSONObject -> data
            else -> json
        } ?: return null
        if (entry.optString("id").isBlank() && entry.optString("task_id").isBlank()) {
            entry.put("id", taskId)
        }
        return entry
    }

    /** After a successful task, the new playlist id is `listid` (not the task id). */
    suspend fun importTaskListId(taskId: String): String? =
        importTaskEntry(taskId)?.let { entry ->
            firstNonBlank(entry, "listid", "list_id")?.takeIf { it != "0" }
        }

    /** 搜索联想词。 */
    suspend fun searchSuggest(keyword: String): List<String> {
        if (keyword.isBlank()) return emptyList()
        val json = get("/search/suggest", mapOf("keywords" to keyword)) ?: return emptyList()
        val data = json.optJSONObject("data") ?: json
        val rows = data.optJSONArray("MusicTip")
            ?: data.optJSONArray("musictip")
            ?: data.optJSONArray("list")
            ?: data.optJSONArray("suggest")
            ?: return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val item = rows.optJSONObject(index) ?: return@mapNotNull null
            firstNonBlank(item, "keyword", "Keyword", "name", "songname", "hint")
        }.distinct().take(8)
    }

    // ------------------------------------------------------------------
    // 每日签到（畅听 VIP + 概念版升级）
    // ------------------------------------------------------------------

    suspend fun claimDayVip(receiveDay: String): JSONObject? =
        get("/youth/day/vip", mapOf("receive_day" to receiveDay))

    suspend fun upgradeDayVip(): JSONObject? = get("/youth/day/vip/upgrade")

    /** 当月签到记录：返回已签到的「日」列表（只认 svip 概念版记录）。 */
    suspend fun signedDaysOfMonth(): Set<Int> {
        val json = get("/youth/month/vip/record") ?: return emptySet()
        val data = json.optJSONObject("data") ?: json
        val rows = data.optJSONArray("list") ?: data.optJSONArray("record_list")
            ?: json.optJSONArray("list") ?: return emptySet()
        val today = java.time.LocalDate.now()
        val result = mutableSetOf<Int>()
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            val vipType = item.optString("vip_type")
            if (vipType.isNotBlank() && vipType != "svip") continue
            val raw = firstNonBlank(item, "day", "receive_day", "date", "receive_time").orEmpty()
            val date = runCatching { java.time.LocalDate.parse(raw.take(10)) }.getOrNull() ?: continue
            if (date.year == today.year && date.month == today.month) result += date.dayOfMonth
        }
        return result
    }

    /** 自己的歌单只能走 listid 接口（需要登录态）。 */
    /** 批量歌曲详情：/audio 支持 hash 逗号拼接，一次补齐歌单行缺失的元数据。 */
    suspend fun songsDetails(hashes: List<String>): Map<String, KugouSong> {
        val ids = hashes.distinct().filter { it.isNotBlank() }.take(50)
        if (ids.isEmpty()) return emptyMap()
        val out = HashMap<String, KugouSong>()
        // 上游把详情放在 data[] / data.info[] / data{hash:{...}} 三种形状都出现过，
        // 之前只认前两种，拿不到就整列标题、封面、时长全空。
        for (chunk in ids.chunked(20)) {
            val json = get("/audio", mapOf("hash" to chunk.joinToString(","))) ?: continue
            val rows = ArrayList<JSONObject>()
            collectSongRows(json, rows)
            for (row in rows) {
                val song = parseSong(row) ?: continue
                val prev = out[song.hash]
                out[song.hash] = if (prev == null) song else prev.mergeFrom(song)
            }
        }
        return out
    }

    /** 递归找出所有带 hash 的节点，兼容任意封套层数。 */
    private fun collectSongRows(node: Any?, out: MutableList<JSONObject>, depth: Int = 0) {
        if (depth > 8) return
        when (node) {
            is JSONObject -> {
                val hash = firstNonBlank(node, "hash", "FileHash", "Hash128", "SQFileHash", "HQFileHash", "hash_128", "hash_flac")
                if (!hash.isNullOrBlank() && hash.length >= 8) out.add(node)
                else node.keys().forEach { key -> collectSongRows(node.opt(key), out, depth + 1) }
            }
            is JSONArray -> for (i in 0 until node.length()) collectSongRows(node.opt(i), out, depth + 1)
            else -> Unit
        }
    }

    /**
     * 「我喜欢的歌」这类 listid 接口只回 hash + fileid，标题在任何详情接口里都拿不到时，
     * 用 album_id 反查专辑曲目按 hash 回填——专辑接口的标题字段是完整的。
     */
    private suspend fun fillMissingTitles(items: List<KugouSong>): List<KugouSong> {
        val missing = items.filter { it.titleSuspect || it.title.isBlank() || it.title == "未知歌曲" }
        if (missing.isEmpty()) return items
        val albumIds = missing.mapNotNull { it.albumId.takeIf { id -> id.isNotBlank() && id != "0" } }
            .distinct().take(6)
        if (albumIds.isEmpty()) return items
        val byHash = HashMap<String, KugouSong>()
        for (id in albumIds) {
            runCatching { albumSongs(id, 1, 200).items }.getOrDefault(emptyList())
                .forEach { byHash[it.hash] = it }
        }
        if (byHash.isEmpty()) return items
        return items.map { row -> byHash[row.hash]?.let { row.mergeFrom(it) } ?: row }
    }

    private suspend fun enrichTracks(items: List<KugouSong>): List<KugouSong> {
        val need = items.filter {
            it.durationMs <= 0L || it.albumAudioId.isBlank() || it.artwork.isBlank() ||
                it.lyricRef.isBlank() || it.title.isBlank() || it.title == "未知歌曲" ||
                it.artist == "未知歌手" || it.titleSuspect
        }
        if (need.isEmpty()) return items
        val details = songsDetails(need.map { it.hash })
        if (details.isEmpty()) return items
        return items.map { row -> details[row.hash]?.let { row.mergeFrom(it) } ?: row }
    }

    suspend fun ownPlaylistSongs(listId: String, page: Int, pageSize: Int): CloudPage<KugouSong> {
        if (listId.isBlank()) return emptyPage(page, pageSize)
        val json = get(
            "/playlist/track/all/new",
            mapOf("listid" to listId, "page" to "$page", "pagesize" to "$pageSize"),
        ) ?: return emptyPage(page, pageSize)
        val page = json.songPage(page, pageSize)
        return page.copy(items = fillMissingTitles(enrichTracks(page.items)))
    }

    suspend fun recommendedPlaylists(page: Int = 1, pageSize: Int = 30): List<KugouPlaylist> {
        val json = get("/top/playlist", mapOf("page" to "$page", "pagesize" to "$pageSize")) ?: return emptyList()
        return json.rows("special_list", "plist", "list", "info").toPlaylists()
    }

    // ------------------------------------------------------------------
    // 每日推荐 / 新歌
    // ------------------------------------------------------------------

    suspend fun dailySongs(noCache: Boolean = false): List<KugouSong> {
        val json = get("/everyday/recommend", noCache = noCache)
            ?: get("/recommend/songs", mapOf("platform" to "android"), noCache = noCache)
            ?: return emptyList()
        return json.rows("song_list", "songs", "list", "info").toSongs()
    }

    /** 心动：优先走个性化推荐接口，兜底每日推荐。 */
    suspend fun guessSongs(noCache: Boolean = false): List<KugouSong> {
        val json = get("/guess/recommend", noCache = noCache)
            ?: get("/recommend/songs", mapOf("platform" to "android"), noCache = noCache)
            ?: get("/everyday/recommend", noCache = noCache)
            ?: return emptyList()
        return json.rows("song_list", "songs", "list", "info").toSongs()
    }

    suspend fun newSongs(page: Int, pageSize: Int, noCache: Boolean = false): CloudPage<KugouSong> {
        val json = get(
            "/top/song",
            mapOf("type" to "21608", "page" to "$page", "pagesize" to "$pageSize"),
            noCache = noCache,
        ) ?: return emptyPage(page, pageSize)
        return json.songPage(page, pageSize)
    }

    // ------------------------------------------------------------------
    // 排行榜
    // ------------------------------------------------------------------

    suspend fun charts(noCache: Boolean = false): List<KugouChart> {
        val json = get("/rank/list", mapOf("withsong" to "1"), noCache = noCache) ?: return emptyList()
        val rows = json.rows("info", "list", "ranks") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val item = rows.optJSONObject(index) ?: return@mapNotNull null
            parseChart(item)
        }.distinctBy { it.id }
    }

    suspend fun chartSongs(rankId: String, page: Int, pageSize: Int, noCache: Boolean = false): CloudPage<KugouSong> {
        if (rankId.isBlank()) return emptyPage(page, pageSize)
        val json = get(
            "/rank/audio",
            mapOf("rankid" to rankId, "page" to "$page", "pagesize" to "$pageSize"),
            noCache = noCache,
        ) ?: return emptyPage(page, pageSize)
        return json.songPage(page, pageSize)
    }

    // ------------------------------------------------------------------
    // 专辑
    // ------------------------------------------------------------------

    suspend fun albumDetail(albumId: String): KugouAlbum? {
        if (albumId.isBlank()) return null
        val json = get("/album/detail", mapOf("album_id" to albumId, "id" to albumId)) ?: return null
        val rows = json.rows("info", "list", "albums") ?: return null
        return (0 until rows.length()).firstNotNullOfOrNull { index ->
            rows.optJSONObject(index)?.let(::parseAlbum)
        }
    }

    suspend fun albumSongs(albumId: String, page: Int, pageSize: Int): CloudPage<KugouSong> {
        if (albumId.isBlank()) return emptyPage(page, pageSize)
        val json = get(
            "/album/songs",
            mapOf("album_id" to albumId, "page" to "$page", "pagesize" to "$pageSize"),
        ) ?: return emptyPage(page, pageSize)
        return json.songPage(page, pageSize)
    }

    suspend fun albumPage(remoteId: String, offset: Int, pageSize: Int = 50): CloudCatalogPage {
        val page = offset / pageSize + 1
        val tracks = albumSongs(remoteId, page, pageSize)
        val detail = if (offset == 0) albumDetail(remoteId) else null
        val info = detail?.let {
            CatalogInfo(
                artistId = it.artistId.toLongOrNull() ?: 0L,
                artist = it.artist,
                published = it.published,
                description = it.description,
            )
        }
        return CloudCatalogPage(
            title = detail?.name.orEmpty(),
            artwork = detail?.artwork.orEmpty(),
            page = CloudPage(tracks.items.map { it.toSong() }, tracks.nextOffset, tracks.hasMore, tracks.total),
            info = info,
        )
    }

    // ------------------------------------------------------------------
    // 歌手
    // ------------------------------------------------------------------

    suspend fun artistDetail(id: String): KugouArtist? {
        if (id.isBlank()) return null
        val json = get("/artist/detail", mapOf("id" to id)) ?: return null
        // 不同上游会在 data / info / base / artist 里换一层甚至多层壳，且头像键名有
        // avatar / sizable_avatar / imgurl 等多种写法；统一展开候选对象再合并取值，
        // 避免详情解析失败后歌手页没有头像、简介和统计。
        return parseArtist(collectArtistObjects(json))
    }

    private fun collectArtistObjects(root: JSONObject): List<JSONObject> {
        val result = ArrayList<JSONObject>()
        val containers = arrayOf("data", "info", "base", "artist", "singer", "artist_info", "singer_info", "profile", "user")
        fun visit(obj: JSONObject, depth: Int) {
            if (depth > 4 || result.size >= 24) return
            result += obj
            for (key in containers) {
                when (val child = obj.opt(key)) {
                    is JSONObject -> visit(child, depth + 1)
                    is JSONArray -> for (i in 0 until minOf(child.length(), 3)) {
                        child.optJSONObject(i)?.let { visit(it, depth + 1) }
                    }
                    else -> {}
                }
            }
        }
        visit(root, 0)
        return result
    }

    suspend fun artistAudios(id: String, page: Int, pageSize: Int): CloudPage<KugouSong> {
        if (id.isBlank()) return emptyPage(page, pageSize)
        val params = mapOf("id" to id, "page" to "$page", "pagesize" to "$pageSize", "sort" to "hot")
        // 上游偶发返回空列表，或被本地 120s 缓存住了空响应；首屏空页时绕过缓存重试一次，
        // 避免歌手页「单曲」偶发整列加载失败。
        var json = get("/artist/audios", params)
        var songs = json?.songPage(page, pageSize) ?: emptyPage(page, pageSize)
        if (songs.items.isEmpty() && page <= 1) {
            json = get("/artist/audios", params, noCache = true)
            val retried = json?.songPage(page, pageSize)
            if (retried != null && retried.items.isNotEmpty()) songs = retried
        }
        // /artist/audios 不给封面和时长，用 /audio 批量详情补齐，否则歌手页整列都是占位图。
        var items = enrichTracks(songs.items)
        // /audio 也不回封面时（部分账号/音源域），退一步用歌手的专辑封面按 album_id 兜底。
        if (items.any { it.artwork.isBlank() }) {
            val covers = runCatching {
                artistAlbums(id, 1, 30).items
                    .mapNotNull { album -> album.artwork.takeIf { a -> a.isNotBlank() }?.let { album.id to it } }
                    .toMap()
            }.getOrDefault(emptyMap())
            if (covers.isNotEmpty()) {
                items = items.map { song ->
                    if (song.artwork.isNotBlank()) song else song.copy(artwork = covers[song.albumId].orEmpty())
                }
            }
        }
        return songs.copy(items = items)
    }

    suspend fun artistAlbums(id: String, page: Int, pageSize: Int): CloudPage<KugouAlbum> {
        if (id.isBlank()) return CloudPage(emptyList(), (page - 1) * pageSize, false)
        val json = get(
            "/artist/albums",
            mapOf("id" to id, "page" to "$page", "pagesize" to "$pageSize", "sort" to "hot"),
        ) ?: return CloudPage(emptyList(), (page - 1) * pageSize, false)
        val rows = json.rows("list", "albums", "info", "data") ?: return CloudPage(emptyList(), (page - 1) * pageSize, false)
        val albums = (0 until rows.length()).mapNotNull { index -> rows.optJSONObject(index)?.let(::parseAlbum) }
        val total = json.totalOf("total", "totalnum", "count")
        val next = (page - 1) * pageSize + albums.size
        return CloudPage(albums, next, albums.isNotEmpty() && (if (total > 0) next < total else albums.size >= pageSize), total.takeIf { it > 0 })
    }

    suspend fun artistPage(remoteId: String, offset: Int, pageSize: Int = 50): CloudCatalogPage {
        val page = offset / pageSize + 1
        val tracks = artistAudios(remoteId, page, pageSize)
        val detail = if (offset == 0) artistDetail(remoteId) else null
        val albums = if (offset == 0) artistAlbums(remoteId, 1, 12).items.map { it.toCatalogAlbum() } else emptyList()
        // 详情接口偶尔不回头像或整体失败：歌手页背景至少用专辑封面/热门曲封面兜底，
        // 不再显示空白的默认渐变。
        val artwork = detail?.avatar?.takeIf(String::isNotBlank)
            ?: albums.firstNotNullOfOrNull { it.artwork.takeIf(String::isNotBlank) }
            ?: tracks.items.firstNotNullOfOrNull { it.artwork.takeIf(String::isNotBlank) }
            ?: ""
        val artistName = detail?.name.orEmpty().ifBlank { albums.firstOrNull()?.artist.orEmpty() }
        val info = if (offset == 0) CatalogInfo(
            artistId = remoteId.toLongOrNull() ?: KugouIds.numeric(remoteId),
            artist = artistName,
            description = detail?.description.orEmpty(),
            albums = albums,
            artistSongCount = detail?.songCount?.takeIf { it > 0 } ?: (tracks.total ?: 0),
            artistAlbumCount = detail?.albumCount?.takeIf { it > 0 } ?: albums.size,
        ) else null
        return CloudCatalogPage(
            title = artistName,
            artwork = artwork,
            page = CloudPage(tracks.items.map { it.toSong() }, tracks.nextOffset, tracks.hasMore, tracks.total),
            info = info,
        )
    }

    // ------------------------------------------------------------------
    // 分类搜索
    // ------------------------------------------------------------------

    suspend fun searchAlbums(keyword: String, page: Int, pageSize: Int): CloudPage<KugouAlbum> {
        val json = get(
            "/search/album",
            mapOf("keyword" to keyword, "page" to "$page", "pagesize" to "$pageSize"),
        ) ?: return CloudPage(emptyList(), (page - 1) * pageSize, false)
        val rows = json.rows("info", "list", "albums") ?: return CloudPage(emptyList(), (page - 1) * pageSize, false)
        val albums = (0 until rows.length()).mapNotNull { index -> rows.optJSONObject(index)?.let(::parseAlbum) }
        val total = json.totalOf("total", "totalnum", "count")
        val next = (page - 1) * pageSize + albums.size
        return CloudPage(albums, next, albums.isNotEmpty() && (if (total > 0) next < total else albums.size >= pageSize), total.takeIf { it > 0 })
    }

    suspend fun searchArtists(keyword: String, page: Int, pageSize: Int): CloudPage<KugouArtist> {
        val json = get(
            "/search/artist",
            mapOf("keyword" to keyword, "page" to "$page", "pagesize" to "$pageSize"),
        ) ?: return CloudPage(emptyList(), (page - 1) * pageSize, false)
        val rows = json.rows("info", "list", "artists") ?: return CloudPage(emptyList(), (page - 1) * pageSize, false)
        val artists = (0 until rows.length()).mapNotNull { index -> rows.optJSONObject(index)?.let(::parseArtist) }
        val total = json.totalOf("total", "totalnum", "count")
        val next = (page - 1) * pageSize + artists.size
        return CloudPage(artists, next, artists.isNotEmpty() && (if (total > 0) next < total else artists.size >= pageSize), total.takeIf { it > 0 })
    }

    suspend fun searchPlaylists(keyword: String, page: Int, pageSize: Int): CloudPage<KugouPlaylist> {
        val json = get(
            "/search/special",
            mapOf("keyword" to keyword, "page" to "$page", "pagesize" to "$pageSize"),
        ) ?: return CloudPage(emptyList(), (page - 1) * pageSize, false)
        val rows = json.rows("info", "list", "special_list") ?: return CloudPage(emptyList(), (page - 1) * pageSize, false)
        val playlists = rows.toPlaylists()
        val total = json.totalOf("total", "totalnum", "count")
        val next = (page - 1) * pageSize + playlists.size
        return CloudPage(playlists, next, playlists.isNotEmpty() && (if (total > 0) next < total else playlists.size >= pageSize), total.takeIf { it > 0 })
    }

    /** 歌词搜索：返回命中的歌曲，歌词片段在 KugouSong.lyricRef 里。 */
    suspend fun searchLyricSongs(keyword: String, page: Int, pageSize: Int): List<KugouSong> {
        val json = get(
            "/search",
            mapOf("keywords" to keyword, "page" to "$page", "pagesize" to "$pageSize", "type" to "lyric"),
        ) ?: return emptyList()
        return json.rows("lists", "songs", "info").toSongs()
    }

    // ------------------------------------------------------------------
    // 已购
    // ------------------------------------------------------------------

    suspend fun purchasedSongs(): List<KugouSong> {
        val json = get("/user/purchased/songs", mapOf("page" to "1", "pagesize" to "50")) ?: return emptyList()
        return json.rows("info", "list", "songs", "goods").toSongs()
    }

    suspend fun purchasedAlbums(): List<KugouAlbum> {
        val json = get("/user/purchased/albums", mapOf("page" to "1", "pagesize" to "30")) ?: return emptyList()
        val rows = json.rows("info", "list", "albums", "goods") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { index -> rows.optJSONObject(index)?.let(::parseAlbum) }
    }

    // ------------------------------------------------------------------
    // 解析
    // ------------------------------------------------------------------

    private fun emptyPage(page: Int, pageSize: Int) = CloudPage<KugouSong>(emptyList(), (page - 1) * pageSize, false)

    /** data 可能是数组也可能是包着 info/list 的对象，统一取出数组。 */
    private fun JSONObject.rows(vararg keys: String): JSONArray? {
        val data = opt("data")
        if (data is JSONArray) return data.takeIf { it.length() > 0 }
        val scope = if (data is JSONObject) data else this
        for (key in keys) scope.optJSONArray(key)?.takeIf { it.length() > 0 }?.let { return it }
        if (scope !== this) for (key in keys) optJSONArray(key)?.takeIf { it.length() > 0 }?.let { return it }
        return null
    }

    private fun JSONObject.totalOf(vararg keys: String): Int {
        val data = opt("data")
        val scope = if (data is JSONObject) data else this
        for (key in keys) {
            val value = scope.optInt(key, 0)
            if (value > 0) return value
        }
        return 0
    }

    private fun JSONObject.songPage(page: Int, pageSize: Int): CloudPage<KugouSong> {
        val songs = rows("info", "songs", "list", "tracks", "songlist", "song_list").toSongs()
        val total = totalOf("total", "totalnum", "count", "total_song")
        // 酷狗按 page 翻页；nextOffset 必须是整页边界，不能按实际解析条数递进，
        // 否则单页有坏数据/去重少于 pageSize 时会算出同一页，随机播放追页卡在第一页。
        val next = page.coerceAtLeast(1) * pageSize
        return CloudPage(songs, next, songs.isNotEmpty() && (if (total > 0) next < total else songs.size >= pageSize), total.takeIf { it > 0 })
    }

    private fun JSONArray?.toSongs(): List<KugouSong> {        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { index -> optJSONObject(index)?.let(::parseSong) }
    }

    private fun JSONArray?.toPlaylists(): List<KugouPlaylist> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { index -> optJSONObject(index)?.let(::parsePlaylist) }
            .distinctBy { it.globalCollectionId.ifBlank { it.listId } }
    }

    private fun parsePlaylist(item: JSONObject): KugouPlaylist? {
        val gcid = firstNonBlank(item, "global_collection_id", "gid", "global_collection_id_str").orEmpty()
        val listId = firstNonBlank(item, "listid", "list_create_listid", "specialid").orEmpty()
        if (gcid.isBlank() && listId.isBlank()) return null
        val name = stripHtml(firstNonBlank(item, "specialname", "name", "dissname", "title").orEmpty())
            .ifBlank { "歌单" }
        val trans = item.optJSONObject("trans_param")
        val artwork = item.kugouImage("sizable_cover", "imgurl", "img", "pic", "cover_url", "cover")
            .ifBlank { trans?.kugouImage("union_cover").orEmpty() }
        val count = firstPositiveLong(item, "songcount", "song_count", "count", "total").toInt()
        return KugouPlaylist(
            globalCollectionId = gcid,
            listId = listId,
            name = name,
            artwork = artwork,
            count = count,
            type = item.optInt("type", 0),
            source = item.optInt("source", 0),
            description = stripHtml(firstNonBlank(item, "intro", "description", "desc").orEmpty()),
            creatorId = firstNonBlank(item, "list_create_userid", "userid", "create_userid").orEmpty(),
            albumId = firstNonBlank(item, "album_id", "albumid", "musiclib_id").orEmpty(),
            isDef = item.optInt("is_def", 0),
        )
    }

    private fun parseAlbum(item: JSONObject): KugouAlbum? {
        val id = firstNonBlank(item, "albumid", "album_id", "AlbumID", "musiclib_id", "id") ?: return null
        val name = stripHtml(firstNonBlank(item, "album_name", "AlbumName", "albumname", "name", "title").orEmpty())
        val artwork = item.kugouImage(
            "sizable_cover", "album_sizable_cover", "album_cover", "imgurl", "cover_url", "img", "pic", "ImgUrl", "cover",
        )
        val artistName = stripHtml(
            firstNonBlank(item, "singername", "artist_name", "SingerName", "author_name", "singer", "artist").orEmpty(),
        ).let { splitArtists(it).firstOrNull().orEmpty() }
        val artistId = firstNonBlank(item, "singerid", "artist_id", "AuthorID", "author_id", "mix_singer_id").orEmpty()
        return KugouAlbum(
            id = id,
            name = name.ifBlank { "专辑" },
            artwork = artwork,
            artist = artistName,
            artistId = artistId,
            published = parsePublishMs(item),
            globalCollectionId = firstNonBlank(item, "global_collection_id", "gid").orEmpty(),
            description = stripHtml(firstNonBlank(item, "intro", "description", "desc").orEmpty()),
        )
    }

    private fun parseArtist(item: JSONObject): KugouArtist? {
        val id = firstNonBlank(item, "singerid", "artist_id", "AuthorID", "author_id", "id", "mix_singer_id") ?: return null
        val name = stripHtml(
            firstNonBlank(item, "singername", "artist_name", "SingerName", "author_name", "singer", "name").orEmpty(),
        ).let { splitArtists(it).firstOrNull().orEmpty() }
        if (name.isBlank()) return null
        return KugouArtist(
            id = id,
            name = name,
            avatar = item.kugouImage(
                "sizable_avatar", "sizable_cover", "avatar", "avatar_url", "avatarUrl",
                "imgurl", "img", "pic", "ImgUrl", "author_avatar", "singer_avatar", "headimg", "cover",
            ),
            description = stripHtml(firstNonBlank(item, "intro", "description", "desc", "resume").orEmpty()),
            songCount = firstPositiveLong(item, "songcount", "song_count", "total_song").toInt(),
            albumCount = firstPositiveLong(item, "albumcount", "album_count", "total_album").toInt(),
        )
    }

    private fun parseArtist(candidates: List<JSONObject>): KugouArtist? {
        fun first(vararg keys: String): String? =
            candidates.firstNotNullOfOrNull { firstNonBlank(it, *keys) }
        val id = first("singerid", "artist_id", "AuthorID", "author_id", "mix_singer_id", "id") ?: return null
        val name = stripHtml(
            first("singername", "artist_name", "SingerName", "author_name", "singer", "name").orEmpty(),
        ).let { splitArtists(it).firstOrNull().orEmpty() }
        if (name.isBlank()) return null
        val avatar = candidates.firstNotNullOfOrNull { candidate ->
            candidate.kugouImage(
                "sizable_avatar", "sizable_cover", "avatar", "avatar_url", "avatarUrl",
                "imgurl", "img", "pic", "ImgUrl", "author_avatar", "singer_avatar", "headimg", "cover",
            ).takeIf(String::isNotBlank)
        }.orEmpty()
        val description = candidates.firstNotNullOfOrNull { firstNonBlank(it, "intro", "description", "desc", "resume") }.orEmpty()
        val songCount = candidates.firstNotNullOfOrNull {
            firstPositiveLong(it, "songcount", "song_count", "total_song").takeIf { count -> count > 0L }
        }?.toInt() ?: 0
        val albumCount = candidates.firstNotNullOfOrNull {
            firstPositiveLong(it, "albumcount", "album_count", "total_album").takeIf { count -> count > 0L }
        }?.toInt() ?: 0
        return KugouArtist(
            id = id,
            name = name,
            avatar = avatar,
            description = stripHtml(description),
            songCount = songCount,
            albumCount = albumCount,
        )
    }

    private fun parseChart(item: JSONObject): KugouChart? {
        val id = firstNonBlank(item, "rankid", "id", "rank_id", "classify") ?: return null
        val name = stripHtml(firstNonBlank(item, "rankname", "name", "title").orEmpty()).ifBlank { "排行榜" }
        val artwork = item.kugouImage("imgurl", "img_9", "banner_9", "bannerurl", "cover_url", "ImgUrl", "icon")
        val previews = (item.optJSONArray("songlist") ?: item.optJSONArray("songs") ?: item.optJSONArray("list"))
            ?.let { arr ->
                (0 until minOf(3, arr.length())).mapNotNull { index ->
                    val song = arr.optJSONObject(index) ?: return@mapNotNull null
                    val title = stripHtml(firstNonBlank(song, "songname", "SongName", "filename", "name").orEmpty())
                        .ifBlank { return@mapNotNull null }
                    val artist = stripHtml(
                        firstNonBlank(song, "singername", "author_name", "SingerName", "artist_name").orEmpty(),
                    )
                    NeteaseChartTrackPreview(title, artist)
                }
            }.orEmpty()
        return KugouChart(
            id = id,
            name = name,
            artwork = artwork,
            count = firstPositiveLong(item, "songcount", "song_count", "total").toInt(),
            updateText = firstNonBlank(item, "update_tips", "updateTips", "update_frequency", "rank_cid").orEmpty(),
            tracks = previews,
        )
    }

    private fun stripHtml(text: String): String =
        text.replace(Regex("<[^>]*>"), "").replace("&nbsp;", " ").replace("&amp;", "&").trim()

    /** 酷狗歌手名常把合唱写成「A、B」，取第一个作为详情页入口。 */
    private fun splitArtists(text: String): List<String> =
        text.split(Regex("[、，,]")).map(String::trim).filter(String::isNotBlank)

    private fun parsePublishMs(item: JSONObject): Long {
        val seconds = firstPositiveLong(item, "publish_time", "publishtime", "pub_time")
        if (seconds > 0L) return if (seconds > 1_000_000_000_000L) seconds else seconds * 1000L
        val text = firstNonBlank(item, "publish_date", "publish_time", "publishtime", "pub_time").orEmpty()
        if (text.isBlank()) return 0L
        val patterns = listOf("yyyy-MM-dd", "yyyy/MM/dd", "yyyy-MM", "yyyy")
        for (pattern in patterns) {
            val parsed = runCatching {
                java.text.SimpleDateFormat(pattern, java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                    isLenient = false
                }.parse(text)
            }.getOrNull()
            if (parsed != null) return parsed.time
        }
        return 0L
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private fun firstNonBlank(obj: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            val value = obj.opt(key) ?: continue
            val text = when (value) {
                is JSONArray -> (0 until value.length()).firstNotNullOfOrNull { i ->
                    value.opt(i)?.toString()?.takeIf { it.isNotBlank() && it != "null" }
                }.orEmpty()
                else -> value.toString()
            }
            if (text.isNotBlank() && text != "null") return text
        }
        return null
    }

    /** 与 [firstNonBlank] 同样的取值规则，额外返回命中的键名，用来看标题是从哪一块捞到的。 */
    private fun firstNonBlankKey(obj: JSONObject, keys: List<String>): Pair<String, String>? {
        for (key in keys) {
            val value = obj.opt(key) ?: continue
            val text = when (value) {
                is JSONArray -> (0 until value.length()).firstNotNullOfOrNull { i ->
                    value.opt(i)?.toString()?.takeIf { it.isNotBlank() && it != "null" }
                }.orEmpty()
                else -> value.toString()
            }
            if (text.isNotBlank() && text != "null") return key to text
        }
        return null
    }

    private fun firstPositiveLong(obj: JSONObject, vararg keys: String): Long {
        for (key in keys) {
            val value = obj.optLong(key, 0L)
            if (value > 0L) return value
        }
        return 0L
    }
}
