package btm.m.auraplayer.playback

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/** 音频焦点与拔耳机暂停的统一策略：helper 播放器永不抢焦点，也不处理 noisy 广播。 */
internal data class AudioFocusPlan(
    val requestFocus: Boolean,
    val handleBecomingNoisy: Boolean,
)

internal fun audioFocusPlan(alwaysPlay: Boolean, helper: Boolean): AudioFocusPlan =
    AudioFocusPlan(
        requestFocus = !helper && !alwaysPlay,
        handleBecomingNoisy = !helper,
    )

/** 与系统输出路由一致的优先级，便于日志/性能面板确认实际出声设备。 */
internal fun selectPrimaryOutputType(types: List<Int>): Int {
    val priority = listOf(
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
    )
    return priority.firstOrNull { it in types } ?: types.firstOrNull() ?: AudioDeviceInfo.TYPE_UNKNOWN
}

/** 一行可落盘的音频输出/焦点自检，配合「诊断与导出」确认真机行为。 */
internal fun audioOutputAudit(context: Context, plan: AudioFocusPlan, helper: Boolean): String {
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    val outputs = runCatching { am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty().toList() }.getOrDefault(emptyList())
    val primary = selectPrimaryOutputType(outputs.map { it.type })
    val volume = runCatching { am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1 }.getOrDefault(-1)
    val maxVolume = runCatching {
        am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: -1
    }.getOrDefault(-1)
    return "role=${if (helper) "helper" else "main"} focus=${plan.requestFocus} noisy=${plan.handleBecomingNoisy} " +
        "route=$primary outputs=${outputs.size} volume=$volume/$maxVolume"
}
