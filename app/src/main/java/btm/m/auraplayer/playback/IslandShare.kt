// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.playback

import android.app.Notification
import android.content.Context
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import org.json.JSONObject

/**
 * 小米澎湃OS「超级岛」拖拽/点按分享接入（参考 Megurine IslandShare）。
 *
 * 系统岛 UI 读取媒体通知 extras 里的 `miui.focus.param.media`：
 * `{"param_v2":{"param_island":{"shareData":{"title","content","shareContent"}}}}`。
 * 带上 shareContent（歌曲分享链接）后，岛上的分享入口即可把当前歌曲拖拽/点按分享出去。
 * 本地歌曲没有公开分享链接，移除该 extra，岛回退为普通播放控制。
 */
internal object IslandShare {
    const val EXTRA_ISLAND_MEDIA = "miui.focus.param.media"

    fun attach(notification: Notification, item: MediaItem?) {
        val extras = notification.extras
        val link = item?.let { shareLink(it) }
        if (item == null || link == null) {
            extras.remove(EXTRA_ISLAND_MEDIA)
            return
        }
        val shareData = JSONObject()
            .put("title", item.mediaMetadata.title?.toString().orEmpty())
            .put("content", item.mediaMetadata.artist?.toString().orEmpty())
            .put("shareContent", link)
        val island = JSONObject()
            .put("param_v2", JSONObject().put("param_island", JSONObject().put("shareData", shareData)))
        extras.putString(EXTRA_ISLAND_MEDIA, island.toString())
    }

    /** 三音源各自的歌曲分享页；本地/未知 scheme 返回 null。 */
    fun shareLink(item: MediaItem): String? {
        val uri = item.localConfiguration?.uri ?: return null
        if (uri.scheme != "aura") return null
        val id = uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: return null
        return when (uri.host) {
            "netease" -> "https://music.163.com/song?id=$id"
            "qqmusic" -> "https://y.qq.com/n/ryqq/songDetail/$id"
            "kugou" -> {
                val aid = uri.getQueryParameter("albumAudioId").orEmpty()
                if (aid.isNotBlank()) "https://www.kugou.com/song/#hash=$id&album_audio_id=$aid"
                else "https://www.kugou.com/song/#hash=$id"
            }
            else -> null
        }
    }
}

/** 包装默认媒体通知 Provider，在通知生成后附加超级岛分享参数；其余行为完全委托默认实现。 */
internal class IslandShareMediaNotificationProvider(
    context: Context,
    private val currentItem: () -> MediaItem?,
) : MediaNotification.Provider {
    private val delegate = DefaultMediaNotificationProvider(context)

    override fun createNotification(
        mediaSession: MediaSession,
        customLayout: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        onNotificationChangedCallback: MediaNotification.Provider.Callback,
    ): MediaNotification {
        val created = delegate.createNotification(
            mediaSession,
            customLayout,
            actionFactory,
            onNotificationChangedCallback,
        )
        runCatching { IslandShare.attach(created.notification, currentItem()) }
        return created
    }

    override fun handleCustomCommand(
        mediaSession: MediaSession,
        action: String,
        extras: Bundle,
    ): Boolean = delegate.handleCustomCommand(mediaSession, action, extras)
}
