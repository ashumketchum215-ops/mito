package com.videoeditor.core.storage


import com.videoeditor.core.media.ClipRenderStyle
import com.videoeditor.core.render.GraphicDesignPreset
import com.videoeditor.core.render.Lut3DAsset
import com.videoeditor.core.render.MotionGraphicSpec
import com.videoeditor.core.render.TextAnimationPreset
import com.videoeditor.core.render.VideoEffectPreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale
import java.util.UUID


@Serializable
data class SavedColorGradePreset(
    val presetId: String = UUID.randomUUID().toString(),
    val name: String,
    val category: String = "Custom",
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val temperature: Float = 0f,
    val vignette: Float = 0f,
    val effectPresetName: String = VideoEffectPreset.NONE.name,
    val effectIntensity: Float = 1f,
    val boundLutId: String? = null,
    val lutIntensity: Float = 1f,
    val createdAtEpochMs: Long = System.currentTimeMillis()
) {
    fun toClipRenderStyle(): ClipRenderStyle = ClipRenderStyle(
        brightness = brightness,
        contrast = contrast,
        saturation = saturation,
        temperature = temperature,
        vignette = vignette,
        effectPreset = runCatching { VideoEffectPreset.valueOf(effectPresetName) }.getOrDefault(VideoEffectPreset.NONE),
        effectIntensity = effectIntensity
    )
}


@Serializable
data class SavedMotionGraphicTemplate(
    val templateId: String = UUID.randomUUID().toString(),
    val name: String,
    val category: String = "Titles",
    val defaultTitle: String,
    val defaultSubtitle: String = "",
    val durationMs: Long = 3500L,
    val fontFamily: String = "sans-serif-black",
    val isBold: Boolean = true,
    val isItalic: Boolean = false,
    val fontSizeSp: Float = 44f,
    val letterSpacingEm: Float = 0.04f,
    val textColorArgb: Int = 0xFFFFFFFF.toInt(),
    val accentColorArgb: Int = 0xFF3B82F6.toInt(),
    val secondaryColorArgb: Int = 0xFF8B5CF6.toInt(),
    val backgroundColorArgb: Int = 0xCC0F172A.toInt(),
    val strokeColorArgb: Int = 0xFF000000.toInt(),
    val strokeWidthPx: Float = 4f,
    val shadowRadiusPx: Float = 10f,
    val cornerRadiusPx: Float = 24f,
    val normalizedX: Float = 0.5f,
    val normalizedY: Float = 0.80f,
    val textAnimationName: String = TextAnimationPreset.SPRING_POP.name,
    val graphicPresetName: String = GraphicDesignPreset.LOWER_THIRD_MODERN.name,
    val introDurationMs: Long = 450L,
    val outroDurationMs: Long = 350L,
    val createdAtEpochMs: Long = System.currentTimeMillis()
) {
    fun instantiateOverlay(timelineStartMs: Long, customText: String? = null, customSubtitle: String? = null): MotionGraphicSpec =
        MotionGraphicSpec(
            overlayId = UUID.randomUUID().toString(),
            text = customText ?: defaultTitle,
            subtitle = customSubtitle ?: defaultSubtitle,
            timelineStartMs = timelineStartMs,
            durationMs = durationMs,
            fontFamily = fontFamily,
            isBold = isBold,
            isItalic = isItalic,
            fontSizeSp = fontSizeSp,
            letterSpacingEm = letterSpacingEm,
            textColorArgb = textColorArgb,
            accentColorArgb = accentColorArgb,
            secondaryColorArgb = secondaryColorArgb,
            backgroundColorArgb = backgroundColorArgb,
            strokeColorArgb = strokeColorArgb,
            strokeWidthPx = strokeWidthPx,
            shadowRadiusPx = shadowRadiusPx,
            cornerRadiusPx = cornerRadiusPx,
            normalizedX = normalizedX,
            normalizedY = normalizedY,
            textAnimation = runCatching { TextAnimationPreset.valueOf(textAnimationName) }.getOrDefault(TextAnimationPreset.SPRING_POP),
            graphicPreset = runCatching { GraphicDesignPreset.valueOf(graphicPresetName) }.getOrDefault(GraphicDesignPreset.LOWER_THIRD_MODERN),
            introDurationMs = introDurationMs,
            outroDurationMs = outroDurationMs
        )
}


