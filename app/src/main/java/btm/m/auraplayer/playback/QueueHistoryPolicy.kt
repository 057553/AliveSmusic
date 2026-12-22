package btm.m.auraplayer.playback

import btm.m.auraplayer.data.Song

internal enum class PreviousTrackAction { RESTART_CURRENT, PREVIOUS_ITEM, HISTORY }

/**
 * 「上一首」统一策略：播放超过 3 秒先回到开头；否则回队列上一首；队列到头时用历史栈回退。
 * 纯函数便于单测，避免播放服务、漫游队列与界面各自实现不同口径。
 */
internal fun previousTrackAction(
    positionMs: Long,
    hasPreviousQueueItem: Boolean,
    hasHistoryCandidate: Boolean,
    restartThresholdMs: Long = 3_000L,
    restartCurrentOnPrevious: Boolean = true,
): PreviousTrackAction = when {
    restartCurrentOnPrevious && positionMs > restartThresholdMs -> PreviousTrackAction.RESTART_CURRENT
    hasPreviousQueueItem -> PreviousTrackAction.PREVIOUS_ITEM
    hasHistoryCandidate -> PreviousTrackAction.HISTORY
    else -> PreviousTrackAction.RESTART_CURRENT
}

/** 选出一条不在当前队列中的最近历史歌曲，避免历史回退把当前队列重复插一遍。 */
internal fun pickHistoryCandidate(history: List<Song>, queueKeys: Set<String>, currentKey: String?): Song? =
    history.firstOrNull { it.key != currentKey && it.key !in queueKeys }
