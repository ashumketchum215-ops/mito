package com.videoeditor.feature.editor


import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.videoeditor.core.media.AudioBusState
import com.videoeditor.core.media.ClipRenderStyle
import com.videoeditor.core.media.MultiTrackAudioMixer
import com.videoeditor.core.render.GlRenderEngine
import com.videoeditor.core.render.VideoEffectPreset
import com.videoeditor.core.storage.ClipSpec
import com.videoeditor.core.storage.ProjectManifest
import com.videoeditor.core.storage.TrackKind
import com.videoeditor.core.storage.TrackSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong


enum class EditorToolTab { TIMELINE, EFFECTS, COLOR, AUDIO }


data class EditorUiState(
    val manifest: ProjectManifest,
    val playheadMs: Long = 0L,
    val totalDurationMs: Long = 30_000L,
    val isPlaying: Boolean = false,
    val pxPerSecond: Float = 96f,
    val selectedClipId: String? = null,
    val activeTab: EditorToolTab = EditorToolTab.TIMELINE,
    val clipStyles: Map<String, ClipRenderStyle> = emptyMap(),
    val exportProgress: Float? = null,
    val undoStack: List<ProjectManifest> = emptyList(),
    val redoStack: List<ProjectManifest> = emptyList()
)


sealed interface EditorIntent {
    data object TogglePlayPause : EditorIntent
    data class ScrubTo(val positionMs: Long) : EditorIntent
    data class ZoomTimeline(val zoomFactor: Float) : EditorIntent
    data class SelectClip(val clipId: String?) : EditorIntent
    data class SelectTab(val tab: EditorToolTab) : EditorIntent
    data object SplitAtPlayhead : EditorIntent
    data object DeleteSelectedClip : EditorIntent
    data class MoveClip(val clipId: String, val newStartMs: Long) : EditorIntent
    data class TrimClipLeft(val clipId: String, val deltaMs: Long) : EditorIntent
    data class TrimClipRight(val clipId: String, val deltaMs: Long) : EditorIntent
    data class UpdateClipStyle(val clipId: String, val style: ClipRenderStyle) : EditorIntent
    data class UpdateClipVolume(val clipId: String, val volume: Float) : EditorIntent
    data object Undo : EditorIntent
    data object Redo : EditorIntent
}


