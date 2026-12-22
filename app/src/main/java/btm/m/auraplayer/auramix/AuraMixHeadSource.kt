package btm.m.auraplayer.auramix

import android.content.Context
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.min

/**
 * Fills an [AuraMixHeadBuffer] with the head of the next track, silently.
 *
 * v80 replaces the v78 approach (a second ExoPlayer whose audio sink wrote into the buffer through
 * a custom `AudioOutputProvider`). That path depended on Media3 sink/format negotiation that could
 * never be verified on device and, when it failed, the transition silently degraded to a plain
 * fade-out — exactly the "current track gets quieter but the next one never appears" symptom.
 *
 * This source is deliberately dumb and self-contained:
 *  - a plain [MediaExtractor] + [MediaCodec] decode on one background thread;
 *  - no ExoPlayer, no AudioTrack, no audio focus, no wake lock, no media session, no notification;
 *  - no source-switching logic and no new resolve requests of its own: online items are read through
 *    the *same* [DataSource.Factory] the player uses (resolve + cache), local files directly;
 *  - all format conversion (PCM width, channel count, sample rate) happens here on the worker
 *    thread, so the audio thread only ever reads a ready, immutable PCM16 array.
 *
 * The buffer stops filling as soon as [neededFrames] frames are stored, after which nothing else
 * is ever written: the manager only arms an overlap mix against such a completed buffer.
 */
