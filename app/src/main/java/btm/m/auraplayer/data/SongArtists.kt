package btm.m.auraplayer.data

import org.json.JSONArray
import org.json.JSONObject

data class SongArtist(val id: Long, val name: String, val artwork: String = "", val remoteId: String = "")

/** Keep credits separate from the display string, which may contain slashes in artist names. */
fun Song.creditedArtists(): List<SongArtist> = artists.ifEmpty {
    val names = artist.split(Regex("\\s+/\\s+|\\s*[;；、]\\s*")).map(String::trim).filter(String::isNotBlank)
    names.map { name -> SongArtist(if (names.size == 1) artistId else 0, name) }
}

/**
 * 这个歌手条目是否带有「当前音源」的合法歌手 id。
 * QQ / 酷狗跳歌手页必须带各自音源的远程歌手 id（singermid / singerid，存在 remoteId）；
 * 网易云歌手页只认数字 id（remoteId 恒为空）。旧数据或早期换源遗留的条目会把别的音源的
 * 歌手 id 张冠李戴（例如网易云陶喆的 artistId=5196 恰好等于酷狗歌手「罗敏庄」的 singerid=5196），
 * 所以用之前必须按当前音源校验，不能盲信 extras。
 */
fun SongArtist.fitsCloudProvider(provider: String): Boolean = when (provider) {
    PROVIDER_KUGOU, PROVIDER_QQ -> id > 0L && remoteId.isNotBlank()
    else -> id > 0L && remoteId.isBlank()
}

fun encodeSongArtists(artists: List<SongArtist>): String = JSONArray().apply {
    artists.forEach { artist ->
        put(JSONObject().put("id", artist.id).put("name", artist.name).put("artwork", artist.artwork).apply {
            if (artist.remoteId.isNotEmpty()) put("remoteId", artist.remoteId)
        })
    }
}.toString()

fun decodeSongArtists(raw: String?): List<SongArtist> = runCatching {
    val array = JSONArray(raw ?: "[]")
    List(array.length()) { index -> array.getJSONObject(index).let {
        SongArtist(it.optLong("id"), it.optString("name"), it.optString("artwork"), it.optString("remoteId"))
    } }.filter { it.name.isNotBlank() }
}.getOrDefault(emptyList())
