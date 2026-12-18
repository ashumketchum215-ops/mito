package com.videoeditor.feature.editor


import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.videoeditor.core.media.ClipRenderStyle
import com.videoeditor.core.media.CollabReviewProxyManager
import com.videoeditor.core.media.MultiTrackAudioMixer
import com.videoeditor.core.render.LutAndColorMatchManager
import com.videoeditor.core.storage.ProjectManifest
import com.videoeditor.core.storage.TrackKind


data class StudioExtendedState(
    val activeLutId: String? = null,
    val lutIntensity: Float = 1f,
    val showDualPaneInspector: Boolean = true
)


fun resolveSelectedTrackKind(manifest: ProjectManifest, selectedClipId: String?): TrackKind? {
    if (selectedClipId == null) return null
    return manifest.tracks.firstOrNull { track -> track.clips.any { it.clipId == selectedClipId } }?.kind
}


/**
 * Drop-in integration wrapper uniting ContextualQuickActionToolbar + DualPaneStudioInspector
 * with EditorStore, LutAndColorMatchManager, and CollabReviewProxyManager.
 */
@Composable
fun IntegratedStudioBottomPanel(
    uiState: EditorUiState,
    audioMixer: MultiTrackAudioMixer,
    busStates: Map<String, com.videoeditor.core.media.AudioBusState>,
    lutManager: LutAndColorMatchManager,
    collabManager: CollabReviewProxyManager,
    onIntent: (EditorIntent) -> Unit,
    onApplyAiColorMatch: (String) -> Unit,
    onExportReviewProxyClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val selectedTrackKind = resolveSelectedTrackKind(uiState.manifest, uiState.selectedClipId)
    Column(modifier = modifier.fillMaxWidth()) {
        ContextualQuickActionToolbar(
            selectedTrackKind = selectedTrackKind,
            selectedClipId = uiState.selectedClipId,
            onSplitAtPlayhead = { onIntent(EditorIntent.SplitAtPlayhead) },
            onDeleteClip = { onIntent(EditorIntent.DeleteSelectedClip) },
            onTriggerAiColorMatch = { uiState.selectedClipId?.let(onApplyAiColorMatch) },
            onOpenLutDrawer = { onIntent(EditorIntent.SelectTab(EditorToolTab.COLOR)) },
            onToggleAutoDucking = {
                val bgm = busStates["a1"] ?: return@ContextualQuickActionToolbar
                audioMixer.upsertBus(bgm.copy(duckingAmount = if (bgm.duckingAmount > 0f) 0f else 0.65f))
            },
            onAddReviewMarker = {
                collabManager.addTimecodeComment("Editor", uiState.playheadMs, "Review cue")
            }
        )
        DualPaneStudioInspector(
            selectedClipId = uiState.selectedClipId,
            currentStyle = uiState.selectedClipId?.let { uiState.clipStyles[it] } ?: ClipRenderStyle(),
            tracks = uiState.manifest.tracks,
            busStates = busStates,
            audioMixer = audioMixer,
            lutManager = lutManager,
            collabManager = collabManager,
            playheadMs = uiState.playheadMs,
            onUpdateStyle = { clipId, style -> onIntent(EditorIntent.UpdateClipStyle(clipId, style)) },
            onApplyAiColorMatch = onApplyAiColorMatch,
            onExportReviewProxyClick = onExportReviewProxyClick,
            modifier = Modifier.height(220.dp)
        )
    }
}