package com.videoeditor.core.media


import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt


data class AudioBusState(
    val trackId: String,
    val gainDb: Float = 0f,
    val pan: Float = 0f,               // -1.0 (Full Left) .. +1.0 (Full Right)
    val muted: Boolean = false,
    val solo: Boolean = false,
    val fadeInMs: Long = 0L,
    val fadeOutMs: Long = 0L,
    val duckingAmount: Float = 0f,     // 0.0 .. 1.0 auto-duck when voiceover track active
    val peakLevelLeft: Float = 0f,
    val peakLevelRight: Float = 0f
)


data class DecodedAudioClip(
    val clipId: String,
    val trackId: String,
    val sampleRate: Int,
    val channelCount: Int,
    val pcmFloatInterleaved: FloatArray
)


/**
 * Decodes compressed AAC/MP3/WAV audio tracks via MediaExtractor + MediaCodec into
 * normalized 48 kHz stereo float32 PCM buffers for sample-accurate timeline mixing & export.
 */
object AudioTrackDecoder {
    fun decodeFileToFloatPcm(
        audioFile: File,
        targetSampleRate: Int = 48_000,
        targetChannels: Int = 2
    ): Pair<Int, FloatArray> {
        val extractor = MediaExtractor()
        extractor.setDataSource(audioFile.absolutePath)
        var audioTrackIndex = -1
        var inputFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                audioTrackIndex = i
                inputFormat = fmt
                break
            }
        }
        require(audioTrackIndex >= 0 && inputFormat != null) {
            "No audio track found in ${audioFile.name}"
        }


        extractor.selectTrack(audioTrackIndex)
        val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!
        val srcSampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val srcChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)


        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(inputFormat, null, null, 0)
        codec.start()


        val chunks = ArrayList<FloatArray>()
        var totalSamples = 0
        val bufferInfo = MediaCodec.BufferInfo()
        var sawInputEos = false
        var sawOutputEos = false


        try {
            while (!sawOutputEos) {
                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }


                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        val shortBuf = outBuf.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val count = shortBuf.remaining()
                        val floatChunk = FloatArray(count)
                        for (i in 0 until count) {
                            floatChunk[i] = shortBuf.get(i) / 32768f
                        }
                        chunks.add(floatChunk)
                        totalSamples += count
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutputEos = true
                    }
                }
            }
        } finally {
            codec.stop()
            codec.release()
            extractor.release()
        }


        val rawInterleaved = FloatArray(totalSamples)
        var offset = 0
        for (chunk in chunks) {
            System.arraycopy(chunk, 0, rawInterleaved, offset, chunk.size)
            offset += chunk.size
        }


        val resampledStereo = resampleAndUpmixToStereo(
            input = rawInterleaved,
            srcRate = srcSampleRate,
            srcChannels = srcChannels,
            dstRate = targetSampleRate,
            dstChannels = targetChannels
        )
        return targetSampleRate to resampledStereo
    }


    private fun resampleAndUpmixToStereo(
        input: FloatArray,
        srcRate: Int,
        srcChannels: Int,
        dstRate: Int,
        dstChannels: Int
    ): FloatArray {
        val srcFrames = input.size / max(1, srcChannels)
        if (srcFrames == 0) return FloatArray(0)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val dstFrames = (srcFrames / ratio).toInt()
        val out = FloatArray(dstFrames * dstChannels)


        for (df in 0 until dstFrames) {
            val srcPos = df * ratio
            val idx0 = srcPos.toInt().coerceIn(0, srcFrames - 1)
            val idx1 = (idx0 + 1).coerceIn(0, srcFrames - 1)
            val frac = (srcPos - idx0).toFloat()


            val l0 = input[idx0 * srcChannels]
            val l1 = input[idx1 * srcChannels]
            val left = l0 + (l1 - l0) * frac


            val right = if (srcChannels >= 2) {
                val r0 = input[idx0 * srcChannels + 1]
                val r1 = input[idx1 * srcChannels + 1]
                r0 + (r1 - r0) * frac
            } else {
                left
            }


            if (dstChannels == 2) {
                out[df * 2] = left
                out[df * 2 + 1] = right
            } else {
                out[df] = (left + right) * 0.5f
            }
        }
        return out
    }
}


/**
 * Real-time & offline multi-track float32 PCM audio mixer supporting:
 * - Solo / Mute bus routing
 * - dB gain staging & constant-power stereo panning
 * - Linear/S-curve clip fade-in & fade-out envelopes
 * - Automatic voiceover sidechain ducking
 * - Peak level metering & soft-knee master limiter
 */
