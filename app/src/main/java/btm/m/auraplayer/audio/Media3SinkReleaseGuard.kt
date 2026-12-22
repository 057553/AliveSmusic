package btm.m.auraplayer.audio

import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

/**
 * media3 1.9.0 `DefaultAudioSink` 进程级「待释放计数」泄漏的修复（上游 issue #3338，1.11.1 才修复）。
 *
 * 卡死链路（全部可在 media3 1.9.0 源码中核对）：
 * 1. 任意一个已完成音频输出的 ExoPlayer 被 `release()` 时，播放线程执行
 *    `disableRenderers() → onDisabled() → DefaultAudioSink.flush()`：
 *    `pendingReleaseCount`（**静态** AtomicInteger，进程内所有 DefaultAudioSink 共用）+1，
 *    并把 `audioTrack.flush()/release()` 交给静态单线程 `ExoPlayer:AudioTrackReleaseThread`
 *    延迟 20ms 执行；随后播放线程立刻退出（`releaseLooper()`）。
 * 2. 20ms 后释放线程执行 `if (audioTrackThreadHandler.getLooper().getThread().isAlive()) post(onReleased)`，
 *    此时播放线程已死 → post 被跳过 → `DefaultAudioSink.pendingReleaseCount` 永远减不回去。
 * 3. 之后进程内任意一次 AudioTrack 初始化/写入失败（-12 ENOMEM、-19 ENODEV 等，切歌瞬间
 *    AudioFlinger 共享内存尚未回收时很常见）都进入 `PendingExceptionHolder`：
 *    它要等 `hasPendingAudioOutputReleases()`（即 pendingReleaseCount > 0）为 false 才开始 200ms
 *    抛错倒计时；计数器泄漏后 `shouldWaitBeforeRetry()` 永远返回 true →
 *    `initializeAudioOutput()` 永远返回 false → `handleBuffer()` 永远返回 false →
 *    ExoPlayer 永久停在 0:00 的缓冲态：没声音、进度不动、**异常永不抛出**（所以不判播放异常、
 *    不触发换源），而且因为是静态字段，重建播放器 / 换音源都解不开，只能杀进程。
 *
 * 修复：在每次释放播放器之后、创建播放器之前、看门狗原地恢复与错误重试前，把该静态计数清零，
 * 让 AudioTrack 失败回到「重试 200ms 仍失败就抛 ERROR_CODE_AUDIO_TRACK_INIT_FAILED → 重试/换源」
 * 的正常语义，不再把一次瞬时失败放大成永久卡死。
 * 依赖 proguard-rules.pro 里对 `DefaultAudioSink.pendingReleaseCount` 的保留规则。
 */
internal object Media3SinkReleaseGuard {
    private const val TAG = "SinkReleaseGuard"

    private val pendingReleaseCount: AtomicInteger? by lazy {
        runCatching {
            val field = Class.forName("androidx.media3.exoplayer.audio.DefaultAudioSink")
                .getDeclaredField("pendingReleaseCount")
            field.isAccessible = true
            field.get(null) as? AtomicInteger
        }.onFailure { Log.w(TAG, "pendingReleaseCount unavailable", it) }.getOrNull()
    }

    /**
     * 把泄漏的静态待释放计数清零。返回是否确实清掉了泄漏值（原值 > 0）。
     * 只做一次 AtomicInteger 读写，无锁、无分配，可在主线程/播放线程安全调用。
     */
    fun heal(): Boolean {
        val counter = pendingReleaseCount ?: return false
        val previous = counter.getAndSet(0)
        if (previous > 0) {
            Log.w(TAG, "healed leaked DefaultAudioSink.pendingReleaseCount=$previous")
        }
        return previous > 0
    }
}