@Serializable
data class StudioPresetLibraryBundle(
    val schemaVersion: Int = 1,
    val exportedAtEpochMs: Long = System.currentTimeMillis(),
    val colorGrades: List<SavedColorGradePreset> = emptyList(),
    val motionTemplates: List<SavedMotionGraphicTemplate> = emptyList()
)


/**
 * Manages reusable Color Grade presets, Motion Graphic templates, and Adobe .cube 3D LUT export/import.
 */
class LutAndPresetExportManager(private val presetsRootDir: File) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val libraryFile = File(presetsRootDir.apply { mkdirs() }, "studio_preset_library.json")


    private val _colorPresets = MutableStateFlow<List<SavedColorGradePreset>>(emptyList())
    val colorPresets: StateFlow<List<SavedColorGradePreset>> = _colorPresets.asStateFlow()


    private val _motionTemplates = MutableStateFlow<List<SavedMotionGraphicTemplate>>(emptyList())
    val motionTemplates: StateFlow<List<SavedMotionGraphicTemplate>> = _motionTemplates.asStateFlow()


    suspend fun loadLibrary() = withContext(Dispatchers.IO) {
        if (!libraryFile.exists()) return@withContext
        runCatching {
            val bundle = json.decodeFromString<StudioPresetLibraryBundle>(libraryFile.readText())
            _colorPresets.value = bundle.colorGrades
            _motionTemplates.value = bundle.motionTemplates
        }
    }


    suspend fun saveColorGradePreset(
        name: String,
        style: ClipRenderStyle,
        category: String = "Custom",
        boundLutId: String? = null,
        lutIntensity: Float = 1f
    ): SavedColorGradePreset = withContext(Dispatchers.IO) {
        val preset = SavedColorGradePreset(
            name = name,
            category = category,
            brightness = style.brightness,
            contrast = style.contrast,
            saturation = style.saturation,
            temperature = style.temperature,
            vignette = style.vignette,
            effectPresetName = style.effectPreset.name,
            effectIntensity = style.effectIntensity,
            boundLutId = boundLutId,
            lutIntensity = lutIntensity
        )
        _colorPresets.value = _colorPresets.value + preset
        persistLibraryAtomic()
        preset
    }


    suspend fun saveMotionGraphicTemplate(
        name: String,
        spec: MotionGraphicSpec,
        category: String = "Titles"
    ): SavedMotionGraphicTemplate = withContext(Dispatchers.IO) {
        val template = SavedMotionGraphicTemplate(
            name = name,
            category = category,
            defaultTitle = spec.text,
            defaultSubtitle = spec.subtitle,
            durationMs = spec.durationMs,
            fontFamily = spec.fontFamily,
            isBold = spec.isBold,
            isItalic = spec.isItalic,
            fontSizeSp = spec.fontSizeSp,
            letterSpacingEm = spec.letterSpacingEm,
            textColorArgb = spec.textColorArgb,
            accentColorArgb = spec.accentColorArgb,
            secondaryColorArgb = spec.secondaryColorArgb,
            backgroundColorArgb = spec.backgroundColorArgb,
            strokeColorArgb = spec.strokeColorArgb,
            strokeWidthPx = spec.strokeWidthPx,
            shadowRadiusPx = spec.shadowRadiusPx,
            cornerRadiusPx = spec.cornerRadiusPx,
            normalizedX = spec.normalizedX,
            normalizedY = spec.normalizedY,
            textAnimationName = spec.textAnimation.name,
            graphicPresetName = spec.graphicPreset.name,
            introDurationMs = spec.introDurationMs,
            outroDurationMs = spec.outroDurationMs
        )
        _motionTemplates.value = _motionTemplates.value + template
        persistLibraryAtomic()
        template
    }


    /**
     * Bakes a ClipRenderStyle (and optional base Lut3DAsset) into an industry-standard
     * Adobe .cube 3D LUT file (default 17x17x17 or 33x33x33) for external NLEs or sharing.
     */
    suspend fun exportStyleAsCubeLutFile(
        title: String,
        style: ClipRenderStyle,
        outputFile: File,
        dimension: Int = 17,
        baseLut: Lut3DAsset? = null,
        baseLutIntensity: Float = 1f
    ): File = withContext(Dispatchers.IO) {
        val dim = dimension.coerceIn(9, 33)
        val sb = StringBuilder(dim * dim * dim * 28)
        sb.appendLine("TITLE \"${title.replace("\"", "'")}\"")
        sb.appendLine("LUT_3D_SIZE $dim")
        sb.appendLine("DOMAIN_MIN 0.0 0.0 0.0")
        sb.appendLine("DOMAIN_MAX 1.0 1.0 1.0")


        for (bIdx in 0 until dim) {
            for (gIdx in 0 until dim) {
                for (rIdx in 0 until dim) {
                    var r = rIdx / (dim - 1f)
                    var g = gIdx / (dim - 1f)
                    var b = bIdx / (dim - 1f)


                    if (baseLut != null && baseLutIntensity > 0.001f) {
                        val sampled = sampleTrilinearLut(baseLut, r, g, b)
                        val t = baseLutIntensity.coerceIn(0f, 1f)
                        r = r + (sampled[0] - r) * t
                        g = g + (sampled[1] - g) * t
                        b = b + (sampled[2] - b) * t
                    }


                    // Apply white-balance temperature, exposure, contrast, and Rec.709 saturation
                    r += style.temperature * 0.12f
                    b -= style.temperature * 0.12f
                    r = (r + style.brightness - 0.5f) * style.contrast + 0.5f
                    g = (g + style.brightness - 0.5f) * style.contrast + 0.5f
                    b = (b + style.brightness - 0.5f) * style.contrast + 0.5f


                    val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    r = (luma + (r - luma) * style.saturation).coerceIn(0f, 1f)
                    g = (luma + (g - luma) * style.saturation).coerceIn(0f, 1f)
                    b = (luma + (b - luma) * style.saturation).coerceIn(0f, 1f)


                    sb.appendLine(String.format(Locale.US, "%.6f %.6f %.6f", r, g, b))
                }
            }
        }
        outputFile.parentFile?.mkdirs()
        outputFile.writeText(sb.toString())
        outputFile
    }


    suspend fun exportPresetPackJson(outputFile: File): File = withContext(Dispatchers.IO) {
        val bundle = StudioPresetLibraryBundle(
            colorGrades = _colorPresets.value,
            motionTemplates = _motionTemplates.value
        )
        outputFile.parentFile?.mkdirs()
        outputFile.writeText(json.encodeToString(bundle))
        outputFile
    }


    suspend fun importPresetPackJson(jsonText: String): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val incoming = json.decodeFromString<StudioPresetLibraryBundle>(jsonText)
        val existingGradeIds = _colorPresets.value.map { it.presetId }.toSet()
        val existingTplIds = _motionTemplates.value.map { it.templateId }.toSet()
        val newGrades = incoming.colorGrades.filterNot { it.presetId in existingGradeIds }
        val newTpls = incoming.motionTemplates.filterNot { it.templateId in existingTplIds }
        _colorPresets.value = _colorPresets.value + newGrades
        _motionTemplates.value = _motionTemplates.value + newTpls
        persistLibraryAtomic()
        newGrades.size to newTpls.size
    }


    private fun sampleTrilinearLut(lut: Lut3DAsset, r: Float, g: Float, b: Float): FloatArray {
        val maxIdx = lut.dimension - 1
        val ri = (r.coerceIn(0f, 1f) * maxIdx).toInt().coerceIn(0, maxIdx)
        val gi = (g.coerceIn(0f, 1f) * maxIdx).toInt().coerceIn(0, maxIdx)
        val bi = (b.coerceIn(0f, 1f) * maxIdx).toInt().coerceIn(0, maxIdx)
        val offset = ((bi * lut.dimension + gi) * lut.dimension + ri) * 3
        return floatArrayOf(lut.rgbLattice[offset], lut.rgbLattice[offset + 1], lut.rgbLattice[offset + 2])
    }


    private fun persistLibraryAtomic() {
        val bundle = StudioPresetLibraryBundle(
            colorGrades = _colorPresets.value,
            motionTemplates = _motionTemplates.value
        )
        val tmp = File(presetsRootDir, "studio_preset_library.json.tmp")
        tmp.writeText(json.encodeToString(bundle))
        if (!tmp.renameTo(libraryFile)) {
            tmp.copyTo(libraryFile, overwrite = true)
            tmp.delete()
        }
    }
}