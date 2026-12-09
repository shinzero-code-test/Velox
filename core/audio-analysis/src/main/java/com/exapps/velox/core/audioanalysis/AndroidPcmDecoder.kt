package com.exapps.velox.core.audioanalysis

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Phase 3 / Wave 3 / Round 2 — PCM decoder for the audio
 * analyzer. Decodes the audio track of a media file to 16-bit
 * signed mono PCM at 22 050 Hz, which is what the
 * [SilenceDetector] / [ChapterDetector] expect.
 *
 * Uses [MediaExtractor] + [MediaCodec] synchronously on the
 * calling thread (the analyzer's host coroutine hops to
 * `Dispatchers.Default` before calling this). Synchronous
 * MediaCodec is fine for the analyzer's use case — the file
 * is read once, processed, and the result discarded.
 *
 * The output is a `ShortArray` instead of `ByteArray` for
 * precision: the analyzers work in dBFS, which is computed
 * from sample values, and shorts map 1:1 to those values.
 *
 * Output-format handling follows the Android MediaCodec
 * reference ("Raw Audio Buffers"): raw audio buffers hold one
 * sample per channel in channel order (interleaved), each
 * sample being 16-bit signed or float in *native* byte order,
 * and float output is only possible when requested via
 * `KEY_PCM_ENCODING` at configure time — which this decoder
 * never does, so any non-PCM16 output is treated as a failed
 * decode rather than reinterpreted garbage. The channel
 * count / sample rate actually produced are read per buffer
 * via `getOutputFormat(index)` (and on
 * `INFO_OUTPUT_FORMAT_CHANGED`), channels are averaged down
 * to mono, and the cheaper decimation step is derived from
 * the *measured* output rate. The stamped
 * [DecodedAudio.sampleRate] stays the target rate because the
 * returned PCM has been normalised to mono at that rate.
 *
 * Decode length is capped at [MAX_DECODE_DURATION_MS] of mono
 * audio: the silence detector only consumes the first 60 s
 * (intro) and the last 30 s (outro, unreachable in a truncated
 * buffer and simply not found), while the chapter detector
 * scans the whole span it is given — so tracks longer than
 * the cap yield chapters for the decoded prefix only, instead
 * of materialising an unbounded buffer (a 2-hour podcast at
 * 22 050 Hz mono is ~317 MB of shorts before any copy).
 * A wall-clock deadline ([DECODE_DEADLINE_MS]) plus
 * cooperative cancellation checks bound the loop so a corrupt
 * file that never signals end-of-stream cannot spin forever.
 */