class EditorStore(
    initialManifest: ProjectManifest,
    private val audioMixer: MultiTrackAudioMixer
) {
    private val _state = MutableStateFlow(
        EditorUiState(
            manifest = initialManifest,
            totalDurationMs = computeMaxDuration(initialManifest)
        )
    )
    val state: StateFlow<EditorUiState> = _state.asStateFlow()


    fun dispatch(intent: EditorIntent) {
        val cur = _state.value
        when (intent) {
            EditorIntent.TogglePlayPause -> {
                val nextPlaying = !cur.isPlaying
                if (nextPlaying) audioMixer.startPlayback() else audioMixer.pausePlayback()
                _state.value = cur.copy(isPlaying = nextPlaying)
            }


            is EditorIntent.ScrubTo -> {
                _state.value = cur.copy(playheadMs = intent.positionMs.coerceIn(0L, cur.totalDurationMs))
            }


            is EditorIntent.ZoomTimeline -> {
                val nextZoom = (cur.pxPerSecond * intent.zoomFactor).coerceIn(28f, 360f)
                _state.value = cur.copy(pxPerSecond = nextZoom)
            }


            is EditorIntent.SelectClip -> {
                _state.value = cur.copy(selectedClipId = intent.clipId)
            }


            is EditorIntent.SelectTab -> {
                _state.value = cur.copy(activeTab = intent.tab)
            }


            EditorIntent.SplitAtPlayhead -> {
                val playhead = cur.playheadMs
                var didSplit = false
                val updatedTracks = cur.manifest.tracks.map { track ->
                    val newClips = mutableListOf<ClipSpec>()
                    for (clip in track.clips) {
                        val shouldSplit = (cur.selectedClipId == null || cur.selectedClipId == clip.clipId)
                        val clipEndMs = clip.timelineStartMs + ((clip.sourceOutMs - clip.sourceInMs) / clip.speed).toLong()
                        if (shouldSplit && playhead > clip.timelineStartMs + 80L && playhead < clipEndMs - 80L) {
                            val relTimelineMs = playhead - clip.timelineStartMs
                            val splitSourceMs = clip.sourceInMs + (relTimelineMs * clip.speed).toLong()
                            val leftClip = clip.copy(sourceOutMs = splitSourceMs)
                            val rightClip = clip.copy(
                                clipId = UUID.randomUUID().toString(),
                                timelineStartMs = playhead,
                                sourceInMs = splitSourceMs
                            )
                            newClips.add(leftClip)
                            newClips.add(rightClip)
                            didSplit = true
                        } else {
                            newClips.add(clip)
                        }
                    }
                    track.copy(clips = newClips)
                }
                if (didSplit) {
                    pushManifestMutation(cur, cur.manifest.copy(tracks = updatedTracks))
                }
            }


            EditorIntent.DeleteSelectedClip -> {
                val targetId = cur.selectedClipId ?: return
                val updatedTracks = cur.manifest.tracks.map { track ->
                    track.copy(clips = track.clips.filterNot { it.clipId == targetId })
                }
                pushManifestMutation(
                    cur.copy(selectedClipId = null),
                    cur.manifest.copy(tracks = updatedTracks)
                )
            }


            is EditorIntent.MoveClip -> {
                val snappedStart = snapToMagneticGrid(cur, intent.clipId, intent.newStartMs.coerceAtLeast(0L))
                val updatedTracks = cur.manifest.tracks.map { track ->
                    track.copy(
                        clips = track.clips.map { clip ->
                            if (clip.clipId == intent.clipId) clip.copy(timelineStartMs = snappedStart) else clip
                        }
                    )
                }
                val nextManifest = cur.manifest.copy(tracks = updatedTracks)
                _state.value = cur.copy(
                    manifest = nextManifest,
                    totalDurationMs = computeMaxDuration(nextManifest)
                )
            }


            is EditorIntent.TrimClipLeft -> {
                val updatedTracks = cur.manifest.tracks.map { track ->
                    track.copy(
                        clips = track.clips.map { clip ->
                            if (clip.clipId != intent.clipId) return@map clip
                            val minSrcDelta = -clip.sourceInMs
                            val maxSrcDelta = (clip.sourceOutMs - clip.sourceInMs) - 120L
                            val clampedDelta = intent.deltaMs.coerceIn(minSrcDelta, maxSrcDelta)
                            clip.copy(
                                timelineStartMs = (clip.timelineStartMs + clampedDelta).coerceAtLeast(0L),
                                sourceInMs = clip.sourceInMs + clampedDelta
                            )
                        }
                    )
                }
                val nextManifest = cur.manifest.copy(tracks = updatedTracks)
                _state.value = cur.copy(
                    manifest = nextManifest,
                    totalDurationMs = computeMaxDuration(nextManifest)
                )
            }


            is EditorIntent.TrimClipRight -> {
                val updatedTracks = cur.manifest.tracks.map { track ->
                    track.copy(
                        clips = track.clips.map { clip ->
                            if (clip.clipId != intent.clipId) return@map clip
                            val nextOut = (clip.sourceOutMs + intent.deltaMs).coerceAtLeast(clip.sourceInMs + 120L)
                            clip.copy(sourceOutMs = nextOut)
                        }
                    )
                }
                val nextManifest = cur.manifest.copy(tracks = updatedTracks)
                _state.value = cur.copy(
                    manifest = nextManifest,
                    totalDurationMs = computeMaxDuration(nextManifest)
                )
            }


            is EditorIntent.UpdateClipStyle -> {
                _state.value = cur.copy(
                    clipStyles = cur.clipStyles + (intent.clipId to intent.style)
                )
            }


            is EditorIntent.UpdateClipVolume -> {
                val updatedTracks = cur.manifest.tracks.map { track ->
                    track.copy(
                        clips = track.clips.map { clip ->
                            if (clip.clipId == intent.clipId) clip.copy(volume = intent.volume.coerceIn(0f, 2f)) else clip
                        }
                    )
                }
                _state.value = cur.copy(manifest = cur.manifest.copy(tracks = updatedTracks))
            }


            EditorIntent.Undo -> {
                val prev = cur.undoStack.lastOrNull() ?: return
                _state.value = cur.copy(
                    manifest = prev,
                    totalDurationMs = computeMaxDuration(prev),
                    undoStack = cur.undoStack.dropLast(1),
                    redoStack = cur.redoStack + cur.manifest
                )
            }


            EditorIntent.Redo -> {
                val next = cur.redoStack.lastOrNull() ?: return
                _state.value = cur.copy(
                    manifest = next,
                    totalDurationMs = computeMaxDuration(next),
                    undoStack = cur.undoStack + cur.manifest,
                    redoStack = cur.redoStack.dropLast(1)
                )
            }
        }
    }


    private fun pushManifestMutation(cur: EditorUiState, nextManifest: ProjectManifest) {
        _state.value = cur.copy(
            manifest = nextManifest,
            totalDurationMs = computeMaxDuration(nextManifest),
            undoStack = (cur.undoStack + cur.manifest).takeLast(30),
            redoStack = emptyList()
        )
    }


    private fun snapToMagneticGrid(cur: EditorUiState, movingClipId: String, candidateStartMs: Long): Long {
        val snapThresholdMs = ((14f / cur.pxPerSecond) * 1000f).toLong().coerceIn(60L, 350L)
        val snapPoints = mutableListOf(0L, cur.playheadMs)
        for (t in cur.manifest.tracks) {
            for (c in t.clips) {
                if (c.clipId != movingClipId) {
                    snapPoints.add(c.timelineStartMs)
                    snapPoints.add(c.timelineStartMs + ((c.sourceOutMs - c.sourceInMs) / c.speed).toLong())
                }
            }
        }
        val nearest = snapPoints.minByOrNull { abs(it - candidateStartMs) } ?: return candidateStartMs
        return if (abs(nearest - candidateStartMs) <= snapThresholdMs) nearest else candidateStartMs
    }


    companion object {
        private fun computeMaxDuration(manifest: ProjectManifest): Long {
            var maxEnd = 15_000L
            for (t in manifest.tracks) {
                for (c in t.clips) {
                    val end = c.timelineStartMs + ((c.sourceOutMs - c.sourceInMs) / c.speed).toLong()
                    if (end + 3_000L > maxEnd) maxEnd = end + 3_000L
                }
            }
            return maxEnd
        }
    }
}


