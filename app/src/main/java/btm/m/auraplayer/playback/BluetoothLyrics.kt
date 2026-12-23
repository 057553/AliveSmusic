package btm.m.auraplayer.playback

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 蓝牙歌词（方案 B，对齐 md3Music）：
 * 蓝牙耳机/车机的 AVRCP 只读取媒体会话的 TITLE / ARTIST，并不会解析歌词附件。
 * 开启后仅重写「对外广播」的媒体元数据，原始 MediaItem 与播放链路保持不变：
 *   TITLE  = 当前歌词行
 *   ARTIST = 「原歌手 - 原歌名」，保证车机上仍能认出正在播的歌。
 * 关闭或当前无歌词时原样返回真实元数据。
 */
@OptIn(UnstableApi::class)
class BluetoothLyricPlayer(private val inner: Player) : ForwardingPlayer(inner) {
    private val listeners = CopyOnWriteArrayList<Player.Listener>()

    @Volatile private var enabled = false
    @Volatile private var lyricText = ""
    @Volatile private var lastSignature: String? = null

    override fun getMediaMetadata(): MediaMetadata = rewrite(super.getMediaMetadata())

    override fun addListener(listener: Player.Listener) {
        listeners.addIfAbsent(listener)
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        listeners.remove(listener)
        super.removeListener(listener)
    }

    private fun rewrite(metadata: MediaMetadata): MediaMetadata {
        val text = lyricText
        if (!enabled || text.isBlank()) return metadata
        val title = metadata.title?.toString().orEmpty()
        val artist = metadata.artist?.toString().orEmpty()
        val identity = buildString {
            if (artist.isNotBlank()) append(artist)
            if (title.isNotBlank()) {
                if (isNotEmpty()) append(" - ")
                append(title)
            }
        }.ifBlank { metadata.displayTitle?.toString().orEmpty() }
        return metadata.buildUpon()
            .setTitle(text)
            .setArtist(identity)
            .build()
    }

    /**
     * 必须主线程调用：歌词行变化、切歌或开关切换时，向 MediaSession 广播新的媒体元数据。
     * 每 250ms 由播放服务调用；只有最终对外的 title/artist 真正变化时才派发事件。
     */
    fun update(enabled: Boolean, lyric: String) {
        this.enabled = enabled
        this.lyricText = lyric.trim()
        dispatchCurrent()
    }

    private fun dispatchCurrent() {
        val metadata = rewrite(inner.mediaMetadata)
        val signature = "${metadata.title}\u0000${metadata.artist}"
        if (signature == lastSignature) return
        lastSignature = signature
        for (listener in listeners) {
            runCatching { listener.onMediaMetadataChanged(metadata) }
        }
    }

    /**
     * 必须主线程调用：双播放器交接、重建或智能换源后，代理底层已经换成了新 ExoPlayer，
     * 但 MediaSession 只按增量回调维护 PlayerInfo，换目标前就存在的曲目/时长/播放态不会
     * 再触发一次事件，导致系统媒体通知停留在上一首或旧时长。这里按新底层当前状态补发一轮
     * 完整回调，让 MediaSession 重建 PlayerInfo 并同步给通知栏、SystemUI 与蓝牙媒体控件。
     */
    fun announceCurrentState(
        transitionReason: Int = Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED,
    ) {
        val metadata = rewrite(inner.mediaMetadata)
        val item = inner.currentMediaItem?.buildUpon()?.setMediaMetadata(metadata)?.build()
        val timeline = inner.currentTimeline
        val tracks = inner.currentTracks
        val playbackState = inner.playbackState
        val isPlaying = inner.isPlaying
        val playWhenReady = inner.playWhenReady
        lastSignature = "${metadata.title}\u0000${metadata.artist}"
        for (listener in listeners) {
            runCatching {
                listener.onTimelineChanged(timeline, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED)
            }
            runCatching { listener.onMediaItemTransition(item, transitionReason) }
            runCatching { listener.onMediaMetadataChanged(metadata) }
            runCatching { listener.onTracksChanged(tracks) }
            runCatching { listener.onPlaybackStateChanged(playbackState) }
            runCatching { listener.onIsPlayingChanged(isPlaying) }
            runCatching {
                listener.onPlayWhenReadyChanged(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
            }
        }
    }
}

/** 当前歌曲的歌词时间轴（startMs → 歌词行），由 ViewModel 写入、PlaybackService 读取。 */
object BluetoothLyricsBridge {
    @Volatile private var lines: List<Pair<Long, String>> = emptyList()
    @Volatile var songKey: String = ""
        private set

    fun setLines(key: String, newLines: List<Pair<Long, String>>) {
        songKey = key
        lines = newLines.sortedBy { it.first }
    }

    fun clear() {
        songKey = ""
        lines = emptyList()
    }

    /** 返回严格晚于 positionMs 的下一条歌词时间戳；没有则返回 null。 */
    fun nextLineStartAfter(positionMs: Long): Long? {
        val list = lines
        if (list.isEmpty()) return null
        var lo = 0
        var hi = list.size - 1
        var answer = list.size
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].first > positionMs) {
                answer = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return if (answer < list.size) list[answer].first else null
    }

    /** 返回 positionMs 时正在唱（或最近一句）的非空歌词；没有则返回空串。 */
    fun lineAt(positionMs: Long): String {
        val list = lines
        if (list.isEmpty()) return ""
        var lo = 0
        var hi = list.size - 1
        var answer = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].first <= positionMs) {
                answer = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        var index = answer
        while (index >= 0) {
            val text = list[index].second
            if (text.isNotBlank()) return text
            index--
        }
        return ""
    }
}