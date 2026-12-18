package com.videoeditor.feature.editor


import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.videoeditor.core.media.AudioBusState
import com.videoeditor.core.media.ClipRenderStyle
import com.videoeditor.core.media.CollabReviewProxyManager
import com.videoeditor.core.media.MultiTrackAudioMixer
import com.videoeditor.core.media.ReviewCommentStatus
import com.videoeditor.core.render.LutAndColorMatchManager
import com.videoeditor.core.render.VideoEffectPreset
import com.videoeditor.core.storage.TrackKind
import com.videoeditor.core.storage.TrackSpec


enum class InspectorPaneCategory { TRANSFORM_BASIC, COLOR_LUT_AI, AUDIO_DSP, COLLAB_REVIEW }


/**
 * Context-sensitive quick-action toolbar that dynamically adapts to the currently
 * selected timeline track/clip type (Video, Overlay Graphic, Audio, or Timeline Idle).
 */
@Composable
fun ContextualQuickActionToolbar(
    selectedTrackKind: TrackKind?,
    selectedClipId: String?,
    onSplitAtPlayhead: () -> Unit,
    onDeleteClip: () -> Unit,
    onTriggerAiColorMatch: () -> Unit,
    onOpenLutDrawer: () -> Unit,
    onToggleAutoDucking: () -> Unit,
    onAddReviewMarker: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xFF151821))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        item {
            AssistChip(
                onClick = onSplitAtPlayhead,
                label = { Text("Split", color = Color.White) }
            )
        }
        when (selectedTrackKind) {
            TrackKind.VIDEO -> {
                item { AssistChip(onClick = onOpenLutDrawer, label = { Text("3D LUT", color = Color(0xFF60A5FA)) }) }
                item { AssistChip(onClick = onTriggerAiColorMatch, label = { Text("AI Match", color = Color(0xFF34D399)) }) }
                item { AssistChip(onClick = onAddReviewMarker, label = { Text("+ Note", color = Color(0xFFFBBF24)) }) }
                if (selectedClipId != null) {
                    item { AssistChip(onClick = onDeleteClip, label = { Text("Delete", color = Color(0xFFF87171)) }) }
                }
            }
            TrackKind.OVERLAY -> {
                item { AssistChip(onClick = onOpenLutDrawer, label = { Text("Motion Style", color = Color(0xFFC084FC)) }) }
                item { AssistChip(onClick = onAddReviewMarker, label = { Text("+ Note", color = Color(0xFFFBBF24)) }) }
                if (selectedClipId != null) {
                    item { AssistChip(onClick = onDeleteClip, label = { Text("Delete", color = Color(0xFFF87171)) }) }
                }
            }
            TrackKind.AUDIO -> {
                item { AssistChip(onClick = onToggleAutoDucking, label = { Text("Auto-Duck VO", color = Color(0xFF34D399)) }) }
                item { AssistChip(onClick = onAddReviewMarker, label = { Text("+ Cue", color = Color(0xFFFBBF24)) }) }
                if (selectedClipId != null) {
                    item { AssistChip(onClick = onDeleteClip, label = { Text("Delete", color = Color(0xFFF87171)) }) }
                }
            }
            null -> {
                item { AssistChip(onClick = onAddReviewMarker, label = { Text("+ Review Marker", color = Color(0xFFFBBF24)) }) }
                item { AssistChip(onClick = onOpenLutDrawer, label = { Text("LUT Library", color = Color(0xFF93C5FD)) }) }
            }
        }
    }
}


/**
 * Dual-Pane Studio Inspector separating:
 * - Left Rail: Category switcher & primary Transform / Basic sliders
 * - Right Pane: Deep Color Grading + 3D LUTs + AI Match, Audio DSP, or Collab Review markers
 */
