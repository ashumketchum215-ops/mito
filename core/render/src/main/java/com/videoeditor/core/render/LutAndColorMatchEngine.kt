package com.videoeditor.core.render


import android.graphics.Bitmap
import android.opengl.GLES30
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt


data class Lut3DAsset(
    val lutId: String,
    val title: String,
    val dimension: Int,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
    val rgbLattice: FloatArray
)


data class ColorMatchGrade(
    val brightnessDelta: Float,
    val contrastScale: Float,
    val saturationScale: Float,
    val temperatureShift: Float,
    val confidenceScore: Float
)


class LutAndColorMatchManager {
    private val loadedLuts = mutableMapOf<String, Lut3DAsset>()
    private val glTextureIds = mutableMapOf<String, Int>()


    init { registerBuiltInLuts() }


    fun getAvailableLuts(): List<Lut3DAsset> = loadedLuts.values.toList()
    fun getLut(lutId: String): Lut3DAsset? = loadedLuts[lutId]


    fun importCubeLutFile(lutId: String, cubeFile: File): Lut3DAsset {
        var title = cubeFile.nameWithoutExtension
        var size = 0
        var domainMin = floatArrayOf(0f, 0f, 0f)
        var domainMax = floatArrayOf(1f, 1f, 1f)
        val entries = ArrayList<Float>()


        BufferedReader(FileReader(cubeFile)).use { reader ->
            reader.forEachLine { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                when {
                    line.startsWith("TITLE") -> title = line.removePrefix("TITLE").trim().trim('"')
                    line.startsWith("LUT_3D_SIZE") -> size = line.removePrefix("LUT_3D_SIZE").trim().toIntOrNull() ?: 0
                    line.startsWith("DOMAIN_MIN") -> {
                        val p = line.removePrefix("DOMAIN_MIN").trim().split(Regex("\\s+"))
                        if (p.size >= 3) domainMin = floatArrayOf(p[0].toFloat(), p[1].toFloat(), p[2].toFloat())
                    }
                    line.startsWith("DOMAIN_MAX") -> {
                        val p = line.removePrefix("DOMAIN_MAX").trim().split(Regex("\\s+"))
                        if (p.size >= 3) domainMax = floatArrayOf(p[0].toFloat(), p[1].toFloat(), p[2].toFloat())
                    }
                    else -> {
                        val p = line.split(Regex("\\s+"))
                        if (p.size >= 3) {
                            val r = p[0].toFloatOrNull(); val g = p[1].toFloatOrNull(); val b = p[2].toFloatOrNull()
                            if (r != null && g != null && b != null) {
                                entries.add(r.coerceIn(0f, 1f))
                                entries.add(g.coerceIn(0f, 1f))
                                entries.add(b.coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }
        }


        require(size in 2..65 && entries.size == size * size * size * 3) {
            "Invalid .cube 3D LUT: expected " + (size * size * size * 3) + " floats, got " + entries.size
        }


        val asset = Lut3DAsset(lutId, title, size, domainMin, domainMax, entries.toFloatArray())
        loadedLuts[lutId] = asset
        return asset
    }


    fun getOrUploadGlTexture3D(lutId: String): Int {
        glTextureIds[lutId]?.let { if (it != 0) return it }
        val asset = loadedLuts[lutId] ?: return 0
        val dim = asset.dimension
        val rgbaBytes = ByteBuffer.allocateDirect(dim * dim * dim * 4).order(ByteOrder.nativeOrder())
        var idx = 0
        for (i in 0 until dim * dim * dim) {
            rgbaBytes.put((asset.rgbLattice[idx++] * 255f).toInt().coerceIn(0, 255).toByte())
            rgbaBytes.put((asset.rgbLattice[idx++] * 255f).toInt().coerceIn(0, 255).toByte())
            rgbaBytes.put((asset.rgbLattice[idx++] * 255f).toInt().coerceIn(0, 255).toByte())
            rgbaBytes.put(255.toByte())
        }
        rgbaBytes.position(0)


        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, tex[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, dim, dim, dim, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rgbaBytes)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        glTextureIds[lutId] = tex[0]
        return tex[0]
    }


    fun computeAiColorMatch(referenceFrame: Bitmap, targetFrame: Bitmap): ColorMatchGrade {
        val refStats = extractColorStats(referenceFrame)
        val tgtStats = extractColorStats(targetFrame)
        val lumaShift = (refStats.meanLuma - tgtStats.meanLuma).coerceIn(-0.35f, 0.35f)
        val contrastRatio = if (tgtStats.stdLuma > 0.02f) (refStats.stdLuma / tgtStats.stdLuma).coerceIn(0.65f, 1.55f) else 1f
        val satRatio = if (tgtStats.meanChroma > 0.02f) (refStats.meanChroma / tgtStats.meanChroma).coerceIn(0.55f, 1.65f) else 1f
        val wbShift = ((refStats.warmthBias - tgtStats.warmthBias) * 2.4f).coerceIn(-0.75f, 0.75f)
        val deltaMag = abs(lumaShift) + abs(contrastRatio - 1f) * 0.5f + abs(wbShift) * 0.4f
        val confidence = (1f - (deltaMag * 0.45f)).coerceIn(0.55f, 0.98f)
        return ColorMatchGrade(lumaShift, contrastRatio, satRatio, wbShift, confidence)
    }


    private data class FrameColorStats(val meanLuma: Float, val stdLuma: Float, val meanChroma: Float, val warmthBias: Float)


    private fun extractColorStats(bmp: Bitmap): FrameColorStats {
        val stepX = (bmp.width / 48).coerceAtLeast(1)
        val stepY = (bmp.height / 48).coerceAtLeast(1)
        var sumLuma = 0.0; var sumLumaSq = 0.0; var sumChroma = 0.0; var sumWarmth = 0.0; var count = 0
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val px = bmp.getPixel(x, y)
                val r = ((px shr 16) and 0xFF) / 255f
                val g = ((px shr 8) and 0xFF) / 255f
                val b = (px and 0xFF) / 255f
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val chroma = max(r, max(g, b)) - min(r, min(g, b))
                sumLuma += luma; sumLumaSq += luma * luma; sumChroma += chroma; sumWarmth += (r - b); count++
                x += stepX
            }
            y += stepY
        }
        val n = max(1, count).toDouble()
        val meanL = (sumLuma / n).toFloat()
        val variance = max(0.0, (sumLumaSq / n) - (meanL * meanL))
        return FrameColorStats(meanL, sqrt(variance).toFloat(), (sumChroma / n).toFloat(), (sumWarmth / n).toFloat())
    }


    private fun registerBuiltInLuts() {
        loadedLuts["lut_kodak_2383"] = generateProceduralLut("lut_kodak_2383", "Kodak 2383 Print", 17) { r, g, b ->
            floatArrayOf((r * 1.06f).coerceIn(0f, 1f), (g * 0.99f + 0.01f).coerceIn(0f, 1f), (b * 0.91f + 0.02f).coerceIn(0f, 1f))
        }
        loadedLuts["lut_rec709_filmic"] = generateProceduralLut("lut_rec709_filmic", "Rec.709 Log-to-Linear", 17) { r, g, b ->
            fun sCurve(v: Float): Float = (v * v * (3f - 2f * v)).coerceIn(0f, 1f)
            floatArrayOf(sCurve(r), sCurve(g), sCurve(b))
        }
        loadedLuts["lut_bleach_bypass"] = generateProceduralLut("lut_bleach_bypass", "Silver Bleach Bypass", 17) { r, g, b ->
            val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val cLuma = ((luma - 0.5f) * 1.35f + 0.5f).coerceIn(0f, 1f)
            floatArrayOf((r * 0.45f + cLuma * 0.55f).coerceIn(0f, 1f), (g * 0.45f + cLuma * 0.55f).coerceIn(0f, 1f), (b * 0.45f + cLuma * 0.55f).coerceIn(0f, 1f))
        }
    }


    private fun generateProceduralLut(id: String, title: String, dim: Int, transform: (Float, Float, Float) -> FloatArray): Lut3DAsset {
        val data = FloatArray(dim * dim * dim * 3)
        var ptr = 0
        for (bIdx in 0 until dim) for (gIdx in 0 until dim) for (rIdx in 0 until dim) {
            val rgb = transform(rIdx / (dim - 1f), gIdx / (dim - 1f), bIdx / (dim - 1f))
            data[ptr++] = rgb[0]; data[ptr++] = rgb[1]; data[ptr++] = rgb[2]
        }
        return Lut3DAsset(id, title, dim, rgbLattice = data)
    }


    fun releaseGlTextures() {
        val ids = glTextureIds.values.filter { it != 0 }.toIntArray()
        if (ids.isNotEmpty()) GLES30.glDeleteTextures(ids.size, ids, 0)
        glTextureIds.clear()
    }
}