private enum class DragInteractionMode { SCRUB_PLAYHEAD, MOVE_CLIP, TRIM_LEFT, TRIM_RIGHT }


@Composable
fun VideoEditorScreen(
    store: EditorStore,
    renderEngine: GlRenderEngine,
    audioMixer: MultiTrackAudioMixer,
    onExportClick: () -> Unit
) {
    val uiState by store.state.collectAsState()
    val busStates by audioMixer.busStates.collectAsState()


    // Playback clock ticker synced to project FPS
    LaunchedEffect(uiState.isPlaying, uiState.manifest.fps) {
        if (uiState.isPlaying) {
            val frameStepMs = (1000L / uiState.manifest.fps.coerceIn(24, 60)).coerceAtLeast(16L)
            while (true) {
                delay(frameStepMs)
                val next = store.state.value.playheadMs + frameStepMs
                if (next >= store.state.value.totalDurationMs) {
                    store.dispatch(EditorIntent.ScrubTo(0L))
                    store.dispatch(EditorIntent.TogglePlayPause)
                    break
                } else {
                    store.dispatch(EditorIntent.ScrubTo(next))
                }
            }
        }
    }


    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0B0E))
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Top Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = uiState.manifest.title,
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = { store.dispatch(EditorIntent.Undo) },
                    enabled = uiState.undoStack.isNotEmpty()
                ) { Text("Undo", color = if (uiState.undoStack.isNotEmpty()) Color.White else Color.Gray) }


                TextButton(
                    onClick = { store.dispatch(EditorIntent.Redo) },
                    enabled = uiState.redoStack.isNotEmpty()
                ) { Text("Redo", color = if (uiState.redoStack.isNotEmpty()) Color.White else Color.Gray) }


                FilledTonalButton(
                    onClick = onExportClick,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = Color(0xFF3B82F6),
                        contentColor = Color.White
                    )
                ) {
                    Text("Export ${uiState.manifest.fps}fps")
                }
            }
        }


        // OpenGL ES 3.0 Preview Surface
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.40f)
                .padding(horizontal = 14.dp)
                .background(Color.Black, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                renderEngine.initEgl(holder.surface)
                            }
                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = Unit
                            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
                        })
                    }
                }
            )
        }


        // Transport & Editing Action Strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${formatTimecode(uiState.playheadMs, uiState.manifest.fps)} / ${formatTimecode(uiState.totalDurationMs, uiState.manifest.fps)}",
                color = Color(0xFFE2E8F0),
                style = MaterialTheme.typography.labelMedium
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { store.dispatch(EditorIntent.SplitAtPlayhead) }) {
                    Text("Split", color = Color.White)
                }
                if (uiState.selectedClipId != null) {
                    OutlinedButton(onClick = { store.dispatch(EditorIntent.DeleteSelectedClip) }) {
                        Text("Delete", color = Color(0xFFF87171))
                    }
                }
                Button(onClick = { store.dispatch(EditorIntent.TogglePlayPause) }) {
                    Text(if (uiState.isPlaying) "Pause" else "Play")
                }
            }
        }


        // Contextual Tool Panel (Timeline / Effects / Color / Audio Mixer)
        when (uiState.activeTab) {
            EditorToolTab.TIMELINE -> {
                MultiTrackGestureTimelineCanvas(
                    uiState = uiState,
                    onIntent = store::dispatch,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(0.46f)
                        .background(Color(0xFF12141A))
                )
            }
            EditorToolTab.EFFECTS -> {
                ShaderEffectsInspectorPanel(
                    selectedClipId = uiState.selectedClipId,
                    currentStyle = uiState.selectedClipId?.let { uiState.clipStyles[it] } ?: ClipRenderStyle(),
                    onUpdateStyle = { clipId, style -> store.dispatch(EditorIntent.UpdateClipStyle(clipId, style)) },
                    modifier = Modifier.fillMaxWidth().weight(0.46f)
                )
            }
            EditorToolTab.COLOR -> {
                ColorGradingInspectorPanel(
                    selectedClipId = uiState.selectedClipId,
                    currentStyle = uiState.selectedClipId?.let { uiState.clipStyles[it] } ?: ClipRenderStyle(),
                    onUpdateStyle = { clipId, style -> store.dispatch(EditorIntent.UpdateClipStyle(clipId, style)) },
                    modifier = Modifier.fillMaxWidth().weight(0.46f)
                )
            }
            EditorToolTab.AUDIO -> {
                AudioMixerInspectorPanel(
                    tracks = uiState.manifest.tracks,
                    busStates = busStates,
                    audioMixer = audioMixer,
                    modifier = Modifier.fillMaxWidth().weight(0.46f)
                )
            }
        }


        // Bottom Studio Tool Mode Switcher
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0E1015))
                .padding(vertical = 6.dp, horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            EditorToolTab.entries.forEach { tab ->
                val selected = uiState.activeTab == tab
                FilterChip(
                    selected = selected,
                    onClick = { store.dispatch(EditorIntent.SelectTab(tab)) },
                    label = { Text(tab.name) }
                )
            }
        }
    }
}


