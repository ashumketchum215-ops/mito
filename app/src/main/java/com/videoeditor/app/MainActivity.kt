package com.videoeditor.app


import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.lifecycle.lifecycleScope
import com.videoeditor.core.media.MultiTrackAudioMixer
import com.videoeditor.core.media.VideoExportPipeline
import com.videoeditor.core.render.GlRenderEngine
import com.videoeditor.core.storage.ClipSpec
import com.videoeditor.core.storage.ProjectStorageManager
import com.videoeditor.core.storage.TrackKind
import com.videoeditor.core.storage.TrackSpec
import com.videoeditor.feature.editor.EditorStore
import com.videoeditor.feature.editor.VideoEditorScreen
import kotlinx.coroutines.launch
import java.util.UUID


class MainActivity : ComponentActivity() {
    private lateinit var renderEngine: GlRenderEngine
    private lateinit var audioMixer: MultiTrackAudioMixer
    private lateinit var storageManager: ProjectStorageManager


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        renderEngine = GlRenderEngine()
        audioMixer = MultiTrackAudioMixer(sampleRate = 48_000, channelCount = 2)
        storageManager = ProjectStorageManager(applicationContext)


        lifecycleScope.launch {
            val (workspace, initialManifest) = storageManager.createProject(
                title = "Studio Cut 60fps",
                width = 1080,
                height = 1920,
                fps = 60
            )
            val seededManifest = initialManifest.copy(
                tracks = listOf(
                    TrackSpec(
                        trackId = "v1",
                        kind = TrackKind.VIDEO,
                        zIndex = 0,
                        clips = listOf(
                            ClipSpec(
                                clipId = UUID.randomUUID().toString(),
                                assetId = "sample_video",
                                timelineStartMs = 0L,
                                sourceInMs = 0L,
                                sourceOutMs = 8_000L
                            )
                        )
                    ),
                    TrackSpec(
                        trackId = "o1",
                        kind = TrackKind.OVERLAY,
                        zIndex = 1
                    ),
                    TrackSpec(
                        trackId = "a1",
                        kind = TrackKind.AUDIO,
                        zIndex = 2,
                        clips = listOf(
                            ClipSpec(
                                clipId = UUID.randomUUID().toString(),
                                assetId = "sample_bgm",
                                timelineStartMs = 0L,
                                sourceInMs = 0L,
                                sourceOutMs = 12_000L,
                                volume = 0.85f
                            )
                        )
                    )
                )
            )
            storageManager.saveManifestAtomic(workspace, seededManifest)


            val store = EditorStore(seededManifest, audioMixer)
            val exportPipeline = VideoExportPipeline(renderEngine, audioMixer)


            setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    VideoEditorScreen(
                        store = store,
                        renderEngine = renderEngine,
                        audioMixer = audioMixer,
                        onExportClick = {
                            lifecycleScope.launch {
                                val outFile = exportPipeline.exportProjectToMp4(
                                    workspace = workspace,
                                    manifest = store.state.value.manifest,
                                    clipStyles = store.state.value.clipStyles
                                )
                                Toast.makeText(
                                    this@MainActivity,
                                    "Exported: ${outFile.name}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    )
                }
            }
        }
    }


    override fun onDestroy() {
        super.onDestroy()
        audioMixer.release()
        renderEngine.release()
    }
}