class MultiTrackAudioMixer(
    val sampleRate: Int = 48_000,
    val channelCount: Int = 2
) {
    private val _busStates = MutableStateFlow<Map<String, AudioBusState>>(emptyMap())
    val busStates: StateFlow<Map<String, AudioBusState>> = _busStates.asStateFlow()


    private val audioTrack: AudioTrack by lazy {
        val channelMask = if (channelCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_FLOAT)
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuf * 2, sampleRate * channelCount * 4 / 10))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }


    fun upsertBus(state: AudioBusState) {
        _busStates.value = _busStates.value + (state.trackId to state)
    }


    fun setTrackGainDb(trackId: String, gainDb: Float) {
        val cur = _busStates.value[trackId] ?: AudioBusState(trackId)
        upsertBus(cur.copy(gainDb = gainDb.coerceIn(-60f, 18f)))
    }


    fun setTrackPan(trackId: String, pan: Float) {
        val cur = _busStates.value[trackId] ?: AudioBusState(trackId)
        upsertBus(cur.copy(pan = pan.coerceIn(-1f, 1f)))
    }


    fun toggleMute(trackId: String) {
        val cur = _busStates.value[trackId] ?: AudioBusState(trackId)
        upsertBus(cur.copy(muted = !cur.muted))
    }


    fun toggleSolo(trackId: String) {
        val cur = _busStates.value[trackId] ?: AudioBusState(trackId)
        upsertBus(cur.copy(solo = !cur.solo))
    }


    /**
     * Computes clip envelope gain (fade-in / fade-out) for a sample at offsetMs inside a clip of clipDurationMs.
     */
    fun computeFadeEnvelope(
        offsetMs: Long,
        clipDurationMs: Long,
        fadeInMs: Long,
        fadeOutMs: Long
    ): Float {
        var env = 1f
        if (fadeInMs > 0L && offsetMs < fadeInMs) {
            env *= (offsetMs.toFloat() / fadeInMs.toFloat()).coerceIn(0f, 1f)
        }
        val remainingMs = clipDurationMs - offsetMs
        if (fadeOutMs > 0L && remainingMs < fadeOutMs) {
            env *= (remainingMs.toFloat() / fadeOutMs.toFloat()).coerceIn(0f, 1f)
        }
        return env
    }


    /**
     * Mixes active track float32 PCM buffers with solo/mute, dB gain, constant-power stereo panning,
     * optional sidechain voice ducking, peak metering, and soft-knee master limiting.
     */
    fun mixFrameBlock(
        trackBuffers: Map<String, FloatArray>,
        frameCount: Int,
        voiceoverTrackId: String? = null
    ): FloatArray {
        val samples = frameCount * channelCount
        val masterOut = FloatArray(samples)
        val states = _busStates.value
        val anySolo = states.values.any { it.solo }


        // Detect RMS energy on voiceover bus if configured for auto-ducking
        var voiceActiveFactor = 0f
        if (voiceoverTrackId != null) {
            val voPcm = trackBuffers[voiceoverTrackId]
            if (voPcm != null && voPcm.isNotEmpty()) {
                var sumSq = 0.0
                val n = min(voPcm.size, samples)
                for (i in 0 until n) {
                    val v = voPcm[i].toDouble()
                    sumSq += v * v
                }
                val rms = sqrt(sumSq / max(1, n)).toFloat()
                voiceActiveFactor = ((rms - 0.015f) / 0.08f).coerceIn(0f, 1f)
            }
        }


        val updatedStates = states.toMutableMap()


        for ((trackId, pcm) in trackBuffers) {
            val bus = states[trackId] ?: AudioBusState(trackId)
            if (bus.muted || (anySolo && !bus.solo)) {
                updatedStates[trackId] = bus.copy(peakLevelLeft = 0f, peakLevelRight = 0f)
                continue
            }


            val duckAttenuation = if (trackId != voiceoverTrackId && bus.duckingAmount > 0f) {
                1f - (bus.duckingAmount * voiceActiveFactor).coerceIn(0f, 0.85f)
            } else {
                1f
            }


            val linearGain = 10f.pow(bus.gainDb / 20f) * duckAttenuation
            // Constant-power stereo pan law
            val angle = ((bus.pan + 1f) * 0.25f * PI).toFloat()
            val leftGain = linearGain * cos(angle) * 1.4142135f
            val rightGain = linearGain * sin(angle) * 1.4142135f


            val limit = min(pcm.size, samples)
            var peakL = 0f
            var peakR = 0f
            var i = 0
            while (i < limit) {
                if (channelCount == 2 && i + 1 < limit) {
                    val l = pcm[i] * leftGain
                    val r = pcm[i + 1] * rightGain
                    masterOut[i] += l
                    masterOut[i + 1] += r
                    peakL = max(peakL, abs(l))
                    peakR = max(peakR, abs(r))
                    i += 2
                } else {
                    val m = pcm[i] * linearGain
                    masterOut[i] += m
                    peakL = max(peakL, abs(m))
                    peakR = peakL
                    i += 1
                }
            }
            updatedStates[trackId] = bus.copy(
                peakLevelLeft = peakL.coerceIn(0f, 1.5f),
                peakLevelRight = peakR.coerceIn(0f, 1.5f)
            )
        }


        _busStates.value = updatedStates


        // Soft-knee hyperbolic master limiter to prevent digital clipping
        for (i in masterOut.indices) {
            val s = masterOut[i]
            masterOut[i] = when {
                s > 0.92f -> 0.92f + 0.08f * ((s - 0.92f) / (1f + abs(s - 0.92f)))
                s < -0.92f -> -0.92f - 0.08f * ((-s - 0.92f) / (1f + abs(-s - 0.92f)))
                else -> s
            }
        }
        return masterOut
    }


    fun startPlayback() {
        if (audioTrack.playState != AudioTrack.PLAYSTATE_PLAYING) audioTrack.play()
    }


    fun writeMasterPcm(buffer: FloatArray) {
        audioTrack.write(buffer, 0, buffer.size, AudioTrack.WRITE_BLOCKING)
    }


    fun pausePlayback() {
        if (audioTrack.playState == AudioTrack.PLAYSTATE_PLAYING) audioTrack.pause()
    }


    fun release() {
        if (audioTrack.playState == AudioTrack.PLAYSTATE_PLAYING) audioTrack.stop()
        audioTrack.release()
    }
}