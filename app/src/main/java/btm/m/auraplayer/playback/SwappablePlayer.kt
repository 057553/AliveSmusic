package btm.m.auraplayer.playback

import androidx.media3.common.Player
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 稳定播放器代理：MediaSession / FadingPlayer / 蓝牙歌词始终持有同一个 Player 实例，
 * 底层 ExoPlayer 需要重建（解码模式切换、音频输出故障恢复）时只替换转发目标，
 * 已注册的监听器自动迁移到新实例，客户端无需断开重连。
 */
internal class SwappablePlayer(initial: Player) {
    private val listeners = CopyOnWriteArrayList<Player.Listener>()
    @Volatile
    private var target: Player = initial

    val proxy: Player = Proxy.newProxyInstance(
        Player::class.java.classLoader,
        arrayOf(Player::class.java),
    ) { _, method, args ->
        when (method.name) {
            "addListener" -> {
                val listener = args?.firstOrNull() as? Player.Listener
                if (listener != null && !listeners.contains(listener)) {
                    listeners.add(listener)
                    target.addListener(listener)
                }
                null
            }
            "removeListener" -> {
                val listener = args?.firstOrNull() as? Player.Listener
                if (listener != null) {
                    listeners.remove(listener)
                    target.removeListener(listener)
                }
                null
            }
            "equals" -> args?.firstOrNull()?.let { it === proxy } ?: false
            "hashCode" -> System.identityHashCode(this)
            "toString" -> "SwappablePlayer(target=${target.javaClass.simpleName})"
            else -> try {
                if (args == null) method.invoke(target) else method.invoke(target, *args)
            } catch (e: InvocationTargetException) {
                throw e.targetException ?: e
            }
        }
    } as Player

    fun swap(newTarget: Player) {
        val previous = target
        val snapshot = listeners.toList()
        snapshot.forEach { runCatching { previous.removeListener(it) } }
        target = newTarget
        snapshot.forEach { runCatching { newTarget.addListener(it) } }
    }
}
