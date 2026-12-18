package com.videoeditor.core.render


import android.opengl.GLES30


/**
 * Modular GLSL ES 3.0 3D LUT grading pass extension for GlRenderEngine.
 * Samples a hardware-interpolated GL_TEXTURE_3D color cube at GL_TEXTURE1
 * and blends with uLutIntensity (0.0 .. 1.0) without bloating core EGL setup.
 */
object GlLutShaderExtension {
    const val LUT_FRAGMENT_GLSL_SNIPPET = """
        uniform highp sampler3D uLutTexture3D;
        uniform int uHasLut;
        uniform float uLutIntensity;


        vec3 apply3DLut(vec3 linearRgb) {
            if (uHasLut == 0 || uLutIntensity <= 0.001) return linearRgb;
            vec3 lutCoord = clamp(linearRgb, 0.0, 1.0);
            vec3 graded = texture(uLutTexture3D, lutCoord).rgb;
            return mix(linearRgb, graded, clamp(uLutIntensity, 0.0, 1.0));
        }
    """


    fun bindLutTextureUnit1(lutTexture3DId: Int, intensity: Float, uHasLutLoc: Int, uLutSamplerLoc: Int, uLutIntensityLoc: Int) {
        if (lutTexture3DId != 0 && intensity > 0.001f) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexture3DId)
            GLES30.glUniform1i(uLutSamplerLoc, 1)
            GLES30.glUniform1i(uHasLutLoc, 1)
            GLES30.glUniform1f(uLutIntensityLoc, intensity.coerceIn(0f, 1f))
        } else {
            GLES30.glUniform1i(uHasLutLoc, 0)
            GLES30.glUniform1f(uLutIntensityLoc, 0f)
        }
    }
}