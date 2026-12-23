package btm.m.auraplayer.audio

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.*
import btm.m.auraplayer.auramix.AuraMixDiag
import btm.m.auraplayer.auramix.AuraMixGainController
import btm.m.auraplayer.data.PlayerAudioStats
import btm.m.auraplayer.sing.AuraSingEngine
import java.nio.ByteBuffer

@UnstableApi
internal class ProcessingAudioSink(
    sink: AudioSink,
    private val waveform: OutputWaveform? = null,
    private val auraSing: AuraSingEngine? = null,
    private val smartStyle: () -> SoundStyle? = { null },
    trackGeneration: () -> Long = { 0L },
    onSmartConfig: (DspConfig) -> Unit = {},
    private val antiClipping: () -> Boolean = { false },
    private val mixGain: AuraMixGainController? = null,
    private val config: () -> DspConfig,
    /** v86: false for a muted helper player so it does not touch shared waveform/AuraSing/smart state. */
    private val sideChannels: () -> Boolean = { true },
) : ForwardingAudioSink(sink) {
    // Process before DefaultAudioSink's format conversion, so 24/32-bit sources are not
    // needlessly reduced to 16-bit to enter Media3's integer-only processor chain.
    private val processor = AuraAudioProcessor(
        config,
        { if (sideChannels()) smartStyle() else null },
        trackGeneration,
        { cfg -> if (sideChannels()) onSmartConfig(cfg) },
        antiClipping,
        mixGain,
    )
    private var pendingInput: ByteBuffer? = null
    private var pendingOutput: ByteBuffer? = null
    private var singScratch: ByteBuffer? = null
    private var readPosition = 0
    private var startPosition = 0
    private var frameSize = 1
    private var chunkBytes = 1
    private var sampleRate = 1
    private var encoding = 0
    private var channels = 1
    private var chunkTimeUs = 0L
    /**
     * ExoPlayer 1.9 offsets every renderer timestamp by the period's renderer offset (the first
     * item of a playlist starts at 1_000_000_000_000 us, later items accumulate). The AuraMix fade
     * and overlap windows are item-local media times, so the processor must receive
     * `pts - streamOffsetUs` instead of the raw renderer timestamp.
     */
    private var streamOffsetUs = 0L
    private var configured = false
    private var directBufferPinned = false

    /**
     * 只接受 PCM：压缩格式必须经过解码器输出 PCM，不能把 AAC/MP3/FLAC 直接交给
     * DefaultAudioSink 走硬件 Offload。此前放开压缩格式以协商 Offload，但部分机型
     * 上报支持却不排空、不推进播放头（卡 0 秒无声无进度）；统一只放行 AUDIO_RAW，
     * Offload 协商也一律返回不支持，确保始终走 PCM 解码路径。
     */
    override fun getFormatSupport(format: Format): Int {
        if (format.sampleMimeType == MimeTypes.AUDIO_RAW) {
            return if (format.pcmEncoding in AuraAudioProcessor.encodings && format.channelCount in 1..32 && format.sampleRate in 8000..384000) {
                super.getFormatSupport(format)
            } else {
                AudioSink.SINK_FORMAT_UNSUPPORTED
            }
        }
        return AudioSink.SINK_FORMAT_UNSUPPORTED
    }

    override fun supportsFormat(format: Format): Boolean = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    /** 强制关闭硬件 Offload 协商：播放头与可听输出保持一致，也避免卡死不被判为播放异常。 */
    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
        AudioOffloadSupport.DEFAULT_UNSUPPORTED

    override fun setListener(listener: AudioSink.Listener) {
        val wrapped = object : AudioSink.Listener {
            override fun onPositionDiscontinuity() {
                btm.m.auraplayer.playback.PlaybackDiag.log("SINK", "positionDiscontinuity")
                listener.onPositionDiscontinuity()
            }
            override fun onPositionAdvancing(positionUs: Long) = listener.onPositionAdvancing(positionUs)
            override fun onUnderrun(bufferSize: Int, presentationTimeUs: Long, elapsedTimeUs: Long) {
                PlayerAudioStats.recordUnderrun(bufferSize, presentationTimeUs)
                btm.m.auraplayer.playback.PlaybackDiag.recordUnderrun()
                listener.onUnderrun(bufferSize, presentationTimeUs, elapsedTimeUs)
            }
            override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) =
                listener.onSkipSilenceEnabledChanged(skipSilenceEnabled)
            override fun onOffloadBufferEmptying() = listener.onOffloadBufferEmptying()
            override fun onOffloadBufferFull() = listener.onOffloadBufferFull()
            override fun onAudioSinkError(audioSinkError: Exception) {
                btm.m.auraplayer.playback.PlaybackDiag.recordAudioSinkError(audioSinkError.toString())
                listener.onAudioSinkError(audioSinkError)
            }
            override fun onAudioCapabilitiesChanged() = listener.onAudioCapabilitiesChanged()
            override fun onAudioTrackInitialized(trackConfig: AudioSink.AudioTrackConfig) {
                PlayerAudioStats.recordTrackInitialized(trackConfig.offload)
                btm.m.auraplayer.playback.PlaybackDiag.recordAudioTrackInitialized(
                    "enc=${trackConfig.encoding} sr=${trackConfig.sampleRate} chMask=${trackConfig.channelConfig} " +
                        "tunneling=${trackConfig.tunneling} offload=${trackConfig.offload} bufBytes=${trackConfig.bufferSize}",
                )
                listener.onAudioTrackInitialized(trackConfig)
            }
            override fun onAudioTrackReleased(trackConfig: AudioSink.AudioTrackConfig) {
                PlayerAudioStats.recordTrackReleased()
                btm.m.auraplayer.playback.PlaybackDiag.recordAudioTrackReleased()
                listener.onAudioTrackReleased(trackConfig)
            }
            override fun onSilenceSkipped() = listener.onSilenceSkipped()
            override fun onAudioSessionIdChanged(audioSessionId: Int) = listener.onAudioSessionIdChanged(audioSessionId)
        }
        super.setListener(wrapped)
    }
    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        try { processor.configure(AudioProcessor.AudioFormat(inputFormat)) }
        catch (error: AudioProcessor.UnhandledAudioFormatException) { throw AudioSink.ConfigurationException(error, inputFormat) }
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        frameSize = AudioProcessor.AudioFormat(inputFormat).bytesPerFrame
        sampleRate = inputFormat.sampleRate
        encoding = inputFormat.pcmEncoding
        channels = inputFormat.channelCount
        if (sideChannels()) waveform?.reset()
        chunkBytes = (sampleRate / 100).coerceAtLeast(1) * frameSize
        configured = true
        directBufferPinned = false
        pendingInput = null; pendingOutput = null
        btm.m.auraplayer.playback.PlaybackDiag.recordSinkConfigure(
            "enc=${inputFormat.pcmEncoding} sr=${inputFormat.sampleRate} ch=${inputFormat.channelCount} frame=$frameSize chunkBytes=$chunkBytes specBuf=$specifiedBufferSize passthrough=${runCatching { passthroughActive() }.getOrDefault(false)}",
        )
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
    }
    override fun handleDiscontinuity() {
        if (sideChannels()) auraSing?.onAudioSinkDiscontinuity()
        super.handleDiscontinuity()
    }

    /** Stream/period switch: a fade-out planned for the previous track must not touch the new one. */
    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        streamOffsetUs = if (outputStreamOffsetUs > 0L) outputStreamOffsetUs else 0L
        AuraMixDiag.log("sink stream offset=${streamOffsetUs}us")
        processor.onStreamChanged()
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        // 完全直通时避免把整段 PCM 再次按 10ms 切块、复制并走 AuraAudioProcessor 的旁路分支。
        if (directBufferPinned || (pendingInput == null && pendingOutput == null && passthroughActive())) {
            directBufferPinned = true
            val done = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            if (done) {
                directBufferPinned = false
                btm.m.auraplayer.playback.PlaybackDiag.recordWriteDone()
            } else {
                btm.m.auraplayer.playback.PlaybackDiag.recordBackpressure()
            }
            return done
        }
        if (pendingInput == null) {
            if (!buffer.hasRemaining()) return true
            require(buffer.remaining() % frameSize == 0) { "PCM_FRAME_ALIGNMENT" }
            pendingInput = buffer
            readPosition = buffer.position()
            startPosition = readPosition
        }
        check(pendingInput === buffer) { "AudioSink input changed before consumption" }
        while (readPosition < buffer.limit() || pendingOutput != null) {
            if (pendingOutput == null) {
                // Only process what AudioTrack is about to receive. A decoder may return seconds
                // of PCM in one buffer; pending backpressure must not freeze all of it to old EQ.
                val end = readPosition + minOf(chunkBytes, buffer.limit() - readPosition)
                val chunk = buffer.duplicate().apply { position(readPosition); limit(end) }
                chunkTimeUs = presentationTimeUs + (readPosition - startPosition).toLong() / frameSize * 1_000_000 / sampleRate
                val side = sideChannels()
                val inputForProcessor = if (side && auraSing != null && auraSing.isAudioMixingActive) {
                    val len = chunk.remaining()
                    var scratch = singScratch
                    if (scratch == null || scratch.capacity() < len) {
                        scratch = ByteBuffer.allocateDirect(len)
                        singScratch = scratch
                    }
                    scratch.clear()
                    scratch.put(chunk)
                    scratch.flip()
                    auraSing.processAudioChunk(scratch, chunkTimeUs, encoding, channels, sampleRate)
                    scratch
                } else {
                    if (side) auraSing?.processAudioChunk(chunk, chunkTimeUs, encoding, channels, sampleRate)
                    chunk
                }
                processor.setChunkPresentationTimeUs((chunkTimeUs - streamOffsetUs).coerceAtLeast(0L))
                processor.queueInput(inputForProcessor)
                pendingOutput = processor.output
                if (side) waveform?.offer(pendingOutput!!, encoding, channels, sampleRate)
                readPosition = end
            }
            // Preserve the same processed chunk and timestamp across partial AudioTrack writes.
            if (!super.handleBuffer(pendingOutput!!, chunkTimeUs, encodedAccessUnitCount)) {
                btm.m.auraplayer.playback.PlaybackDiag.recordBackpressure()
                return false
            }
            btm.m.auraplayer.playback.PlaybackDiag.recordWriteDone()
            pendingOutput = null
        }
        buffer.position(buffer.limit())
        pendingInput = null; pendingOutput = null
        return true
    }
    private fun passthroughActive(): Boolean {
        val cfg = config()
        val side = sideChannels()
        val w = waveform
        return cfg.bypass &&
            cfg.bands.all { kotlin.math.abs(it.gainDb) < 0.001 } &&
            !antiClipping() &&
            mixGain?.isActive != true &&
            (!side || (
                smartStyle() == null &&
                    (auraSing?.isAudioMixingActive != true) &&
                    w?.enabled != true && w?.spectrumEnabled != true && w?.levelEnabled != true
                ))
    }

    override fun flush() {
        btm.m.auraplayer.playback.PlaybackDiag.log("SINK", "flush (pendingInput=${pendingInput != null} pendingOutput=${pendingOutput != null} direct=$directBufferPinned)")
        directBufferPinned = false
        if (sideChannels()) {
            waveform?.reset()
            auraSing?.onAudioSinkFlush()
        }
        pendingInput = null; pendingOutput = null
        if (configured) processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        super.flush()
    }
    override fun reset() {
        btm.m.auraplayer.playback.PlaybackDiag.log("SINK", "reset")
        directBufferPinned = false
        if (sideChannels()) {
            waveform?.reset()
            auraSing?.onAudioSinkFlush()
        }
        pendingInput = null; pendingOutput = null; configured = false
        processor.reset(); super.reset()
    }
}