@Singleton
class AndroidPcmDecoder @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /**
     * @return Decoded PCM plus the sample rate and total
     *   duration in milliseconds. Returns null if the file
     *   has no decodable audio track (e.g. a malformed file),
     *   produces a non-PCM16 output encoding, or exceeds the
     *   decode deadline. Cancellation propagates.
     */
    suspend fun decode(
        uri: String,
        targetSampleRate: Int = TARGET_SAMPLE_RATE,
    ): DecodedAudio? = withContext(Dispatchers.Default) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            // MediaExtractor.setDataSource(String) accepts only a
            // file path or http(s) URL; content URIs (the library's
            // MediaStore form) require the Context+Uri overload.
            // Passing a content URI to the String overload made
            // analysis silently no-op for the whole local library.
            if (uri.startsWith(CONTENT_SCHEME)) {
                extractor.setDataSource(context, Uri.parse(uri), null)
            } else {
                extractor.setDataSource(uri)
            }

            val trackIndex = findAudioTrack(extractor)
            if (trackIndex < 0) return@withContext null
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val sourceSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return@withContext null
            val created = MediaCodec.createDecoderByType(mime)
            codec = created
            created.configure(format, null, null, 0)
            created.start()

            val pcm = decodeAll(extractor, created, targetSampleRate, sourceSampleRate)
                ?: return@withContext null

            DecodedAudio(
                pcm = pcm,
                sampleRate = targetSampleRate,
                durationMs = durationUs / 1000L,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "PCM decode failed", e)
            null
        } finally {
            // Exception-safe release on every path: the previous
            // code leaked the extractor on the mime==null early
            // return and the codec whenever configure/start/decode
            // threw after creation.
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return i
        }
        return -1
    }

    /** Channel count / sample rate / encoding a decoder buffer actually conforms to. */
    private data class OutputSpec(
        val channelCount: Int,
        val sampleRate: Int,
        val encoding: Int,
    )

    private fun outputSpec(format: MediaFormat, fallbackSampleRate: Int): OutputSpec {
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 1).coerceAtLeast(1)
        val measured = format.getInteger(MediaFormat.KEY_SAMPLE_RATE, fallbackSampleRate)
        val rate = if (measured > 0) measured else fallbackSampleRate
        val encoding = format.getInteger(
            MediaFormat.KEY_PCM_ENCODING,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        return OutputSpec(channelCount = channels, sampleRate = rate, encoding = encoding)
    }

    /**
     * Drains the codec into a growable array (no boxed `Short`
     * collection). Returns null when the decode must be abandoned
     * — deadline exceeded, missing input buffer, or a non-PCM16
     * output encoding — rather than presenting partial/garbled
     * PCM as a successful analysis. Reaching the duration cap is
     * *not* an abandonment: the decoded prefix is returned.
     */
    private suspend fun decodeAll(
        extractor: MediaExtractor,
        codec: MediaCodec,
        targetSampleRate: Int,
        sourceSampleRate: Int,
    ): ShortArray? {
        val maxSamples = (targetSampleRate.toLong() * (MAX_DECODE_DURATION_MS / 1000L))
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        var buffer = ShortArray(INITIAL_CAPACITY_SAMPLES)
        var size = 0

        fun appendMono(sample: Short) {
            if (size == buffer.size) {
                buffer = buffer.copyOf((buffer.size * 2).coerceAtMost(maxSamples))
            }
            buffer[size] = sample
            size++
        }

        val bufferInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        val deadlineNanos = System.nanoTime() + DECODE_DEADLINE_MS * 1_000_000L

        while (!outputDone) {
            currentCoroutineContext().ensureActive()
            if (System.nanoTime() - deadlineNanos > 0L) {
                Log.w(TAG, "PCM decode deadline exceeded; abandoning decode")
                return null
            }
            if (size >= maxSamples) break

            if (!inputDone) {
                val inputIndex = codec.dequeueInputBuffer(DECODE_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex) ?: return null
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)
                    if (sampleSize < 0) {
                        codec.queueInputBuffer(
                            inputIndex,
                            0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(
                            inputIndex,
                            0, sampleSize, extractor.sampleTime, 0,
                        )
                        extractor.advance()
                    }
                }
            }

            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, DECODE_TIMEOUT_US)
            when (outputIndex) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    // Subsequent buffers conform to the new format.
                    // Each data buffer below re-reads its own format
                    // via getOutputFormat(index), so nothing is due
                    // here beyond not mistaking this code for data.
                }

                else -> {
                    if (outputIndex >= 0) {
                        try {
                        val outputBuffer = codec.getOutputBuffer(outputIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            val spec = outputSpec(
                                codec.getOutputFormat(outputIndex),
                                sourceSampleRate,
                            )
                            if (spec.encoding != AudioFormat.ENCODING_PCM_16BIT) {
                                // Float/other encodings are only produced
                                // when requested at configure time (never
                                // here); reading them as int16 would be
                                // garbage, so abandon this decode.
                                Log.w(TAG, "Unsupported PCM output encoding ${spec.encoding}; abandoning decode")
                                return null
                            }
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            // Raw audio is interleaved PCM in native
                            // byte order (MediaCodec reference).
                            val shortBuffer = outputBuffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                            val frames = shortBuffer.remaining() / spec.channelCount
                            // Cheap decimation from the measured rate:
                            // pick every Nth mono frame. A proper
                            // resampler (windowed sinc) is out of scope;
                            // the analyzers only need the envelope.
                            val step = if (spec.sampleRate == targetSampleRate || targetSampleRate <= 0) {
                                1.0
                            } else {
                                spec.sampleRate.toDouble() / targetSampleRate.toDouble()
                            }
                            var framePos = 0.0
                            while (framePos < frames && size < maxSamples) {
                                val firstSample = framePos.toInt() * spec.channelCount
                                var sum = 0
                                for (channel in 0 until spec.channelCount) {
                                    sum += shortBuffer.get(firstSample + channel).toInt()
                                }
                                val mono = (sum / spec.channelCount)
                                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                    .toShort()
                                appendMono(mono)
                                framePos += step
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                }
            }
        }
        return buffer.copyOf(size)
    }

    private companion object {
        const val TARGET_SAMPLE_RATE = 22_050
        const val CONTENT_SCHEME = "content://"
        const val TAG = "VeloxAnalysis"

        /** Mono-at-target audio decoded per analysis before stopping (see class KDoc). */
        const val MAX_DECODE_DURATION_MS = 15 * 60 * 1_000L

        /** Wall-clock bound for one decode; the loop also checks cancellation each pass. */
        const val DECODE_DEADLINE_MS = 120_000L

        const val DECODE_TIMEOUT_US = 10_000L
        const val INITIAL_CAPACITY_SAMPLES = 8_192
    }
}

data class DecodedAudio(
    val pcm: ShortArray,
    val sampleRate: Int,
    val durationMs: Long,
) {
    fun toBytes(): ByteArray {
        val bytes = ByteArray(pcm.size * 2)
        val buffer = java.nio.ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in pcm) buffer.putShort(sample)
        return bytes
    }
}
