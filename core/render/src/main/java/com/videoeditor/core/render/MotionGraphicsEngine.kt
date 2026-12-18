package com.videoeditor.core.render


import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.opengl.Matrix
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin


/**
 * Kinetic typography entrance/exit animation curves.
 */
enum class TextAnimationPreset(val displayName: String) {
    NONE("Static"),
    TYPEWRITER("Typewriter Reveal"),
    SPRING_POP("Spring Scale Pop"),
    SLIDE_UP_MASK("Kinetic Slide Up"),
    GLITCH_FLICKER("Cyber Glitch Flicker"),
    WAVE_BOUNCE("Per-Char Wave Bounce"),
    FADE_TRACKING("Cinematic Tracking Expand")
}


/**
 * Ready-to-use lower-thirds, title cards, callouts, and social badge templates.
 */
enum class GraphicDesignPreset(val displayName: String) {
    NONE("Clean Text Only"),
    LOWER_THIRD_MODERN("Modern Lower Third"),
    NEON_PILL_BADGE("Neon Glow Pill"),
    EDITORIAL_BOX_TITLE("Editorial Framed Title"),
    BROADCAST_BREAKING_BAR("Broadcast Accent Bar"),
    GRADIENT_GLASS_CARD("Frosted Gradient Card")
}


/**
 * Complete per-overlay motion graphics customization model.
 */
data class MotionGraphicSpec(
    val overlayId: String,
    val text: String,
    val subtitle: String = "",
    val timelineStartMs: Long,
    val durationMs: Long,
    // Typography customization
    val fontFamily: String = "sans-serif-black",
    val isBold: Boolean = true,
    val isItalic: Boolean = false,
    val fontSizeSp: Float = 44f,
    val letterSpacingEm: Float = 0.04f,
    val lineHeightMultiplier: Float = 1.15f,
    // Color & Stroke/Shadow styling
    val textColorArgb: Int = 0xFFFFFFFF.toInt(),
    val accentColorArgb: Int = 0xFF3B82F6.toInt(),
    val secondaryColorArgb: Int = 0xFF8B5CF6.toInt(),
    val backgroundColorArgb: Int = 0xCC0F172A.toInt(),
    val strokeColorArgb: Int = 0xFF000000.toInt(),
    val strokeWidthPx: Float = 4f,
    val shadowRadiusPx: Float = 10f,
    val cornerRadiusPx: Float = 24f,
    val paddingHorizontalPx: Float = 36f,
    val paddingVerticalPx: Float = 20f,
    // Spatial transform & keyframeable layout
    val normalizedX: Float = 0.5f,          // 0.0 .. 1.0 screen anchor X
    val normalizedY: Float = 0.80f,         // 0.0 .. 1.0 screen anchor Y
    val scale: Float = 1f,
    val rotationDeg: Float = 0f,
    val opacity: Float = 1f,
    // Animation curves & presets
    val textAnimation: TextAnimationPreset = TextAnimationPreset.SPRING_POP,
    val graphicPreset: GraphicDesignPreset = GraphicDesignPreset.LOWER_THIRD_MODERN,
    val introDurationMs: Long = 450L,
    val outroDurationMs: Long = 350L
)


data class EvaluatedMotionFrame(
    val bitmap: Bitmap,
    val mvpMatrix: FloatArray,
    val effectiveOpacity: Float
)


/**
 * Software-to-GL texture motion graphics engine rendering crisp vector typography,
 * graphic design templates, and frame-accurate kinetic text animations into RGBA textures
 * composited by GlRenderEngine.
 */
