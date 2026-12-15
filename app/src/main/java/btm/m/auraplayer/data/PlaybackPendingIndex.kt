package btm.m.auraplayer.data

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
