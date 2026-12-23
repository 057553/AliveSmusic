package btm.m.auraplayer.audio

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.*

/** Intercepts transport commands from UI, notification and headsets through MediaSession.
 * Fade-out completes before pausing; resume starts the ramp only when audio is ready. */
@UnstableApi
class FadingPlayer(private val delegate: Player, private val store: EffectsStore, private val scope: CoroutineScope) : ForwardingPlayer(delegate) {
    private var ramp: Job? = null
    private var requested = delegate.playWhenReady
    val isPlayRequested: Boolean get() = requested
    private var userVolume = delegate.volume
    private var fadingOut = false
    init {
        delegate.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) {
                    // 音频焦点恢复/车机媒体键等外部路径会把 playWhenReady 置真，同步请求态，
                    // 否则后续 play() 会误判为重复请求而跳过淡入与音量恢复。
                    requested = true
                    // 兜底：淡入任务不在进行时（例如上次淡入被异常路径打断），音量必须是用户音量，
                    // 否则会出现“进度在走但没声音”。
                    if (ramp?.isActive != true && delegate.volume != userVolume) delegate.volume = userVolume
                } else if (!fadingOut) {
                    requested = false
                    ramp?.cancel()
                    ramp = null
                    delegate.volume = userVolume
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                // 兜底：真正开始出声（isPlaying=true）时不能停在 0 音量/压低音量——
                // 只要没有进行中的淡入任务，就把音量对齐用户音量，避免任何路径把音量遗留在 0。
                if (isPlaying && !fadingOut && ramp?.isActive != true && delegate.volume != userVolume) {
                    delegate.volume = userVolume
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                // 进入 IDLE/ENDED（报错重试、播放结束、设备切换）时取消挂起的淡入并还原音量。
                // 此前淡入把 delegate.volume 置 0 后若提前 return，音量会永久停在 0，表现为“在播放但无声”。
                if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
                    if (ramp?.isActive == true) {
                        ramp?.cancel()
                        ramp = null
                    }
                    delegate.volume = userVolume
                }
            }
        })
    }
    override fun play() = setPlayWhenReady(true)
    override fun pause() = setPlayWhenReady(false)

    /** 定时关闭：在 durationMs 内把音量平滑降到 0 再暂停，结束后恢复用户音量。 */
    fun fadeOutAndPause(durationMs: Long) {
        val ms = durationMs.coerceAtLeast(1L)
        requested = false
        ramp?.cancel()
        ramp = null
        fadingOut = true
        val initial = if (delegate.isPlaying) delegate.volume.coerceAtLeast(0.001f) else userVolume
        delegate.volume = initial
        ramp = scope.launch {
            val start = android.os.SystemClock.elapsedRealtime()
            while (true) {
                val fraction = ((android.os.SystemClock.elapsedRealtime() - start).toFloat() / ms).coerceIn(0f, 1f)
                delegate.volume = initial * (1f - fraction)
                if (fraction >= 1f) break
                delay(16)
            }
            delegate.volume = userVolume
            delegate.playWhenReady = false
            fadingOut = false
        }
    }
    override fun seekToPrevious() {
        // 上一首始终切到上一曲。Media3 原生 seekToPrevious() 在播放超过 3 秒时只会把
        // 当前曲拉回开头，导致用户点上一首看起来「没有切歌」。
        val count = delegate.mediaItemCount
        if (count <= 0) return
        val repeat = delegate.repeatMode
        if (repeat == Player.REPEAT_MODE_ONE && count > 1) {
            // 单曲循环下直接 seekToPreviousMediaItem 仍会停在当前曲；临时按列表循环取上一首。
            delegate.repeatMode = Player.REPEAT_MODE_ALL
            delegate.seekToPreviousMediaItem()
            delegate.repeatMode = repeat
        } else if (repeat == Player.REPEAT_MODE_OFF && delegate.currentMediaItemIndex <= 0) {
            // 队列第一首没有上一首时从头播放，而不是静默无响应。
            delegate.seekTo(0L)
        } else {
            delegate.seekToPreviousMediaItem()
        }
    }
    override fun setVolume(volume: Float) { userVolume = volume.coerceIn(0f, 1f); if (ramp?.isActive != true) delegate.volume = userVolume }
    override fun getVolume(): Float = userVolume

    /** 是否正在做淡入/淡出（定时关闭或切歌渐变）；淡变期间音量暂时低于用户音量属正常。 */
    val isFading: Boolean get() = fadingOut || ramp?.isActive == true

    /**
     * 看门狗兜底：播放器正在出声（isPlaying）但实际音量停在 0/被压低时，取消残留淡入任务
     * 并把音量对齐用户音量。返回是否做了修复。
     */
    fun forceRestoreVolume(): Boolean {
        // 定时关闭淡出中不应把音量抬回去。
        if (fadingOut) return false
        if (ramp?.isActive == true) {
            ramp?.cancel()
            ramp = null
        }
        if (delegate.volume == userVolume) return false
        delegate.volume = userVolume
        return true
    }
    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady && delegate.playbackState == Player.STATE_IDLE && delegate.mediaItemCount > 0) {
            delegate.prepare()
        }
        val rampActive = ramp?.isActive == true
        if (requested == playWhenReady && (delegate.playWhenReady == playWhenReady || rampActive)) {
            // 重复 play 请求也做一次兜底：淡入已结束/被取消时不应把音量留在 0。
            if (playWhenReady && !rampActive) {
                delegate.volume = userVolume
            }
            return
        }
        requested = playWhenReady
        ramp?.cancel()
        ramp = null
        fadingOut = false
        val settings = store.state.value
        // 暂停必须立刻生效；只保留淡入。
        if (!settings.fade || !playWhenReady) {
            delegate.volume = userVolume
            delegate.playWhenReady = playWhenReady
            return
        }
        val initial = if (!delegate.playWhenReady) 0f else delegate.volume
        delegate.volume = initial
        delegate.playWhenReady = true
        val fadeMs = settings.fadeMs.coerceAtLeast(1)
        ramp = scope.launch {
            while (!delegate.isPlaying &&
                delegate.playWhenReady &&
                delegate.playbackState != Player.STATE_ENDED &&
                delegate.playbackState != Player.STATE_IDLE
            ) delay(16)
            if (!delegate.playWhenReady ||
                delegate.playbackState == Player.STATE_ENDED ||
                delegate.playbackState == Player.STATE_IDLE
            ) {
                delegate.volume = userVolume
                return@launch
            }
            val start = android.os.SystemClock.elapsedRealtime()
            while (true) {
                val fraction = ((android.os.SystemClock.elapsedRealtime() - start).toFloat() / fadeMs).coerceIn(0f, 1f)
                val eased = .5f - .5f * kotlin.math.cos(fraction * kotlin.math.PI.toFloat())
                delegate.volume = initial + (userVolume - initial) * eased
                if (fraction >= 1f) {
                    delegate.volume = userVolume
                    break
                }
                delay(16)
            }
        }
    }
}