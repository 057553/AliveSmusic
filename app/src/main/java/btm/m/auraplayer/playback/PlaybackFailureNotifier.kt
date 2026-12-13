package btm.m.auraplayer.playback

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** 播放服务与界面之间的轻量错误通道：跳过提示用 Toast，无法继续时才弹窗。 */
internal data class PlaybackFailureEvent(val message: String, val fatal: Boolean)

internal object PlaybackFailureNotifier {
    private val mutableEvents = MutableSharedFlow<PlaybackFailureEvent>(extraBufferCapacity = 8)
    val events = mutableEvents.asSharedFlow()

    fun emit(event: PlaybackFailureEvent) {
        mutableEvents.tryEmit(event)
    }
}