internal class AuraMixHeadSource(
    private val context: Context,
    private val dataSourceFactory: DataSource.Factory?,
    private val buffer: AuraMixHeadBuffer,
    private val neededFrames: Int,
) {
    private val cancelled = AtomicBoolean(false)
    private val warmCancelled = AtomicBoolean(false)
    private val warmStarted = AtomicBoolean(false)

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var warmThread: Thread? = null

    /**
     * v83: once the head is decoded, keep reading the same cached source a little further so the
     * main player's hand-off seek to `nextStart + overlap` is served from the disk cache instead
     * of waiting for a fresh network round trip (the "顿一下" at the switch).
     */
    fun cancelWarm() {
        warmCancelled.set(true)
        warmThread?.interrupt()
        warmThread = null
    }

    /** Starts the background decode. Call on the main thread; returns false when it cannot start. */
    fun start(item: MediaItem, startPositionMs: Long): Boolean {
        if (cancelled.get() || neededFrames <= 0) {
            AuraMixDiag.log("head source start rejected cancelled=${cancelled.get()} neededFrames=$neededFrames")
            return false
        }
        val uri = item.localConfiguration?.uri
        if (uri == null) {
            AuraMixDiag.log("head source start rejected: item has no uri mediaId=${item.mediaId.take(24)}")
            buffer.markFailed("item has no uri")
            return false
        }
        AuraMixDiag.log(
            "head source start scheme=${uri.scheme} host=${uri.host.orEmpty()} id=${uri.lastPathSegment.orEmpty().take(24)} " +
                "startMs=$startPositionMs need=${neededFrames}f dst=${buffer.sampleRate}Hz/${buffer.channels}ch remote=${isRemote(uri)}",
        )
        val thread = Thread({ run(uri, startPositionMs.coerceAtLeast(0L)) }, "aura-head-decode")
        thread.isDaemon = true
        thread.priority = Thread.NORM_PRIORITY - 1
        worker = thread
        return try {
            thread.start()
            true
        } catch (t: Throwable) {
            fail("thread start failed: ${t.javaClass.simpleName}")
            false
        }
    }

    /** Cancels the decode. Never blocks the caller; the worker releases everything in its `finally`. */
    fun release() {
        cancelled.set(true)
        worker?.interrupt()
        worker = null
    }

    private fun fail(reason: String) {
        AuraMixDiag.log("head source FAILED: $reason (frames=${buffer.frames}, need=$neededFrames)")
        buffer.markFailed(reason)
    }

    private fun run(uri: Uri, startPositionMs: Long) {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var mediaSource: MediaDataSource? = null
        var rangedSource: RangedMediaDataSource? = null
        val startedAtMs = android.os.SystemClock.elapsedRealtime()
        try {
            val ex = MediaExtractor()
            extractor = ex
            if (isRemote(uri)) {
                val factory = dataSourceFactory
                if (factory == null) {
                    fail("no data source for remote item")
                    return
                }
                val ranged = RangedMediaDataSource(factory, uri, cancelled)
                rangedSource = ranged
                mediaSource = ranged
                ex.setDataSource(ranged)
            } else {
                ex.setDataSource(context, uri, null)
            }
            val trackCount = ex.trackCount
            AuraMixDiag.log("extractor ready tracks=$trackCount elapsed=${android.os.SystemClock.elapsedRealtime() - startedAtMs}ms")

            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until trackCount) {
                val candidate = ex.getTrackFormat(i)
                if (candidate.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIndex = i
                    trackFormat = candidate
                    break
                }
            }
            val format = trackFormat
            if (trackIndex < 0 || format == null) {
                fail("no audio track (tracks=$trackCount)")
                return
            }
            val mime = format.getString(MediaFormat.KEY_MIME)
            if (mime.isNullOrBlank()) {
                fail("missing mime")
                return
            }
            val srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (srcRate !in 8_000..192_000 || srcChannels !in 1..8) {
                fail("unsupported format ${srcRate}Hz/${srcChannels}ch mime=$mime")
                return
            }
            var pcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                C.ENCODING_PCM_16BIT
            }
            AuraMixDiag.log(
                "track=$trackIndex mime=$mime src=${srcRate}Hz/${srcChannels}ch pcmEnc=$pcmEncoding durationUs=" +
                    runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(-1L),
            )

            val dstRate = buffer.sampleRate
            val dstChannels = buffer.channels
            val startUs = startPositionMs * 1_000L
            ex.selectTrack(trackIndex)
            if (startUs > 0L) ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val neededSrcFrames = (ceil(neededFrames.toDouble() * srcRate / dstRate).toLong() + 32L).toInt()
            var src = ShortArray(min(neededSrcFrames, 1 shl 20).coerceAtLeast(4_096) * srcChannels)
            var srcFrames = 0

            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            AuraMixDiag.log("decoder started mime=$mime needSrcFrames=$neededSrcFrames")
            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var outputEnded = false
            val deadlineMs = android.os.SystemClock.elapsedRealtime() + DECODE_TIMEOUT_MS
            while (!outputEnded && !cancelled.get() && srcFrames < neededSrcFrames &&
                android.os.SystemClock.elapsedRealtime() < deadlineMs
            ) {
                if (!inputEnded) {
                    val inputIndex = decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val input = decoder.getInputBuffer(inputIndex)
                        if (input == null) {
                            decoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            val sampleTime = ex.sampleTime
                            val size = if (sampleTime < 0L) -1 else ex.readSampleData(input, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEnded = true
                            } else {
                                decoder.queueInputBuffer(inputIndex, 0, size, sampleTime, 0)
                                ex.advance()
                            }
                        }
                    }
                }
                when (val outputIndex = decoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = decoder.outputFormat
                        if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    else -> if (outputIndex >= 0) {
                        val output = decoder.getOutputBuffer(outputIndex)
                        if (output != null && info.size > 0) {
                            val data = output.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                            data.position(info.offset).limit(info.offset + info.size)
                            // Seeking lands on an earlier sync frame: drop everything before the
                            // requested position so the head starts exactly at nextStart.
                            var skipFrames = 0L
                            if (startUs > 0L && info.presentationTimeUs >= 0L && info.presentationTimeUs < startUs) {
                                skipFrames = (startUs - info.presentationTimeUs) * srcRate / 1_000_000L
                            }
                            if (srcFrames + (data.remaining() / (bytesPerSample(pcmEncoding) * srcChannels)) > src.size / srcChannels) {
                                src = grow(src, srcFrames * srcChannels, neededSrcFrames * srcChannels)
                            }
                            srcFrames = appendPcm(data, pcmEncoding, srcChannels, skipFrames, src, srcFrames)
                        }
                        outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        decoder.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
            if (cancelled.get()) return
            val elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAtMs
            AuraMixDiag.log(
                "decode loop end srcFrames=$srcFrames/$neededSrcFrames inputEnded=$inputEnded outputEnded=$outputEnded " +
                    "cancelled=${cancelled.get()} elapsed=${elapsedMs}ms deadlineHit=${android.os.SystemClock.elapsedRealtime() >= deadlineMs}",
            )
            if (srcFrames <= 1) {
                fail("decoded nothing")
                return
            }
            val written = convert(src, srcFrames, srcRate, srcChannels, dstRate, dstChannels)
            AuraMixDiag.log(
                "convert done written=$written need=$neededFrames buffer=${buffer.frames}/${buffer.capacityFrames} " +
                    "src=${srcRate}Hz/${srcChannels}ch dst=${dstRate}Hz/${dstChannels}ch elapsed=${android.os.SystemClock.elapsedRealtime() - startedAtMs}ms",
            )
            val factory = dataSourceFactory
            val ranged = rangedSource
            if (isRemote(uri) && !cancelled.get() && factory != null && ranged != null) {
                val startPos = (ranged.warmStartPosition() - WARM_OVERLAP_BACK_BYTES).coerceAtLeast(0L)
                startWarm(factory, uri, startPos)
            }
        } catch (t: Throwable) {
            if (!cancelled.get()) {
                fail("${t.javaClass.simpleName}: ${t.message.orEmpty().take(160)}")
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor?.release() }
            runCatching { mediaSource?.close() }
            buffer.markClosed()
            if (cancelled.get()) {
                AuraMixDiag.log("head source cancelled frames=${buffer.frames} need=$neededFrames")
            }
        }
    }

    /** Starts the background cache warm-up. Never throws; a failure only means a slower hand-off. */
    private fun startWarm(factory: DataSource.Factory, uri: Uri, startPosition: Long) {
        if (warmCancelled.get() || !warmStarted.compareAndSet(false, true)) return
        val thread = Thread({ warmRun(factory, uri, startPosition) }, "aura-head-warm")
        thread.isDaemon = true
        thread.priority = Thread.NORM_PRIORITY - 2
        warmThread = thread
        try {
            thread.start()
        } catch (t: Throwable) {
            AuraMixDiag.log("cache warm start failed: ${t.javaClass.simpleName}")
        }
    }

    /**
     * Reads forward from the cached source through the same DataSource.Factory the main player
     * uses, so all bytes after the decoded head land in the shared audio cache under the same key.
     */
    private fun warmRun(factory: DataSource.Factory, uri: Uri, startPosition: Long) {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        var source: DataSource? = null
        var total = 0L
        var pos = startPosition
        AuraMixDiag.log(
            "cache warm start at=$startPosition budget=${WARM_EXTRA_BYTES}B/${WARM_TIME_BUDGET_MS}ms uri=${uri.scheme}://${uri.host.orEmpty()}",
        )
        try {
            val created = factory.createDataSource()
            source = created
            created.open(DataSpec.Builder().setUri(uri).setPosition(startPosition).build())
            val buf = ByteArray(WARM_BUFFER_BYTES)
            while (!warmCancelled.get() && total < WARM_EXTRA_BYTES) {
                if (android.os.SystemClock.elapsedRealtime() - startedAt > WARM_TIME_BUDGET_MS) break
                val want = min(buf.size.toLong(), WARM_EXTRA_BYTES - total).toInt()
                val read = try {
                    created.read(buf, 0, want)
                } catch (t: Throwable) {
                    AuraMixDiag.log("cache warm read failed at $pos: ${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}")
                    break
                }
                if (read <= 0) {
                    AuraMixDiag.log("cache warm EOF at $pos")
                    break
                }
                total += read
                pos += read
            }
        } catch (t: Throwable) {
            AuraMixDiag.log(
                "cache warm open failed at $startPosition: ${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}",
            )
        } finally {
            runCatching { source?.close() }
            AuraMixDiag.log(
                "cache warm done bytes=$total endPos=$pos elapsed=${android.os.SystemClock.elapsedRealtime() - startedAt}ms " +
                    "cancelled=${warmCancelled.get()}",
            )
        }
    }

    /** Resamples/maps the decoded source frames into the buffer at the main stream's format. */
    private fun convert(
        src: ShortArray,
        srcFrames: Int,
        srcRate: Int,
        srcChannels: Int,
        dstRate: Int,
        dstChannels: Int,
    ): Int {
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val available = ((srcFrames - 1) / ratio).toInt().coerceAtLeast(0)
        val target = min(neededFrames, available)
        if (target <= 0) {
            AuraMixDiag.log("convert skipped: available=$available frames target=$target srcFrames=$srcFrames ratio=$ratio")
            return 0
        }
        val chunkFrames = 2_048
        val chunk = ByteBuffer.allocate(chunkFrames * dstChannels * 2).order(ByteOrder.LITTLE_ENDIAN)
        var position = 0.0
        var written = 0
        while (written < target && !cancelled.get()) {
            chunk.clear()
            var inChunk = 0
            while (inChunk < chunkFrames && written < target) {
                val index = position.toInt()
                val frac = position - index
                val base0 = index * srcChannels
                val base1 = min(index + 1, srcFrames - 1) * srcChannels
                for (ch in 0 until dstChannels) {
                    val s0 = mapChannel(src, base0, srcChannels, ch, dstChannels)
                    val s1 = mapChannel(src, base1, srcChannels, ch, dstChannels)
                    val value = s0 + (s1 - s0) * frac
                    chunk.putShort(value.toInt().coerceIn(-32_768, 32_767).toShort())
                }
                position += ratio
                written++
                inChunk++
            }
            chunk.flip()
            if (!buffer.append(chunk)) break
        }
        return written
    }

    private fun mapChannel(src: ShortArray, base: Int, srcChannels: Int, ch: Int, dstChannels: Int): Double {
        if (dstChannels == srcChannels) return src[base + ch].toDouble()
        if (dstChannels == 1) {
            var sum = 0.0
            for (i in 0 until srcChannels) sum += src[base + i]
            return sum / srcChannels
        }
        if (srcChannels == 1) return src[base].toDouble()
        return src[base + min(ch, srcChannels - 1)].toDouble()
    }

    private fun appendPcm(
        data: ByteBuffer,
        encoding: Int,
        channels: Int,
        skipFrames: Long,
        dst: ShortArray,
        dstFrames: Int,
    ): Int {
        val bytes = bytesPerSample(encoding)
        val frameBytes = bytes * channels
        val availableFrames = data.remaining() / frameBytes
        if (availableFrames <= 0) return dstFrames
        val skip = skipFrames.coerceIn(0L, availableFrames.toLong()).toInt()
        if (skip > 0) data.position(data.position() + skip * frameBytes)
        var frames = dstFrames
        var index = frames * channels
        val capacity = dst.size / channels
        while (data.remaining() >= frameBytes && frames < capacity) {
            for (ch in 0 until channels) {
                dst[index++] = when (encoding) {
                    C.ENCODING_PCM_8BIT -> (((data.get().toInt() and 255) - 128) * 256).toShort()
                    C.ENCODING_PCM_16BIT -> data.short
                    C.ENCODING_PCM_24BIT -> {
                        val b0 = data.get().toInt() and 255
                        val b1 = data.get().toInt() and 255
                        val b2 = data.get().toInt()
                        ((b0 or (b1 shl 8) or (b2 shl 16)) shr 8).toShort()
                    }
                    else -> {
                        val value = data.float
                        if (value.isFinite()) (value * 32_767f).toInt().coerceIn(-32_768, 32_767).toShort() else 0
                    }
                }
            }
            frames++
        }
        return frames
    }

    private fun grow(src: ShortArray, usedShorts: Int, wantedShorts: Int): ShortArray {
        val size = maxOf(src.size * 2, wantedShorts, usedShorts + 4_096)
        val out = ShortArray(size)
        System.arraycopy(src, 0, out, 0, min(src.size, usedShorts))
        return out
    }

    private fun isRemote(uri: Uri): Boolean =
        uri.scheme == "aura" || uri.scheme == "http" || uri.scheme == "https"

    private fun bytesPerSample(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_8BIT -> 1
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        else -> 4
    }

    /**
     * Random-access view of a remote item through the player's own data source (resolve + cache).
     *
     * Reading only a byte prefix would break containers whose index sits at the end of the file
     * (non-faststart MP4/M4A), so MediaExtractor gets real random access: forward reads keep the
     * open connection, anything else reopens a ranged request, and recently read blocks are kept so
     * the small back-and-forth of container parsing does not hit the network again.
     */
    private class RangedMediaDataSource(
        private val factory: DataSource.Factory,
        private val uri: Uri,
        private val cancelled: AtomicBoolean,
    ) : MediaDataSource() {
        private val blocks = object : LinkedHashMap<Long, ByteArray>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
                size > MAX_CACHED_BLOCKS
        }
        private var source: DataSource? = null
        private var sourcePos = -1L
        /** End of the last byte range actually read from the source (connection cursor). */
        private var lastReadPos = 0L
        /** Total byte length when the upstream/content-length is known, otherwise -1 (unknown). */
        private var totalLength: Long = C.LENGTH_UNSET.toLong()
        /** First observed end-of-input position when the length is unknown (-1 until observed). */
        private var eofAt = -1L
        private var sizeProbed = false
        private var opens = 0
        private var fetched = 0L
        private var firstBlockLogged = false

        override fun getSize(): Long {
            if (!sizeProbed) {
                sizeProbed = true
                if (totalLength == C.LENGTH_UNSET.toLong()) openAt(0L)
                AuraMixDiag.log("remote getSize=$totalLength (unknown=${totalLength < 0L})")
            }
            return totalLength
        }

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size <= 0) return 0
            if (position < 0L || cancelled.get()) return -1
            if (totalLength >= 0L && position >= totalLength) return -1
            if (eofAt >= 0L && position >= eofAt) return -1
            var copied = 0
            var pos = position
            while (copied < size) {
                if (totalLength >= 0L && pos >= totalLength) break
                if (eofAt >= 0L && pos >= eofAt) break
                val blockIndex = pos / BLOCK_BYTES
                val blockOffset = (pos % BLOCK_BYTES).toInt()
                var block = blocks[blockIndex]
                if (block == null) block = fetchBlock(blockIndex) ?: break
                val available = block.size - blockOffset
                if (available <= 0) break
                val count = min(available, size - copied)
                System.arraycopy(block, blockOffset, buffer, offset + copied, count)
                copied += count
                pos += count
            }
            return if (copied == 0) -1 else copied
        }

        override fun close() {
            closeSource()
            blocks.clear()
        }

        /** Roughly where the container read cursor stopped, used as the warm-up start point. */
        fun warmStartPosition(): Long = if (lastReadPos > 0L) lastReadPos else fetched

        private fun fetchBlock(blockIndex: Long): ByteArray? {
            if (fetched > MAX_FETCH_BYTES) {
                if (!firstBlockLogged) AuraMixDiag.log("remote fetch budget exhausted (${MAX_FETCH_BYTES}B)")
                return null
            }
            val start = blockIndex * BLOCK_BYTES
            val total = totalLength
            if (total >= 0L && start >= total) return null
            val eof = eofAt
            if (eof >= 0L && start >= eof) return null
            val want = if (total >= 0L) min(BLOCK_BYTES, total - start).toInt() else BLOCK_BYTES.toInt()
            val out = ByteArray(want)
            var filled = 0
            while (filled < want && !cancelled.get()) {
                val readPos = start + filled
                val knownEof = eofAt
                if (knownEof >= 0L && readPos >= knownEof) break
                if (source == null || sourcePos != readPos) {
                    if (!openAt(readPos)) break
                }
                val read = try {
                    source?.read(out, filled, want - filled) ?: C.RESULT_END_OF_INPUT
                } catch (t: Throwable) {
                    AuraMixDiag.log(
                        "remote read failed at $readPos: ${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}",
                    )
                    closeSource()
                    break
                }
                if (read == C.RESULT_END_OF_INPUT || read <= 0) {
                    // Unknown-length sources end here: remember the real EOF so MediaExtractor's
                    // repeated probes at the tail do not reopen the network each time.
                    if (eofAt < 0L || readPos < eofAt) eofAt = readPos
                    AuraMixDiag.log("remote EOF at $readPos (totalKnown=${totalLength >= 0L})")
                    break
                }
                filled += read
                sourcePos += read
                fetched += read
                lastReadPos = sourcePos
            }
            if (filled == 0) return null
            if (!firstBlockLogged) {
                firstBlockLogged = true
                AuraMixDiag.log("remote first block ok at $start bytes=$filled/$want fetched=$fetched")
            }
            return if (filled == want) out else out.copyOf(filled)
        }

        private fun openAt(position: Long): Boolean {
            closeSource()
            if (cancelled.get()) return false
            return try {
                val created = factory.createDataSource()
                val length = created.open(
                    DataSpec.Builder()
                        .setUri(uri)
                        .setPosition(position)
                        .build(),
                )
                source = created
                sourcePos = position
                opens++
                if (totalLength == C.LENGTH_UNSET.toLong() && length != C.LENGTH_UNSET.toLong() && length >= 0L) {
                    totalLength = position + length
                }
                true
            } catch (t: Throwable) {
                AuraMixDiag.log(
                    "remote open failed at $position (open #$opens fetched=$fetched): ${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}",
                )
                source = null
                sourcePos = -1L
                false
            }
        }

        private fun closeSource() {
            val open = source ?: return
            source = null
            sourcePos = -1L
            runCatching { open.close() }
        }
    }

    private companion object {
        const val DEQUEUE_TIMEOUT_US = 10_000L
        /** The worker never outlives this, even if the codec stalls without ever signalling EOS. */
        const val DECODE_TIMEOUT_MS = 20_000L
        const val BLOCK_BYTES = 64L * 1024L
        const val MAX_CACHED_BLOCKS = 24
        /** Hard cap on bytes pulled for one head, so a broken container can never run away. */
        const val MAX_FETCH_BYTES = 8L * 1024L * 1024L
        /** v83 cache warm-up: extra bytes cached after the head so the hand-off seek hits disk. */
        const val WARM_EXTRA_BYTES = 3L * 1024L * 1024L
        const val WARM_TIME_BUDGET_MS = 6_000L
        const val WARM_BUFFER_BYTES = 32 * 1024
        /** Re-read a little before the cursor so the cached range never leaves a hole at the seam. */
        const val WARM_OVERLAP_BACK_BYTES = 512L * 1024L
    }
}