class MotionGraphicsEngine(
    private val canvasWidth: Int = 1080,
    private val canvasHeight: Int = 1920
) {
    private val reusableBitmap: Bitmap = Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(reusableBitmap)


    fun renderGraphicFrame(spec: MotionGraphicSpec, timelineMs: Long): EvaluatedMotionFrame? {
        val elapsedMs = timelineMs - spec.timelineStartMs
        if (elapsedMs < 0L || elapsedMs > spec.durationMs) return null


        val remainingMs = spec.durationMs - elapsedMs
        val introT = if (spec.introDurationMs > 0L) (elapsedMs.toFloat() / spec.introDurationMs).coerceIn(0f, 1f) else 1f
        val outroT = if (spec.outroDurationMs > 0L) (remainingMs.toFloat() / spec.outroDurationMs).coerceIn(0f, 1f) else 1f
        val envelopeT = min(introT, outroT)


        reusableBitmap.eraseColor(0x00000000)


        // Evaluate animation transforms
        var animScale = 1f
        var animOffsetY = 0f
        var animAlpha = 1f
        var visibleChars = spec.text.length
        var dynamicLetterSpacing = spec.letterSpacingEm


        when (spec.textAnimation) {
            TextAnimationPreset.NONE -> Unit
            TextAnimationPreset.TYPEWRITER -> {
                val charProgress = if (elapsedMs < spec.introDurationMs * 1.5f) {
                    (elapsedMs.toFloat() / max(1L, (spec.introDurationMs * 1.5f).toLong())).coerceIn(0f, 1f)
                } else 1f
                visibleChars = (spec.text.length * charProgress).toInt().coerceIn(0, spec.text.length)
                animAlpha = outroT
            }
            TextAnimationPreset.SPRING_POP -> {
                val spring = easeOutBack(introT)
                animScale = (0.35f + 0.65f * spring) * (0.85f + 0.15f * outroT)
                animAlpha = envelopeT
            }
            TextAnimationPreset.SLIDE_UP_MASK -> {
                val eased = 1f - (1f - introT).pow(3)
                animOffsetY = (1f - eased) * 90f - (1f - outroT) * 50f
                animAlpha = envelopeT
            }
            TextAnimationPreset.GLITCH_FLICKER -> {
                val flicker = if (introT < 0.85f && ((elapsedMs / 35L) % 2L == 0L)) 0.35f else 1f
                animAlpha = flicker * outroT
                animOffsetY = if (introT < 0.85f) sin(elapsedMs * 0.2f) * 14f else 0f
            }
            TextAnimationPreset.WAVE_BOUNCE -> {
                animAlpha = envelopeT
            }
            TextAnimationPreset.FADE_TRACKING -> {
                val eased = 1f - (1f - introT).pow(2)
                dynamicLetterSpacing = spec.letterSpacingEm + (1f - eased) * 0.32f
                animAlpha = envelopeT
            }
        }


        val styleBits = when {
            spec.isBold && spec.isItalic -> Typeface.BOLD_ITALIC
            spec.isBold -> Typeface.BOLD
            spec.isItalic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val typeface = Typeface.create(spec.fontFamily, styleBits)
        val scaledFontPx = spec.fontSizeSp * (canvasWidth / 412f)


        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            textSize = scaledFontPx
            color = spec.textColorArgb
            letterSpacing = dynamicLetterSpacing
            textAlign = Paint.Align.CENTER
            if (spec.shadowRadiusPx > 0f) {
                setShadowLayer(spec.shadowRadiusPx, 0f, 4f, 0xAA000000.toInt())
            }
        }


        val strokePaint = Paint(textPaint).apply {
            style = Paint.Style.STROKE
            strokeWidth = spec.strokeWidthPx
            color = spec.strokeColorArgb
            clearShadowLayer()
        }


        val renderedTitle = spec.text.take(visibleChars)
        val titleWidth = textPaint.measureText(spec.text.ifEmpty { " " })
        val subPaint = Paint(textPaint).apply {
            textSize = scaledFontPx * 0.56f
            alpha = 220
        }
        val subWidth = if (spec.subtitle.isNotBlank()) subPaint.measureText(spec.subtitle) else 0f
        val contentWidth = max(titleWidth, subWidth)
        val contentHeight = scaledFontPx * spec.lineHeightMultiplier +
            if (spec.subtitle.isNotBlank()) scaledFontPx * 0.85f else 0f


        val anchorX = spec.normalizedX * canvasWidth
        val anchorY = spec.normalizedY * canvasHeight + animOffsetY
        val boxHalfW = contentWidth * 0.5f + spec.paddingHorizontalPx
        val boxHalfH = contentHeight * 0.5f + spec.paddingVerticalPx
        val cardRect = RectF(anchorX - boxHalfW, anchorY - boxHalfH, anchorX + boxHalfW, anchorY + boxHalfH)


        canvas.save()
        canvas.scale(animScale, animScale, anchorX, anchorY)


        // 1. Render Graphic Design Preset Backdrop
        drawGraphicTemplate(canvas, spec, cardRect, introT)


        // 2. Render Title (with optional per-character wave bounce)
        val baselineY = if (spec.subtitle.isNotBlank()) anchorY - scaledFontPx * 0.12f else anchorY + scaledFontPx * 0.34f
        if (spec.textAnimation == TextAnimationPreset.WAVE_BOUNCE && renderedTitle.isNotEmpty()) {
            var cursorX = anchorX - textPaint.measureText(renderedTitle) * 0.5f
            renderedTitle.forEachIndexed { idx, ch ->
                val s = ch.toString()
                val cw = textPaint.measureText(s)
                val waveY = sin((elapsedMs / 140.0) + idx * 0.65).toFloat() * 14f * (1f - introT * 0.5f)
                if (spec.strokeWidthPx > 0f) canvas.drawText(s, cursorX + cw * 0.5f, baselineY + waveY, strokePaint)
                canvas.drawText(s, cursorX + cw * 0.5f, baselineY + waveY, textPaint)
                cursorX += cw
            }
        } else {
            if (spec.strokeWidthPx > 0f) canvas.drawText(renderedTitle, anchorX, baselineY, strokePaint)
            canvas.drawText(renderedTitle, anchorX, baselineY, textPaint)
        }


        // 3. Render Optional Subtitle
        if (spec.subtitle.isNotBlank()) {
            val subY = baselineY + scaledFontPx * 0.72f
            canvas.drawText(spec.subtitle, anchorX, subY, subPaint)
        }


        canvas.restore()


        val mvp = FloatArray(16).apply {
            Matrix.setIdentityM(this, 0)
            Matrix.rotateM(this, 0, spec.rotationDeg, 0f, 0f, 1f)
            Matrix.scaleM(this, 0, spec.scale, spec.scale, 1f)
        }


        return EvaluatedMotionFrame(
            bitmap = reusableBitmap,
            mvpMatrix = mvp,
            effectiveOpacity = (spec.opacity * animAlpha).coerceIn(0f, 1f)
        )
    }


    private fun drawGraphicTemplate(canvas: Canvas, spec: MotionGraphicSpec, rect: RectF, introT: Float) {
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = spec.accentColorArgb }


        when (spec.graphicPreset) {
            GraphicDesignPreset.NONE -> Unit
            GraphicDesignPreset.LOWER_THIRD_MODERN -> {
                bgPaint.color = spec.backgroundColorArgb
                canvas.drawRoundRect(rect, spec.cornerRadiusPx, spec.cornerRadiusPx, bgPaint)
                val barRect = RectF(rect.left, rect.top, rect.left + 14f, rect.bottom)
                canvas.drawRoundRect(barRect, 8f, 8f, accentPaint)
            }
            GraphicDesignPreset.NEON_PILL_BADGE -> {
                bgPaint.color = spec.backgroundColorArgb
                val radius = rect.height() * 0.5f
                canvas.drawRoundRect(rect, radius, radius, bgPaint)
                val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 5f
                    color = spec.accentColorArgb
                    setShadowLayer(18f, 0f, 0f, spec.accentColorArgb)
                }
                canvas.drawRoundRect(rect, radius, radius, borderPaint)
            }
            GraphicDesignPreset.EDITORIAL_BOX_TITLE -> {
                bgPaint.color = spec.backgroundColorArgb
                canvas.drawRect(rect, bgPaint)
                val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 4f
                    color = spec.textColorArgb
                }
                canvas.drawRect(rect, border)
            }
            GraphicDesignPreset.BROADCAST_BREAKING_BAR -> {
                val wipeRight = rect.left + rect.width() * introT
                bgPaint.color = spec.accentColorArgb
                canvas.drawRect(RectF(rect.left, rect.top, wipeRight, rect.bottom), bgPaint)
            }
            GraphicDesignPreset.GRADIENT_GLASS_CARD -> {
                bgPaint.shader = LinearGradient(
                    rect.left, rect.top, rect.right, rect.bottom,
                    spec.accentColorArgb, spec.secondaryColorArgb, Shader.TileMode.CLAMP
                )
                bgPaint.alpha = 215
                canvas.drawRoundRect(rect, spec.cornerRadiusPx, spec.cornerRadiusPx, bgPaint)
            }
        }
    }


    fun uploadBitmapToRgbaTexture(textureId: Int, bitmap: Bitmap) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
    }


    private fun easeOutBack(x: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        return 1f + c3 * (x - 1f).pow(3) + c1 * (x - 1f).pow(2)
    }
}