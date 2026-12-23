package btm.m.auraplayer.data

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 播放音频链路的轻量统计：由 AudioSink.Listener 回调累计，读取时无锁、无分配。
 * 用于性能监控页展示音频 Underrun 与硬件 Offload 状态；不做数据上传。
 */
object PlayerAudioStats {
    private val underrunCounter = AtomicInteger(0)
    private val underrunBytes = AtomicLong(0L)
    private val lastUnderrunAt = AtomicLong(0L)
    @Volatile var offloadActive: Boolean = false
        private set
    @Volatile var lastTrackOffload: Boolean = false
        private set

    val underrunCount: Int get() = underrunCounter.get()
    val lastUnderrunBytes: Long get() = underrunBytes.get()
    val lastUnderrunAtMs: Long get() = lastUnderrunAt.get()

    fun recordUnderrun(bufferSize: Int, presentationTimeUs: Long) {
        underrunCounter.incrementAndGet()
        underrunBytes.set(bufferSize.toLong())
        lastUnderrunAt.set(android.os.SystemClock.elapsedRealtime())
    }

    fun recordTrackInitialized(offload: Boolean) {
        lastTrackOffload = offload
        offloadActive = offload
    }

    fun recordTrackReleased() {
        offloadActive = false
    }

    fun reset() {
        underrunCounter.set(0)
        underrunBytes.set(0L)
        lastUnderrunAt.set(0L)
    }
}
