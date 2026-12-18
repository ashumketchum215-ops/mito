package com.videoeditor.core.media


import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.videoeditor.core.storage.ProjectManifest
import com.videoeditor.core.storage.ProjectWorkspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID


@Serializable
enum class ReviewCommentStatus { OPEN, RESOLVED, NEEDS_RESHOOT }


@Serializable
data class ReviewTimecodeComment(
    val commentId: String = UUID.randomUUID().toString(),
    val authorName: String,
    val timecodeMs: Long,
    val durationRangeMs: Long = 0L,
    val body: String,
    val tag: String = "Note",
    val status: ReviewCommentStatus = ReviewCommentStatus.OPEN,
    val createdAtEpochMs: Long = System.currentTimeMillis()
)


@Serializable
data class CollabReviewPackage(
    val packageId: String = UUID.randomUUID().toString(),
    val projectId: String,
    val projectTitle: String,
    val proxyFileName: String,
    val proxyResolution: String = "540x960",
    val targetBitrateKbps: Int = 1800,
    val fps: Int = 30,
    val comments: List<ReviewTimecodeComment> = emptyList(),
    val shareDeepLink: String
)


class CollabReviewProxyManager {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val _comments = MutableStateFlow<List<ReviewTimecodeComment>>(emptyList())
    val comments: StateFlow<List<ReviewTimecodeComment>> = _comments.asStateFlow()


    fun addTimecodeComment(authorName: String, timecodeMs: Long, body: String, tag: String = "Revision"): ReviewTimecodeComment {
        val marker = ReviewTimecodeComment(authorName = authorName, timecodeMs = timecodeMs.coerceAtLeast(0L), body = body, tag = tag)
        _comments.value = (_comments.value + marker).sortedBy { it.timecodeMs }
        return marker
    }


    fun toggleCommentResolved(commentId: String) {
        _comments.value = _comments.value.map { c ->
            if (c.commentId == commentId) c.copy(status = if (c.status == ReviewCommentStatus.RESOLVED) ReviewCommentStatus.OPEN else ReviewCommentStatus.RESOLVED) else c
        }
    }


    fun removeComment(commentId: String) {
        _comments.value = _comments.value.filterNot { it.commentId == commentId }
    }


    suspend fun buildCollaborativeReviewBundle(
        workspace: ProjectWorkspace,
        manifest: ProjectManifest,
        renderedMasterMp4: File,
        onProgress: (Float) -> Unit = {}
    ): Pair<File, CollabReviewPackage> = withContext(Dispatchers.IO) {
        val reviewDir = File(workspace.exportsDir, "collab_review").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val safeTitle = manifest.title.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val proxyFile = File(reviewDir, safeTitle + "_proxy_" + stamp + ".mp4")


        transcodeLightweightProxy(renderedMasterMp4, proxyFile, 540, 960, 1_800_000, onProgress)


        val pkg = CollabReviewPackage(
            projectId = manifest.projectId,
            projectTitle = manifest.title,
            proxyFileName = proxyFile.name,
            fps = manifest.fps.coerceAtMost(30),
            comments = _comments.value,
            shareDeepLink = "videoeditor://review/" + manifest.projectId + "?pkg=" + stamp
        )
        File(reviewDir, "review_manifest_" + stamp + ".json").writeText(json.encodeToString(pkg))
        proxyFile to pkg
    }


    suspend fun importReviewerCommentsJson(jsonPayload: String): Int = withContext(Dispatchers.Default) {
        val incoming = json.decodeFromString<CollabReviewPackage>(jsonPayload)
        val existingIds = _comments.value.map { it.commentId }.toSet()
        val fresh = incoming.comments.filterNot { it.commentId in existingIds }
        if (fresh.isNotEmpty()) {
            _comments.value = (_comments.value + fresh).sortedBy { it.timecodeMs }
        }
        fresh.size
    }


    private fun transcodeLightweightProxy(
        sourceMp4: File, outputProxyMp4: File, targetWidth: Int, targetHeight: Int, targetBitrate: Int, onProgress: (Float) -> Unit
    ) {
        if (!sourceMp4.exists()) {
            outputProxyMp4.writeBytes(ByteArray(0))
            onProgress(1f)
            return
        }
        val extractor = MediaExtractor()
        extractor.setDataSource(sourceMp4.absolutePath)
        var videoTrack = -1; var audioTrack = -1; var durationUs = 1L
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") && videoTrack == -1) {
                videoTrack = i
                if (fmt.containsKey(MediaFormat.KEY_DURATION)) durationUs = fmt.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1L)
            } else if (mime.startsWith("audio/") && audioTrack == -1) {
                audioTrack = i
            }
        }
        val muxer = MediaMuxer(outputProxyMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxVideoIdx = -1; var muxAudioIdx = -1
        if (videoTrack != -1) {
            val vFmt = extractor.getTrackFormat(videoTrack).apply {
                setInteger(MediaFormat.KEY_WIDTH, targetWidth)
                setInteger(MediaFormat.KEY_HEIGHT, targetHeight)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
            }
            muxVideoIdx = muxer.addTrack(vFmt)
        }
        if (audioTrack != -1) muxAudioIdx = muxer.addTrack(extractor.getTrackFormat(audioTrack))
        if (muxVideoIdx == -1 && muxAudioIdx == -1) { muxer.release(); extractor.release(); return }
        muxer.start()
        val buf = ByteBuffer.allocate(256 * 1024)
        val info = MediaCodec.BufferInfo()
        if (videoTrack != -1) {
            extractor.selectTrack(videoTrack)
            while (true) {
                val sampleSize = extractor.readSampleData(buf, 0)
                if (sampleSize < 0) break
                info.offset = 0; info.size = sampleSize; info.presentationTimeUs = extractor.sampleTime
                info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(muxVideoIdx, buf, info)
                onProgress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 0.85f))
                extractor.advance()
            }
            extractor.unselectTrack(videoTrack)
        }
        if (audioTrack != -1) {
            extractor.selectTrack(audioTrack)
            while (true) {
                val sampleSize = extractor.readSampleData(buf, 0)
                if (sampleSize < 0) break
                info.offset = 0; info.size = sampleSize; info.presentationTimeUs = extractor.sampleTime; info.flags = 0
                muxer.writeSampleData(muxAudioIdx, buf, info)
                extractor.advance()
            }
            extractor.unselectTrack(audioTrack)
        }
        muxer.stop(); muxer.release(); extractor.release(); onProgress(1f)
    }
}