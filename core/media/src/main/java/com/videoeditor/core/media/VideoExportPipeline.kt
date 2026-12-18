package com.videoeditor.core.media


import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import com.videoeditor.core.render.GlRenderEngine
import com.videoeditor.core.render.LayerRenderParams
import com.videoeditor.core.render.VideoEffectPreset
import com.videoeditor.core.storage.ClipSpec
import com.videoeditor.core.storage.ProjectManifest
import com.videoeditor.core.storage.ProjectWorkspace
import com.videoeditor.core.storage.TrackKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min


data class ClipRenderStyle(
    val opacity: Float = 1f,
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val temperature: Float = 0f,
    val vignette: Float = 0f,
    val effectPreset: VideoEffectPreset = VideoEffectPreset.NONE,
    val effectIntensity: Float = 1f
)


/**
 * Hardware-accelerated MP4 exporter using MediaCodec (H.264/AVC + AAC-LC) + MediaMuxer
 * driven frame-by-frame through GlRenderEngine and MultiTrackAudioMixer.
 */
class VideoExportPipeline(
    private val renderEngine: GlRenderEngine,
    private val audioMixer: MultiTrackAudioMixer
) {
    suspend fun exportProjectToMp4(
        workspace: ProjectWorkspace,
        manifest: ProjectManifest,
        clipStyles: Map<String, ClipRenderStyle> = emptyMap(),
        outputFileName: String = "export_${System.currentTimeMillis()}.mp4",
        onProgress: (Float) -> Unit = {}
    ): File = withContext(Dispatchers.Default) {
        val outputFile = File(workspace.exportsDir, outputFileName)
        val totalDurationMs = computeTimelineDurationMs(manifest).coerceAtLeast(1000L)
        val fps = manifest.fps.coerceIn(24, 60)
        val frameDurationUs = 1_000_000L / fps
        val totalFrames = ((totalDurationMs * fps) / 1000L).toInt().coerceAtLeast(1)


        // 1. Configure Video Encoder (H.264 High Profile -> Surface input)
        val videoFormat = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC, manifest.width, manifest.height
        ).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 12_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        videoEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encoderInputSurface: Surface = videoEncoder.createInputSurface()
        renderEngine.attachEncoderSurface(encoderInputSurface)
        videoEncoder.start()


        // 2. Configure Audio Encoder (AAC-LC 48kHz Stereo 192kbps)
        val sampleRate = audioMixer.sampleRate
        val channels = audioMixer.channelCount
        val audioFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        audioEncoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        audioEncoder.start()


        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var videoTrackIndex = -1
        var audioTrackIndex = -1
        var muxerStarted = false


        // Pre-decode audio assets into float32 PCM for deterministic mixing
        val decodedAssets = mutableMapOf<String, FloatArray>()
        for (asset in manifest.mediaAssets) {
            val f = File(workspace.rootDir, asset.relativePath)
            if (f.exists()) {
                runCatching {
                    val (_, pcm) = AudioTrackDecoder.decodeFileToFloatPcm(f, sampleRate, channels)
                    decodedAssets[asset.assetId] = pcm
                }
            }
        }


        val videoBufferInfo = MediaCodec.BufferInfo()
        val audioBufferInfo = MediaCodec.BufferInfo()


        try {
            // Render & encode video frames
            for (frameIdx in 0 until totalFrames) {
                val ptsUs = frameIdx * frameDurationUs
                val timelineMs = ptsUs / 1000L


                val activeLayers = buildActiveLayersAt(manifest, timelineMs, clipStyles)
                renderEngine.renderFrame(
                    layers = activeLayers,
                    presentationTimeNs = ptsUs * 1000L,
                    viewportWidth = manifest.width,
                    viewportHeight = manifest.height,
                    renderToEncoder = true
                )


                drainEncoder(
                    encoder = videoEncoder,
                    bufferInfo = videoBufferInfo,
                    endOfStream = false,
                    onFormatChanged = { fmt ->
                        if (videoTrackIndex == -1) {
                            videoTrackIndex = muxer.addTrack(fmt)
                            if (videoTrackIndex != -1 && audioTrackIndex != -1 && !muxerStarted) {
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                    },
                    onSampleEncoded = { buf, info ->
                        if (muxerStarted && videoTrackIndex != -1) {
                            muxer.writeSampleData(videoTrackIndex, buf, info)
                        }
                    }
                )
                onProgress((frameIdx.toFloat() / totalFrames.toFloat()) * 0.8f)
            }


            videoEncoder.signalEndOfInputStream()
            drainEncoder(
                encoder = videoEncoder,
                bufferInfo = videoBufferInfo,
                endOfStream = true,
                onFormatChanged = { fmt ->
                    if (videoTrackIndex == -1) videoTrackIndex = muxer.addTrack(fmt)
                    if (videoTrackIndex != -1 && audioTrackIndex != -1 && !muxerStarted) {
                        muxer.start(); muxerStarted = true
                    }
                },
                onSampleEncoded = { buf, info ->
                    if (muxerStarted && videoTrackIndex != -1) muxer.writeSampleData(videoTrackIndex, buf, info)
                }
            )


            // Mix & encode full timeline audio in 1024-sample AAC frames
            val framesPerBlock = 1024
            val totalAudioFrames = ((totalDurationMs * sampleRate) / 1000L).toInt()
            var currentAudioFrame = 0


            while (currentAudioFrame < totalAudioFrames) {
                val blockFrames = min(framesPerBlock, totalAudioFrames - currentAudioFrame)
                val blockStartMs = (currentAudioFrame * 1000L) / sampleRate
                val trackBlocks = sliceTrackAudioBlocks(
                    manifest = manifest,
                    decodedAssets = decodedAssets,
                    startFrame = currentAudioFrame,
                    frameCount = blockFrames,
                    sampleRate = sampleRate,
                    channels = channels
                )
                val mixedFloat = audioMixer.mixFrameBlock(trackBlocks, blockFrames)
                val pcmBytes = floatToPcm16Bytes(mixedFloat)


                val inIdx = audioEncoder.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val inBuf = audioEncoder.getInputBuffer(inIdx)!!
                    inBuf.clear()
                    inBuf.put(pcmBytes)
                    val audioPtsUs = (currentAudioFrame * 1_000_000L) / sampleRate
                    audioEncoder.queueInputBuffer(inIdx, 0, pcmBytes.size, audioPtsUs, 0)
                    currentAudioFrame += blockFrames
                }


                drainEncoder(
                    encoder = audioEncoder,
                    bufferInfo = audioBufferInfo,
                    endOfStream = false,
                    onFormatChanged = { fmt ->
                        if (audioTrackIndex == -1) {
                            audioTrackIndex = muxer.addTrack(fmt)
                            if (videoTrackIndex != -1 && audioTrackIndex != -1 && !muxerStarted) {
                                muxer.start(); muxerStarted = true
                            }
                        }
                    },
                    onSampleEncoded = { buf, info ->
                        if (muxerStarted && audioTrackIndex != -1) muxer.writeSampleData(audioTrackIndex, buf, info)
                    }
                )
                onProgress(0.8f + (blockStartMs.toFloat() / totalDurationMs.toFloat()) * 0.2f)
            }


            val eosIdx = audioEncoder.dequeueInputBuffer(10_000)
            if (eosIdx >= 0) {
                audioEncoder.queueInputBuffer(eosIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drainEncoder(
                encoder = audioEncoder,
                bufferInfo = audioBufferInfo,
                endOfStream = true,
                onFormatChanged = { fmt ->
                    if (audioTrackIndex == -1) audioTrackIndex = muxer.addTrack(fmt)
                    if (videoTrackIndex != -1 && audioTrackIndex != -1 && !muxerStarted) {
                        muxer.start(); muxerStarted = true
                    }
                },
                onSampleEncoded = { buf, info ->
                    if (muxerStarted && audioTrackIndex != -1) muxer.writeSampleData(audioTrackIndex, buf, info)
                }
            )
            onProgress(1f)
        } finally {
            renderEngine.attachEncoderSurface(null)
            encoderInputSurface.release()
            videoEncoder.stop(); videoEncoder.release()
            audioEncoder.stop(); audioEncoder.release()
            if (muxerStarted) muxer.stop()
            muxer.release()
        }
        outputFile
    }


    private fun buildActiveLayersAt(
        manifest: ProjectManifest,
        timelineMs: Long,
        clipStyles: Map<String, ClipRenderStyle>
    ): List<LayerRenderParams> {
        val stIdentity = FloatArray(16).apply { android.opengl.Matrix.setIdentityM(this, 0) }
        return manifest.tracks
            .filter { !it.muted && (it.kind == TrackKind.VIDEO || it.kind == TrackKind.OVERLAY) }
            .sortedBy { it.zIndex }
            .flatMap { track ->
                track.clips.filter { clip ->
                    val clipLen = ((clip.sourceOutMs - clip.sourceInMs) / clip.speed).toLong()
                    timelineMs in clip.timelineStartMs until (clip.timelineStartMs + clipLen)
                }
            }
            .map { clip ->
                val style = clipStyles[clip.clipId] ?: ClipRenderStyle()
                LayerRenderParams(
                    oesTextureId = 0, // Bound per active MediaCodec decoder SurfaceTexture in live session
                    stMatrix = stIdentity,
                    opacity = style.opacity,
                    brightness = style.brightness,
                    contrast = style.contrast,
                    saturation = style.saturation,
                    temperature = style.temperature,
                    vignette = style.vignette,
                    effectPreset = style.effectPreset,
                    effectIntensity = style.effectIntensity,
                    timeSec = timelineMs / 1000f
                )
            }
    }


    private fun sliceTrackAudioBlocks(
        manifest: ProjectManifest,
        decodedAssets: Map<String, FloatArray>,
        startFrame: Int,
        frameCount: Int,
        sampleRate: Int,
        channels: Int
    ): Map<String, FloatArray> {
        val result = mutableMapOf<String, FloatArray>()
        val blockStartMs = (startFrame * 1000L) / sampleRate
        for (track in manifest.tracks) {
            val outBlock = FloatArray(frameCount * channels)
            for (clip in track.clips) {
                val assetPcm = decodedAssets[clip.assetId] ?: continue
                val clipDurationMs = ((clip.sourceOutMs - clip.sourceInMs) / clip.speed).toLong()
                if (blockStartMs + 25L < clip.timelineStartMs || blockStartMs > clip.timelineStartMs + clipDurationMs) {
                    continue
                }
                for (f in 0 until frameCount) {
                    val curTimelineMs = ((startFrame + f) * 1000L) / sampleRate
                    val relMs = curTimelineMs - clip.timelineStartMs
                    if (relMs in 0 until clipDurationMs) {
                        val srcMs = clip.sourceInMs + (relMs * clip.speed).toLong()
                        val srcFrame = ((srcMs * sampleRate) / 1000L).toInt()
                        val srcIdx = srcFrame * channels
                        if (srcIdx + channels <= assetPcm.size) {
                            val env = audioMixer.computeFadeEnvelope(relMs, clipDurationMs, 60L, 60L) * clip.volume
                            for (c in 0 until channels) {
                                outBlock[f * channels + c] += assetPcm[srcIdx + c] * env
                            }
                        }
                    }
                }
            }
            result[track.trackId] = outBlock
        }
        return result
    }


    private fun floatToPcm16Bytes(floats: FloatArray): ByteArray {
        val bytes = ByteArray(floats.size * 2)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asShortBuffer()
        for (i in floats.indices) {
            val clamped = floats[i].coerceIn(-1f, 1f)
            bb.put(i, (clamped * 32767f).toInt().toShort())
        }
        return bytes
    }


    private fun drainEncoder(
        encoder: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        endOfStream: Boolean,
        onFormatChanged: (MediaFormat) -> Unit,
        onSampleEncoded: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
    ) {
        while (true) {
            val status = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000 else 0)
            when {
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) break
                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormatChanged(encoder.outputFormat)
                status >= 0 -> {
                    val encodedData = encoder.getOutputBuffer(status)
                    if (encodedData != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        onSampleEncoded(encodedData, bufferInfo)
                    }
                    encoder.releaseOutputBuffer(status, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }


    private fun computeTimelineDurationMs(manifest: ProjectManifest): Long {
        var maxEnd = 0L
        for (track in manifest.tracks) {
            for (clip in track.clips) {
                val end = clip.timelineStartMs + ((clip.sourceOutMs - clip.sourceInMs) / clip.speed).toLong()
                if (end > maxEnd) maxEnd = end
            }
        }
        return maxEnd
    }
}