/**
 * Full multi-touch gesture timeline canvas supporting:
 * - Pinch-to-zoom time ruler
 * - Tap clip selection with left/right trim handles
 * - Horizontal drag to move clips with magnetic playhead/edge snapping
 * - Drag left/right trim handles to trim clip in/out points
 * - Drag empty timeline / ruler to scrub playhead
 */
@Composable
fun MultiTrackGestureTimelineCanvas(
    uiState: EditorUiState,
    onIntent: (EditorIntent) -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val currentUiState by rememberUpdatedState(uiState)


    val trackHeightPx = with(density) { 52.dp.toPx() }
    val trackGapPx = with(density) { 10.dp.toPx() }
    val rulerHeightPx = with(density) { 28.dp.toPx() }
    val handleHitWidthPx = with(density) { 18.dp.toPx() }


    Canvas(
        modifier = modifier.pointerInput(Unit) {
            awaitEachGesture {
                val firstDown = awaitFirstDown(requireUnconsumed = false)
                val downPos = firstDown.position
                val stateSnap = currentUiState
                val pxPerMs = stateSnap.pxPerSecond / 1000f


                // Hit-test clips and trim handles
                var hitClip: ClipSpec? = null
                var mode = DragInteractionMode.SCRUB_PLAYHEAD
                var yCursor = rulerHeightPx + 8f


                for (track in stateSnap.manifest.tracks) {
                    val trackRectTop = yCursor
                    val trackRectBottom = yCursor + trackHeightPx
                    if (downPos.y in trackRectTop..trackRectBottom) {
                        for (clip in track.clips) {
                            val leftX = clip.timelineStartMs * pxPerMs
                            val widthPx = max(24f, ((clip.sourceOutMs - clip.sourceInMs) / clip.speed) * pxPerMs)
                            val rightX = leftX + widthPx
                            if (downPos.x in (leftX - handleHitWidthPx)..(rightX + handleHitWidthPx)) {
                                hitClip = clip
                                mode = when {
                                    clip.clipId == stateSnap.selectedClipId && abs(downPos.x - leftX) <= handleHitWidthPx ->
                                        DragInteractionMode.TRIM_LEFT
                                    clip.clipId == stateSnap.selectedClipId && abs(downPos.x - rightX) <= handleHitWidthPx ->
                                        DragInteractionMode.TRIM_RIGHT
                                    else -> DragInteractionMode.MOVE_CLIP
                                }
                                break
                            }
                        }
                    }
                    if (hitClip != null) break
                    yCursor += trackHeightPx + trackGapPx
                }


                if (hitClip != null) {
                    onIntent(EditorIntent.SelectClip(hitClip.clipId))
                } else {
                    onIntent(EditorIntent.SelectClip(null))
                    val targetMs = (downPos.x / pxPerMs).roundToLong()
                    onIntent(EditorIntent.ScrubTo(targetMs))
                }


                var initialClipStartMs = hitClip?.timelineStartMs ?: 0L
                var accumulatedDragPx = 0f


                do {
                    val event = awaitPointerEvent()
                    val pressedCount = event.changes.count { it.pressed }
                    if (pressedCount >= 2) {
                        val zoom = event.calculateZoom()
                        if (abs(zoom - 1f) > 0.01f) {
                            onIntent(EditorIntent.ZoomTimeline(zoom))
                            event.changes.forEach { it.consume() }
                        }
                    } else if (pressedCount == 1) {
                        val change = event.changes.first()
                        val dx = change.position.x - change.previousPosition.x
                        if (abs(dx) > 0.1f) {
                            change.consume()
                            accumulatedDragPx += dx
                            val livePxPerMs = currentUiState.pxPerSecond / 1000f
                            val deltaMs = (dx / livePxPerMs).roundToLong()
                            val totalDeltaMs = (accumulatedDragPx / livePxPerMs).roundToLong()


                            when (mode) {
                                DragInteractionMode.SCRUB_PLAYHEAD -> {
                                    val newMs = (change.position.x / livePxPerMs).roundToLong()
                                    onIntent(EditorIntent.ScrubTo(newMs))
                                }
                                DragInteractionMode.MOVE_CLIP -> {
                                    hitClip?.let {
                                        onIntent(EditorIntent.MoveClip(it.clipId, initialClipStartMs + totalDeltaMs))
                                    }
                                }
                                DragInteractionMode.TRIM_LEFT -> {
                                    hitClip?.let { onIntent(EditorIntent.TrimClipLeft(it.clipId, deltaMs)) }
                                }
                                DragInteractionMode.TRIM_RIGHT -> {
                                    hitClip?.let { onIntent(EditorIntent.TrimClipRight(it.clipId, deltaMs)) }
                                }
                            }
                        }
                    }
                } while (event.changes.any { it.pressed })
            }
        }
    ) {
        val pxPerSec = uiState.pxPerSecond
        val pxPerMs = pxPerSec / 1000f


        // 1. Time Ruler & Tick Marks
        drawRect(color = Color(0xFF181B23), size = Size(size.width, rulerHeightPx))
        val totalSeconds = (uiState.totalDurationMs / 1000L).toInt() + 2
        for (sec in 0..totalSeconds) {
            val x = sec * pxPerSec
            if (x > size.width) break
            val isMajor = sec % 5 == 0
            drawLine(
                color = if (isMajor) Color(0xFF94A3B8) else Color(0xFF475569),
                start = Offset(x, if (isMajor) 6f else 14f),
                end = Offset(x, rulerHeightPx),
                strokeWidth = if (isMajor) 2f else 1f
            )
        }


        // 2. Multi-Track Lanes & Clips
        var currentY = rulerHeightPx + 8f
        uiState.manifest.tracks.forEach { track ->
            drawRect(
                color = Color(0xFF161922),
                topLeft = Offset(0f, currentY),
                size = Size(size.width, trackHeightPx)
            )
            val baseColor = when (track.kind) {
                TrackKind.VIDEO -> Color(0xFF2563EB)
                TrackKind.OVERLAY -> Color(0xFF7C3AED)
                TrackKind.AUDIO -> Color(0xFF059669)
            }


            track.clips.forEach { clip ->
                val startX = clip.timelineStartMs * pxPerMs
                val widthPx = max(24f, ((clip.sourceOutMs - clip.sourceInMs) / clip.speed) * pxPerMs)
                val isSelected = clip.clipId == uiState.selectedClipId


                drawRoundRect(
                    color = if (track.muted) baseColor.copy(alpha = 0.35f) else baseColor,
                    topLeft = Offset(startX, currentY + 2f),
                    size = Size(widthPx, trackHeightPx - 4f),
                    cornerRadius = CornerRadius(8.dp.toPx())
                )


                // Draw synthetic audio waveform bars on AUDIO tracks
                if (track.kind == TrackKind.AUDIO) {
                    val barStep = 6f
                    var bx = startX + 8f
                    var idx = 0
                    while (bx < startX + widthPx - 8f) {
                        val amp = (0.25f + 0.65f * abs(kotlin.math.sin(idx * 0.7f))) * (trackHeightPx * 0.55f)
                        val midY = currentY + trackHeightPx * 0.5f
                        drawLine(
                            color = Color.White.copy(alpha = 0.55f),
                            start = Offset(bx, midY - amp * 0.5f),
                            end = Offset(bx, midY + amp * 0.5f),
                            strokeWidth = 2.5f
                        )
                        bx += barStep
                        idx++
                    }
                }


                // Selection border & left/right trim grab handles
                if (isSelected) {
                    drawRoundRect(
                        color = Color(0xFFFACC15),
                        topLeft = Offset(startX, currentY + 2f),
                        size = Size(widthPx, trackHeightPx - 4f),
                        cornerRadius = CornerRadius(8.dp.toPx()),
                        style = Stroke(width = 2.5.dp.toPx())
                    )
                    val handleW = 10.dp.toPx()
                    drawRoundRect(
                        color = Color(0xFFFACC15),
                        topLeft = Offset(startX, currentY + 2f),
                        size = Size(handleW, trackHeightPx - 4f),
                        cornerRadius = CornerRadius(4.dp.toPx())
                    )
                    drawRoundRect(
                        color = Color(0xFFFACC15),
                        topLeft = Offset(startX + widthPx - handleW, currentY + 2f),
                        size = Size(handleW, trackHeightPx - 4f),
                        cornerRadius = CornerRadius(4.dp.toPx())
                    )
                }
            }
            currentY += trackHeightPx + trackGapPx
        }


        // 3. Precision Playhead Needle + Cap
        val playheadX = uiState.playheadMs * pxPerMs
        drawLine(
            color = Color(0xFFF43F5E),
            start = Offset(playheadX, 0f),
            end = Offset(playheadX, size.height),
            strokeWidth = 2.dp.toPx()
        )
        val capPath = Path().apply {
            moveTo(playheadX - 10f, 0f)
            lineTo(playheadX + 10f, 0f)
            lineTo(playheadX, 14f)
            close()
        }
        drawPath(capPath, color = Color(0xFFF43F5E))
    }
}


