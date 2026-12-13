package btm.m.auraplayer.data

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 未同步到酷狗「我喜欢」的本地操作队列。
 *
 * 语义对齐 md3Music：本地先落地、后台同步，网络抖动/接口失败不回滚；
 * 失败的操作落到这里，下次登录或喜欢列表刷新成功后自动重试，重试成功再清除。
 */
data class PendingKugouLike(
    val hash: String,
    val liked: Boolean,
    val song: Song?,
)

object KugouSyncQueue {
    private const val PREFS = "aura.cloud"
    private const val KEY = "kugouPendingLikes"

    fun pending(prefs: SharedPreferences): List<PendingKugouLike> {
        val raw = prefs.getString(KEY, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val song = o.optJSONObject("song")?.let(::songFromJson)
                    add(PendingKugouLike(o.optString("hash"), o.optBoolean("liked"), song))
                }
            }
        }.getOrDefault(emptyList())
    }

    /** 同一 hash 只保留最新意图；song 快照缺省时沿用队列里已有的快照。 */
    fun enqueue(prefs: SharedPreferences, hash: String, liked: Boolean, song: Song?) {
        if (hash.isBlank()) return
        val current = pending(prefs).toMutableList()
        val existing = current.firstOrNull { it.hash == hash }
        val snapshot = song ?: existing?.song
        current.removeAll { it.hash == hash }
        current.add(PendingKugouLike(hash, liked, snapshot))
        persist(prefs, current)
    }

    fun markSynced(prefs: SharedPreferences, hash: String) {
        val current = pending(prefs).filterNot { it.hash == hash }
        persist(prefs, current)
    }

    fun clearAll(prefs: SharedPreferences) = prefs.edit().remove(KEY).apply()

    private fun persist(prefs: SharedPreferences, items: List<PendingKugouLike>) {
        val arr = JSONArray()
        items.forEach { op ->
            arr.put(JSONObject().apply {
                put("hash", op.hash)
                put("liked", op.liked)
                op.song?.let { put("song", songToJson(it)) }
            })
        }
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    private fun songToJson(song: Song) = JSONObject().apply {
        put("id", song.id)
        put("title", song.title)
        put("artist", song.artist)
        put("album", song.album)
        put("albumId", song.albumId)
        put("artistId", song.artistId)
        put("duration", song.duration)
        put("uri", song.uri)
        put("artwork", song.artwork)
        put("cloud", song.cloud)
        put("provider", song.provider)
        put("albumRemoteId", song.albumRemoteId)
    }

    private fun songFromJson(o: JSONObject) = Song(
        id = o.optLong("id"),
        title = o.optString("title"),
        artist = o.optString("artist"),
        album = o.optString("album"),
        albumId = o.optLong("albumId"),
        artistId = o.optLong("artistId"),
        duration = o.optLong("duration"),
        uri = o.optString("uri"),
        artwork = o.optString("artwork"),
        cloud = o.optBoolean("cloud", true),
        provider = o.optString("provider", PROVIDER_KUGOU),
        albumRemoteId = o.optString("albumRemoteId"),
    )
}
