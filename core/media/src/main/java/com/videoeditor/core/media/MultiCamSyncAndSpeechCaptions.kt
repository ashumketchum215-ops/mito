package com.videoeditor.core.media


import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.videoeditor.core.render.GraphicDesignPreset
import com.videoeditor.core.render.MotionGraphicSpec
import com.videoeditor.core.render.TextAnimationPreset
import com.videoeditor.core.storage.ClipSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt


data class MultiCamSyncResult(
    val referenceClipId: String,
    val targetClipId: String,
    val offsetMs: Long,
    val correlationConfidence: Float
)


data class CaptionSegment(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val confidence: Float = 1f
)


/**
 * Automated Multi-Cam Audio Waveform Synchronization Engine.
 * Extracts downsampled RMS energy envelopes from multi-angle camera recordings and computes
 * normalized cross-correlation (NCC) across candidate time lags to align clips to sub-frame precision.
 */
object MultiCamAudioSyncEngine {


    /**
     * Aligns a list of camera clips against a master/reference clip using audio waveform cross-correlation.
     * @param maxSearchOffsetMs Maximum +/- search window in milliseconds (default +/- 30 seconds).
     */
    suspend fun synchronizeCameraAngles(
        referenceClip: ClipSpec,
        referenceFile: File,
        angleClipsWithFiles: List<Pair<ClipSpec, File>>,
        maxSearchOffsetMs: Long = 30_000L,
        envelopeWindowMs: Int = 10
    ): List<MultiCamSyncResult> = withContext(Dispatchers.Default) {
        val (refRate, refPcm) = AudioTrackDecoder.decodeFileToFloatPcm(referenceFile, targetSampleRate = 16_000, targetChannels = 1)
        val refEnv = buildRmsEnvelope(refPcm, refRate, envelopeWindowMs)


        angleClipsWithFiles.map { (clip, file) ->
            val (targetRate, targetPcm) = AudioTrackDecoder.decodeFileToFloatPcm(file, targetSampleRate = 16_000, targetChannels = 1)
            val targetEnv = buildRmsEnvelope(targetPcm, targetRate, envelopeWindowMs)


            val maxLagFrames = (maxSearchOffsetMs / envelopeWindowMs).toInt()
            var bestLag = 0
            var bestScore = -1f


            for (lag in -maxLagFrames..maxLagFrames) {
                val score = normalizedCrossCorrelation(refEnv, targetEnv, lag)
                if (score > bestScore) {
                    bestScore = score
                    bestLag = lag
                }
            }


            // Positive lag means target audio occurs later than reference -> shift target timelineStartMs earlier (or vice versa)
            val computedOffsetMs = bestLag.toLong() * envelopeWindowMs.toLong()
            MultiCamSyncResult(
                referenceClipId = referenceClip.clipId,
                targetClipId = clip.clipId,
                offsetMs = computedOffsetMs,
                correlationConfidence = bestScore.coerceIn(0f, 1f)
            )
        }
    }


    private fun buildRmsEnvelope(monoPcm: FloatArray, sampleRate: Int, windowMs: Int): FloatArray {
        val samplesPerWin = max(1, (sampleRate * windowMs) / 1000)
        val numWindows = monoPcm.size / samplesPerWin
        val env = FloatArray(numWindows)
        for (w in 0 until numWindows) {
            var sumSq = 0.0
            val base = w * samplesPerWin
            for (i in 0 until samplesPerWin) {
                val v = monoPcm[base + i].toDouble()
                sumSq += v * v
            }
            env[w] = sqrt(sumSq / samplesPerWin).toFloat()
        }
        return env
    }


    private fun normalizedCrossCorrelation(a: FloatArray, b: FloatArray, lag: Int): Float {
        val startA = max(0, lag)
        val startB = max(0, -lag)
        val overlap = min(a.size - startA, b.size - startB)
        if (overlap < 25) return 0f


        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in 0 until overlap) {
            val va = a[startA + i].toDouble()
            val vb = b[startB + i].toDouble()
            dot += va * vb
            normA += va * va
            normB += vb * vb
        }
        val denom = sqrt(normA * normB)
        return if (denom > 1e-9) (dot / denom).toFloat() else 0f
    }
}


/**
 * On-Device Speech-to-Text Auto-Captioning Engine.
 * Segments spoken dialogue regions via Voice Activity Detection (VAD), transcribes on-device via
 * Android's offline SpeechRecognizer (EXTRA_PREFER_OFFLINE), and emits styled MotionGraphicSpec overlays.
 */
class OnDeviceSpeechCaptionEngine(private val context: Context) {


