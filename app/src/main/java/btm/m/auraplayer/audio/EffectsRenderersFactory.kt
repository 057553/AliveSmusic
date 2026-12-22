package btm.m.auraplayer.audio

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.*
import btm.m.auraplayer.audio.usb.UsbExclusiveAudioSink
import btm.m.auraplayer.auramix.AuraMixGainController
import btm.m.auraplayer.sing.AuraSingEngine

/**
 * 强制走 PCM 解码路径，即使外接/蓝牙设备声称支持硬件 Offload。
 *
 * 此前尝试关闭音效时协商硬件 Offload：部分机型 AudioManager 上报支持，但卸荷后的
 * AudioTrack 实际不排空、不推进播放头，表现为已拿到封面/时长却卡在 0 秒无声无进度，
 * 也不会触发播放错误或智能换源（播放头不走，歌词还会比可听声音超前）。Offload 到
 * 播放头之间的延迟也不可控。这里统一回退 PCM，保证位置上报和声音输出一致。
 */
@UnstableApi
class EffectsRenderersFactory(
    context: Context,
    private val store: EffectsStore,
    private val auraSing: AuraSingEngine? = null,
    private val auraMixGain: AuraMixGainController? = null,
    private val onUsbSinkCreated: (UsbExclusiveAudioSink) -> Unit = {},
    /**
     * 保守音频输出模式：只用于「同一首反复起播停滞、整条管线重建后仍卡住」时的兜底重建。
     * 退回最接近原生 media3 的配置（系统解码器优先、整数 16bit 输出、不经 AudioTrack 播放参数通道、
     * 系统默认的较大 AudioTrack 缓冲），排除自定义音频输出配置在该机型上的兼容问题。
     */
    private val safeMode: Boolean = false,
) : DefaultRenderersFactory(context) {
    init {
        setExtensionRendererMode(
            when {
                safeMode -> EXTENSION_RENDERER_MODE_ON
                store.state.value.decoderMode == AudioDecoderMode.FFMPEG_FIRST -> EXTENSION_RENDERER_MODE_PREFER
                store.state.value.decoderMode == AudioDecoderMode.SYSTEM_FIRST -> EXTENSION_RENDERER_MODE_ON
                else -> EXTENSION_RENDERER_MODE_OFF
            },
        )
    }

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink {
        // 浮点 AudioTrack 输出只在 24/32bit 高解析源上启用；部分机型 float 输出通道起播后不排空/不推进播放头，
        // 统一走整数 PCM（16bit）输出，与已验证稳定的参考实现保持一致。
        val defaultSink = if (safeMode) {
            DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(false)
                .setEnableAudioOutputPlaybackParameters(false)
                .build()
        } else {
            DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(false)
                .setEnableAudioOutputPlaybackParameters(true)
                .setAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context)
                    .setAudioTrackBufferSizeProvider(EffectsAudioBufferSizeProvider()).build())
                .build()
        }
        val usbSink = UsbExclusiveAudioSink(
            delegate = defaultSink,
            context = context,
            isExclusiveEnabled = { store.usbExclusiveEnabled },
            bufferMsProvider = { store.usbBufferDurationMs },
            lockFixedFormatProvider = { store.usbLockFixedFormatEnabled },
            usbVolumeProvider = { store.usbVolumeLevel },
            onStatusChanged = { status ->
                if (auraMixGain?.sideChannelsEnabled != false) store.updateUsbStatus(status)
            },
        )
        onUsbSinkCreated(usbSink)
        return ProcessingAudioSink(
            sink = usbSink,
            waveform = store.outputWaveform,
            auraSing = auraSing,
            smartStyle = { store.activeSmartStyle },
            trackGeneration = { store.trackGeneration },
            onSmartConfig = { store.liveSmartConfig = it },
            antiClipping = { store.antiClippingEnabled },
            mixGain = auraMixGain,
            config = { store.realtimeConfig },
            sideChannels = { auraMixGain?.sideChannelsEnabled != false },
        )
    }
}