@Composable
fun DualPaneStudioInspector(
    selectedClipId: String?,
    currentStyle: ClipRenderStyle,
    tracks: List<TrackSpec>,
    busStates: Map<String, AudioBusState>,
    audioMixer: MultiTrackAudioMixer,
    lutManager: LutAndColorMatchManager,
    collabManager: CollabReviewProxyManager,
    playheadMs: Long,
    onUpdateStyle: (String, ClipRenderStyle) -> Unit,
    onApplyAiColorMatch: (String) -> Unit,
    onExportReviewProxyClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    var activeCategory by remember { mutableStateOf(InspectorPaneCategory.COLOR_LUT_AI) }
    var selectedLutId by remember { mutableStateOf<String?>(null) }
    var newCommentText by remember { mutableStateOf("") }
    val reviewComments by collabManager.comments.collectAsState()


    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xFF10131A))
            .padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // LEFT PANE: Category Selector + Core Transform / Opacity Controls
        Column(
            modifier = Modifier
                .weight(0.38f)
                .fillMaxHeight()
                .background(Color(0xFF161A24), RoundedCornerShape(12.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("INSPECTOR", color = Color(0xFF94A3B8), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
            InspectorPaneCategory.entries.forEach { cat ->
                val isSelected = activeCategory == cat
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (isSelected) Color(0xFF2563EB) else Color(0xFF1E2433), RoundedCornerShape(8.dp))
                        .clickable { activeCategory = cat }
                        .padding(horizontal = 8.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = when (cat) {
                            InspectorPaneCategory.TRANSFORM_BASIC -> "Transform"
                            InspectorPaneCategory.COLOR_LUT_AI -> "Color & LUT"
                            InspectorPaneCategory.AUDIO_DSP -> "Audio DSP"
                            InspectorPaneCategory.COLLAB_REVIEW -> "Collab (${reviewComments.size})"
                        },
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            if (selectedClipId != null) {
                Text("Opacity: ${(currentStyle.opacity * 100).toInt()}%", color = Color.LightGray, style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = currentStyle.opacity,
                    onValueChange = { onUpdateStyle(selectedClipId, currentStyle.copy(opacity = it)) }
                )
            }
        }


        // RIGHT PANE: Specialized Studio Controls
        Column(
            modifier = Modifier
                .weight(0.62f)
                .fillMaxHeight()
                .background(Color(0xFF161A24), RoundedCornerShape(12.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (activeCategory) {
                InspectorPaneCategory.TRANSFORM_BASIC -> {
                    Text("Shader Preset & Blend", color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    if (selectedClipId == null) {
                        Text("Select a clip on the timeline to adjust transforms & shaders.", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                    } else {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(VideoEffectPreset.entries) { preset ->
                                FilterChip(
                                    selected = currentStyle.effectPreset == preset,
                                    onClick = { onUpdateStyle(selectedClipId, currentStyle.copy(effectPreset = preset)) },
                                    label = { Text(preset.displayName) }
                                )
                            }
                        }
                        Text("Vignette: ${(currentStyle.vignette * 100).toInt()}%", color = Color.LightGray, style = MaterialTheme.typography.labelSmall)
                        Slider(
                            value = currentStyle.vignette,
                            onValueChange = { onUpdateStyle(selectedClipId, currentStyle.copy(vignette = it)) }
                        )
                    }
                }


                InspectorPaneCategory.COLOR_LUT_AI -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("3D LUT & AI Match", color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        if (selectedClipId != null) {
                            FilledTonalButton(
                                onClick = { onApplyAiColorMatch(selectedClipId) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) { Text("AI Match", style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(lutManager.getAvailableLuts()) { lut ->
                            FilterChip(
                                selected = selectedLutId == lut.lutId,
                                onClick = { selectedLutId = if (selectedLutId == lut.lutId) null else lut.lutId },
                                label = { Text(lut.title) }
                            )
                        }
                    }
                    if (selectedClipId != null) {
                        Text("Exposure: ${"%.2f".format(currentStyle.brightness)} | Temp: ${"%.2f".format(currentStyle.temperature)}", color = Color.LightGray, style = MaterialTheme.typography.labelSmall)
                        Slider(value = currentStyle.brightness, valueRange = -0.5f..0.5f, onValueChange = { onUpdateStyle(selectedClipId, currentStyle.copy(brightness = it)) })
                        Slider(value = currentStyle.temperature, valueRange = -1f..1f, onValueChange = { onUpdateStyle(selectedClipId, currentStyle.copy(temperature = it)) })
                    }
                }


                InspectorPaneCategory.AUDIO_DSP -> {
                    Text("Bus Gain & Sidechain Ducking", color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    tracks.forEach { track ->
                        val bus = busStates[track.trackId] ?: AudioBusState(track.trackId, gainDb = track.gainDb, muted = track.muted)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(track.trackId, color = Color.White, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(34.dp))
                            Slider(value = bus.gainDb, valueRange = -36f..12f, onValueChange = { audioMixer.upsertBus(bus.copy(gainDb = it)) }, modifier = Modifier.weight(1f))
                            FilterChip(selected = bus.muted, onClick = { audioMixer.upsertBus(bus.copy(muted = !bus.muted)) }, label = { Text("M") })
                        }
                    }
                }


                InspectorPaneCategory.COLLAB_REVIEW -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Proxy & Timecode Notes", color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        Button(onClick = onExportReviewProxyClick, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
                            Text("Share Proxy", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = newCommentText,
                            onValueChange = { newCommentText = it },
                            placeholder = { Text("Note @ ${playheadMs / 1000}s", style = MaterialTheme.typography.labelSmall) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        FilledTonalButton(onClick = {
                            if (newCommentText.isNotBlank()) {
                                collabManager.addTimecodeComment("Editor", playheadMs, newCommentText.trim())
                                newCommentText = ""
                            }
                        }) { Text("Add") }
                    }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(reviewComments) { c ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF1E2433), RoundedCornerShape(6.dp))
                                    .clickable { collabManager.toggleCommentResolved(c.commentId) }
                                    .padding(6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("[${c.timecodeMs / 1000}s] ${c.body}", color = Color.White, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                                Text(if (c.status == ReviewCommentStatus.RESOLVED) "DONE" else "OPEN", color = Color(0xFF34D399), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
}