    /**
     * Detects voiced speech regions from decoded float32 PCM audio using adaptive energy thresholding.
     */
    fun detectSpeechIntervalsMs(
        monoPcm: FloatArray,
        sampleRate: Int = 16_000,
        minPhraseMs: Long = 600L,
        maxSilenceGapMs: Long = 350L
    ): List<LongRange> {
        val frameMs = 20
        val step = (sampleRate * frameMs) / 1000
        val totalFrames = monoPcm.size / max(1, step)
        val intervals = mutableListOf<LongRange>()


        var inSpeech = false
        var speechStartMs = 0L
        var lastVoiceMs = 0L


        for (f in 0 until totalFrames) {
            var sumSq = 0.0
            val base = f * step
            for (i in 0 until step) {
                val s = monoPcm[base + i].toDouble()
                sumSq += s * s
            }
            val rms = sqrt(sumSq / step).toFloat()
            val curMs = f.toLong() * frameMs


            if (rms > 0.022f) {
                if (!inSpeech) {
                    inSpeech = true
                    speechStartMs = curMs
                }
                lastVoiceMs = curMs
            } else if (inSpeech && (curMs - lastVoiceMs) >= maxSilenceGapMs) {
                if (lastVoiceMs - speechStartMs >= minPhraseMs) {
                    intervals.add(speechStartMs..(lastVoiceMs + 120L))
                }
                inSpeech = false
            }
        }
        if (inSpeech && (lastVoiceMs - speechStartMs >= minPhraseMs)) {
            intervals.add(speechStartMs..lastVoiceMs)
        }
        return intervals
    }


    /**
     * Runs on-device SpeechRecognizer session to transcribe live or routed audio into timed CaptionSegments.
     */
    suspend fun transcribeLiveUtterance(
        languageTag: String = "en-US",
        baseTimelineOffsetMs: Long = 0L
    ): List<CaptionSegment> = withContext(Dispatchers.Main) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return@withContext emptyList()


        suspendCancellableCoroutine { cont ->
            val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }
            val startWallMs = System.currentTimeMillis()


            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit


                override fun onError(error: Int) {
                    recognizer.destroy()
                    if (cont.isActive) cont.resume(emptyList())
                }


                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                    val elapsedMs = (System.currentTimeMillis() - startWallMs).coerceAtLeast(1200L)
                    recognizer.destroy()


                    val topTranscript = matches.firstOrNull()?.trim().orEmpty()
                    if (topTranscript.isEmpty()) {
                        if (cont.isActive) cont.resume(emptyList())
                        return
                    }


                    val segments = splitTranscriptIntoTimedCaptions(
                        transcript = topTranscript,
                        startMs = baseTimelineOffsetMs,
                        totalDurationMs = elapsedMs,
                        confidence = scores?.firstOrNull() ?: 0.92f
                    )
                    if (cont.isActive) cont.resume(segments)
                }
            })


            recognizer.startListening(intent)
            cont.invokeOnCancellation { recognizer.destroy() }
        }
    }


    /**
     * Splits a full transcript into readable 5-word subtitle chunks distributed proportionally by word count.
     */
    fun splitTranscriptIntoTimedCaptions(
        transcript: String,
        startMs: Long,
        totalDurationMs: Long,
        confidence: Float = 0.95f,
        maxWordsPerLine: Int = 5
    ): List<CaptionSegment> {
        val words = transcript.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val chunks = words.chunked(maxWordsPerLine)
        val totalWords = words.size.toFloat()
        var cursorMs = startMs


        return chunks.map { group ->
            val chunkDur = ((group.size / totalWords) * totalDurationMs).toLong().coerceAtLeast(450L)
            val seg = CaptionSegment(
                text = group.joinToString(" "),
                startMs = cursorMs,
                endMs = cursorMs + chunkDur,
                confidence = confidence
            )
            cursorMs += chunkDur
            seg
        }
    }


    /**
     * Converts generated CaptionSegments directly into styled MotionGraphicSpec overlays on the timeline.
     */
    fun captionsToMotionGraphics(
        captions: List<CaptionSegment>,
        textAnimation: TextAnimationPreset = TextAnimationPreset.SPRING_POP,
        graphicPreset: GraphicDesignPreset = GraphicDesignPreset.NEON_PILL_BADGE
    ): List<MotionGraphicSpec> = captions.map { cap ->
        MotionGraphicSpec(
            overlayId = cap.id,
            text = cap.text,
            timelineStartMs = cap.startMs,
            durationMs = (cap.endMs - cap.startMs).coerceAtLeast(300L),
            fontSizeSp = 34f,
            normalizedX = 0.5f,
            normalizedY = 0.84f,
            textAnimation = textAnimation,
            graphicPreset = graphicPreset,
            introDurationMs = 180L,
            outroDurationMs = 150L
        )
    }
}