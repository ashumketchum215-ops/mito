package com.videoeditor.core.storage


import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID


@Serializable
data class ProjectManifest(
    val projectId: String,
    val title: String,
    val width: Int = 1080,
    val height: Int = 1920,
    val fps: Int = 60,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val updatedAtEpochMs: Long = System.currentTimeMillis(),
    val mediaAssets: List<MediaAssetRef> = emptyList(),
    val tracks: List<TrackSpec> = emptyList()
)


@Serializable
data class MediaAssetRef(
    val assetId: String,
    val relativePath: String,
    val proxyRelativePath: String? = null,
    val mimeType: String,
    val durationMs: Long
)


@Serializable
data class TrackSpec(
    val trackId: String,
    val kind: TrackKind,
    val zIndex: Int,
    val muted: Boolean = false,
    val gainDb: Float = 0f,
    val clips: List<ClipSpec> = emptyList()
)


@Serializable
enum class TrackKind { VIDEO, OVERLAY, AUDIO }


@Serializable
data class ClipSpec(
    val clipId: String,
    val assetId: String,
    val timelineStartMs: Long,
    val sourceInMs: Long,
    val sourceOutMs: Long,
    val speed: Float = 1f,
    val volume: Float = 1f
)


data class ProjectWorkspace(
    val projectId: String,
    val rootDir: File,
    val manifestFile: File,
    val mediaDir: File,
    val proxiesDir: File,
    val cacheDir: File,
    val exportsDir: File
)


class ProjectStorageManager(private val context: Context) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }


    private val projectsRoot: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "projects").apply { mkdirs() }


    suspend fun createProject(title: String, width: Int = 1080, height: Int = 1920, fps: Int = 60): Pair<ProjectWorkspace, ProjectManifest> =
        withContext(Dispatchers.IO) {
            val id = UUID.randomUUID().toString()
            val ws = resolveWorkspace(id).apply {
                rootDir.mkdirs(); mediaDir.mkdirs(); proxiesDir.mkdirs(); cacheDir.mkdirs(); exportsDir.mkdirs()
            }
            val manifest = ProjectManifest(projectId = id, title = title, width = width, height = height, fps = fps)
            saveManifestAtomic(ws, manifest)
            ws to manifest
        }


    fun resolveWorkspace(projectId: String): ProjectWorkspace {
        val root = File(projectsRoot, projectId)
        return ProjectWorkspace(
            projectId = projectId,
            rootDir = root,
            manifestFile = File(root, "project.json"),
            mediaDir = File(root, "media"),
            proxiesDir = File(root, "proxies"),
            cacheDir = File(root, "cache"),
            exportsDir = File(root, "exports")
        )
    }


    suspend fun saveManifestAtomic(ws: ProjectWorkspace, manifest: ProjectManifest) = withContext(Dispatchers.IO) {
        val updated = manifest.copy(updatedAtEpochMs = System.currentTimeMillis())
        val tmp = File(ws.rootDir, "project.json.tmp")
        tmp.writeText(json.encodeToString(updated))
        if (!tmp.renameTo(ws.manifestFile)) {
            tmp.copyTo(ws.manifestFile, overwrite = true)
            tmp.delete()
        }
    }


    suspend fun importMediaFromUri(ws: ProjectWorkspace, sourceUri: Uri, filename: String, mimeType: String, durationMs: Long): MediaAssetRef =
        withContext(Dispatchers.IO) {
            val assetId = UUID.randomUUID().toString()
            val safeName = "${assetId}_${filename.replace(Regex("[^A-Za-z0-9._-]"), "_")}"
            val dest = File(ws.mediaDir, safeName)
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Unable to open input stream for $sourceUri")
            MediaAssetRef(
                assetId = assetId,
                relativePath = "media/$safeName",
                mimeType = mimeType,
                durationMs = durationMs
            )
        }
}