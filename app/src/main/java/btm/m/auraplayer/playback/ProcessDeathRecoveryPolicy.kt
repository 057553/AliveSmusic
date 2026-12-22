package btm.m.auraplayer.playback

/** 进程被杀后恢复队列时，把持久化的索引与进度收敛到合法范围，避免脏数据导致越界/异常跳转。 */
internal fun sanitizeRestoreIndex(savedIndex: Int, itemCount: Int): Int =
    if (itemCount <= 0) 0 else savedIndex.coerceIn(0, itemCount - 1)

internal fun sanitizeRestorePosition(savedPositionMs: Long, durationMs: Long): Long {
    val safePos = savedPositionMs.coerceAtLeast(0L)
    if (durationMs <= 0L) return safePos
    // 距结尾 1 秒内视为已播完，下次恢复从头开始，避免一恢复就自动切下一首。
    if (safePos >= durationMs - 1_000L) return 0L
    return safePos.coerceAtMost(durationMs)
}

internal fun shouldPersistPlaybackPosition(
    nowElapsedMs: Long,
    lastPersistElapsedMs: Long,
    isPlaying: Boolean,
    intervalMs: Long = 5_000L,
): Boolean = isPlaying && nowElapsedMs - lastPersistElapsedMs >= intervalMs