@Composable
private fun ShaderEffectsInspectorPanel(
    selectedClipId: String?,
    currentStyle: ClipRenderStyle,
    onUpdateStyle: (String, ClipRenderStyle) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(Color(0xFF12141A))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("GPU Video Effect Shaders", color = Color.White, fontWeight = FontWeight.SemiBold)
        if (selectedClipId == null) {
            Text("Tap a video clip on the timeline to apply GLSL shader effects.", color = Color.Gray)
            return
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(VideoEffectPreset.entries) { preset ->
                val isSelected = currentStyle.effectPreset == preset
                Box(
                    modifier = Modifier
                        .background(
                            if (isSelected) Color(0xFF2563EB) else Color(0xFF1E222D),
                            RoundedCornerShape(10.dp)
                        )
                        .border(1.dp, if (isSelected) Color.White else Color.Transparent, RoundedCornerShape(10.dp))
                        .clickable { onUpdateStyle(selectedClipId, currentStyle.copy(effectPreset = preset)) }
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(preset.displayName, color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        Text("Effect Intensity: ${(currentStyle.effectIntensity * 100).toInt()}%", color = Color.LightGray)
        Slider(
            value = currentStyle.effectIntensity,
            onValueChange = { onUpdateStyle(selectedClipId, currentStyle.copy(effectIntensity = it)) }
        )
    }
}


@Composable
private fun ColorGradingInspectorPanel(
    selectedClipId: String?,
    currentStyle: ClipRenderStyle,
    onUpdateStyle: (String, ClipRenderStyle) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(Color(0xFF12141A))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text("Real-Time GLSL Color Grading", color = Color.White, fontWeight = FontWeight.SemiBold)
        if (selectedClipId == null) {
            Text("Tap a clip on the timeline to adjust exposure, contrast, and color.", color = Color.Gray)
            return
        }
        Text("Brightness: ${"%.2f".format(currentStyle.brightness)}", color = Color.LightGray)
        Slider(
            value = currentStyle.brightness,
            valueRange = -0.5f..0.5f,
            onValueChange = { onUpdateStyle(selectedClipId, currentStyle.copy(brightness = it)) }
        )
        Text("Contrast: ${"%.2f".format(currentStyle.contrast)}", color = Color.LightGray)
        Slider(
            value = currentStyle.contrast,
            valueRange = 0.5f..1.8f,
            onValueChange = { onUpdateStyle(selectedClipId, currentStyle.copy(contrast = it)) }
        )
        Text("Saturation: ${"%.2f".format(currentStyle.saturation)}", color = Color.LightGray)
        Slider(
            value = currentStyle.saturation,
            valueRange = 0f..2f,
            onValueChange = { onUpdateStyle(selectedClipId, currentStyle.copy(saturation = it)) }
        )
    }
}


@Composable
private fun AudioMixerInspectorPanel(
    tracks: List<TrackSpec>,
    busStates: Map<String, AudioBusState>,
    audioMixer: MultiTrackAudioMixer,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(Color(0xFF12141A))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Multi-Track Float32 Audio Mixer", color = Color.White, fontWeight = FontWeight.SemiBold)
        tracks.forEach { track ->
            val bus = busStates[track.trackId] ?: AudioBusState(track.trackId, gainDb = track.gainDb, muted = track.muted)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("${track.kind.name} (${track.trackId.take(4)})", color = Color.White, modifier = Modifier.width(88.dp))
                Slider(
                    value = bus.gainDb,
                    valueRange = -36f..12f,
                    onValueChange = { audioMixer.setTrackGainDb(track.trackId, it) },
                    modifier = Modifier.weight(1f)
                )
                FilterChip(
                    selected = bus.muted,
                    onClick = { audioMixer.toggleMute(track.trackId) },
                    label = { Text("M") }
                )
                FilterChip(
                    selected = bus.solo,
                    onClick = { audioMixer.toggleSolo(track.trackId) },
                    label = { Text("S") }
                )
            }
        }
    }
}


private fun formatTimecode(ms: Long, fps: Int): String {
    val totalSeconds = ms / 1000
    val mins = totalSeconds / 60
    val secs = totalSeconds % 60
    val frames = ((ms % 1000) * fps) / 1000
    return "%02d:%02d:%02d".format(mins, secs, frames)
}