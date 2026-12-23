// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlin.math.roundToInt

/**
 * 进程内共享口径的媒体音量读取/写入状态。
 * 由 ContentObserver 在系统音量变化时刷新，替代旧版各滑块 300ms 一次的轮询。
 */
@Stable
internal class MediaVolumeController(
    private val manager: AudioManager?,
) {
    var systemFraction by mutableFloatStateOf(readFraction())
        private set

    /** 供仅关心刷新信号的调用方读取。 */
    var revision by mutableIntStateOf(0)
        private set

    val isVolumeFixed: Boolean get() = manager?.isVolumeFixed == true

    private fun readFraction(): Float {
        val audio = manager ?: return 0f
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return (audio.getStreamVolume(AudioManager.STREAM_MUSIC) / max.toFloat()).coerceIn(0f, 1f)
    }

    fun refresh() {
        val next = readFraction()
        if (next != systemFraction) systemFraction = next
        revision++
    }

    fun set(fraction: Float) {
        val audio = manager ?: return
        val safeMax = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val clamped = fraction.coerceIn(0f, 1f)
        if (!audio.isVolumeFixed) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (clamped * safeMax).roundToInt(), 0)
        }
        refresh()
    }

    fun step(increase: Boolean): Float {
        val audio = manager ?: return systemFraction
        val safeMax = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val next = stepMediaVolume(audio, safeMax, increase)
        refresh()
        return next
    }
}

@Composable
internal fun rememberMediaVolumeController(): MediaVolumeController {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val manager = remember(appContext) { appContext.getSystemService(AudioManager::class.java) }
    val controller = remember(manager) { MediaVolumeController(manager) }
    DisposableEffect(controller, appContext) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                controller.refresh()
            }
        }
        val resolver = appContext.contentResolver
        runCatching {
            // SettingsProvider 对音量键的写入通知挂在具体设置项 URI 上，带 descendants 的根 URI 一并监听。
            resolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
        }
        runCatching {
            resolver.registerContentObserver(Settings.System.getUriFor("volume_music"), false, observer)
        }
        onDispose {
            runCatching { resolver.unregisterContentObserver(observer) }
        }
    }
    return controller
}