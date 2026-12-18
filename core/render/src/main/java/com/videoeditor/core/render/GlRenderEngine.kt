package com.videoeditor.core.render


import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit


/**
 * Built-in GPU shader effect presets applied per video/overlay layer in OpenGL ES 3.0.
 */
enum class VideoEffectPreset(val shaderModeId: Int, val displayName: String) {
    NONE(0, "Original"),
    CINEMATIC_TEAL_ORANGE(1, "Teal & Orange"),
    FILM_NOIR(2, "Film Noir"),
    VHS_RETRO(3, "VHS Retro"),
    CHROMATIC_ABERRATION(4, "Chromatic Glitch"),
    VIGNETTE_WARM(5, "Warm Vintage"),
    DREAMY_BLOOM(6, "Soft Glow")
}


/**
 * Per-clip real-time GPU shader & transform parameters.
 */
data class LayerRenderParams(
    val oesTextureId: Int,
    val stMatrix: FloatArray,
    val mvpMatrix: FloatArray = FloatArray(16).apply { Matrix.setIdentityM(this, 0) },
    val opacity: Float = 1f,
    val brightness: Float = 0f,       // -1.0 .. +1.0
    val contrast: Float = 1f,         // 0.0 .. 2.0
    val saturation: Float = 1f,       // 0.0 .. 2.0
    val temperature: Float = 0f,      // -1.0 (cool) .. +1.0 (warm)
    val vignette: Float = 0f,         // 0.0 .. 1.0
    val blurRadius: Float = 0f,       // 0.0 .. 1.0
    val effectPreset: VideoEffectPreset = VideoEffectPreset.NONE,
    val effectIntensity: Float = 1f,  // 0.0 .. 1.0
    val timeSec: Float = 0f
) {
    companion object {
        fun buildTransformMatrix(
            scaleX: Float = 1f,
            scaleY: Float = 1f,
            rotationDeg: Float = 0f,
            translateX: Float = 0f,
            translateY: Float = 0f
        ): FloatArray {
            val m = FloatArray(16)
            Matrix.setIdentityM(m, 0)
            Matrix.translateM(m, 0, translateX, translateY, 0f)
            Matrix.rotateM(m, 0, rotationDeg, 0f, 0f, 1f)
            Matrix.scaleM(m, 0, scaleX, scaleY, 1f)
            return m
        }
    }
}


/**
 * Hardware-accelerated OpenGL ES 3.0 multi-layer compositor with custom GLSL 300 es
 * color grading, procedural video effect shaders, and dual-surface preview/export output.
 */
class GlRenderEngine {
    private val renderThread = HandlerThread("EditorGlRenderThread").apply { start() }
    val handler = Handler(renderThread.looper)


    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE


    private var programId = 0
    private var vaoId = 0
    private var vboId = 0
    private var isEglReady = false


    // Cached uniform locations
    private var uMvpMatrixLoc = -1
    private var uStMatrixLoc = -1
    private var uOpacityLoc = -1
    private var uColorGradeLoc = -1
    private var uTemperatureLoc = -1
    private var uVignetteLoc = -1
    private var uEffectModeLoc = -1
    private var uEffectIntensityLoc = -1
    private var uTimeSecLoc = -1


    fun initEgl(previewOutput: Surface) {
        handler.post {
            if (isEglReady) {
                if (previewSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, previewSurface)
                }
                previewSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, eglConfig, previewOutput, intArrayOf(EGL14.EGL_NONE), 0
                )
                EGL14.eglMakeCurrent(eglDisplay, previewSurface, previewSurface, eglContext)
                return@post
            }


            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            EGL14.eglInitialize(eglDisplay, version, 0, version, 1)


            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGLExt.EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, numConfigs, 0)
            eglConfig = configs[0] ?: error("No compatible EGLConfig found")


            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            previewSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, eglConfig, previewOutput, intArrayOf(EGL14.EGL_NONE), 0
            )
            EGL14.eglMakeCurrent(eglDisplay, previewSurface, previewSurface, eglContext)


            initShadersAndGeometry()
            isEglReady = true
        }
    }


    fun attachEncoderSurface(encoderInputSurface: Surface?) {
        val latch = CountDownLatch(1)
        handler.post {
            try {
                if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, encoderSurface)
                    encoderSurface = EGL14.EGL_NO_SURFACE
                }
                if (encoderInputSurface != null && eglConfig != null) {
                    encoderSurface = EGL14.eglCreateWindowSurface(
                        eglDisplay, eglConfig, encoderInputSurface, intArrayOf(EGL14.EGL_NONE), 0
                    )
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
    }


    fun createDecoderSurfaceTexture(onTextureReady: (Int, SurfaceTexture) -> Unit) {
        handler.post {
            val tex = IntArray(1)
            GLES30.glGenTextures(1, tex, 0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            onTextureReady(tex[0], SurfaceTexture(tex[0]))
        }
    }


    fun renderFrame(
        layers: List<LayerRenderParams>,
        presentationTimeNs: Long,
        viewportWidth: Int = 1080,
        viewportHeight: Int = 1920,
        renderToEncoder: Boolean = false
    ) {
        handler.post {
            val target = if (renderToEncoder && encoderSurface != EGL14.EGL_NO_SURFACE) encoderSurface else previewSurface
            if (target == EGL14.EGL_NO_SURFACE || programId == 0) return@post


            EGL14.eglMakeCurrent(eglDisplay, target, target, eglContext)
            GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
            GLES30.glClearColor(0.04f, 0.04f, 0.06f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)


            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)


            GLES30.glUseProgram(programId)
            GLES30.glBindVertexArray(vaoId)


            for (layer in layers) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, layer.oesTextureId)


                GLES30.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, layer.mvpMatrix, 0)
                GLES30.glUniformMatrix4fv(uStMatrixLoc, 1, false, layer.stMatrix, 0)
                GLES30.glUniform1f(uOpacityLoc, layer.opacity)
                GLES30.glUniform3f(uColorGradeLoc, layer.brightness, layer.contrast, layer.saturation)
                GLES30.glUniform1f(uTemperatureLoc, layer.temperature)
                GLES30.glUniform1f(uVignetteLoc, layer.vignette)
                GLES30.glUniform1i(uEffectModeLoc, layer.effectPreset.shaderModeId)
                GLES30.glUniform1f(uEffectIntensityLoc, layer.effectIntensity)
                GLES30.glUniform1f(uTimeSecLoc, layer.timeSec)


                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            }


            GLES30.glBindVertexArray(0)


            if (renderToEncoder && encoderSurface != EGL14.EGL_NO_SURFACE) {
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderSurface, presentationTimeNs)
            }
            EGL14.eglSwapBuffers(eglDisplay, target)
        }
    }


    private fun initShadersAndGeometry() {
        val vertices = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
        val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(vertices); position(0) }


        val vaos = IntArray(1)
        val vbos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        GLES30.glGenBuffers(1, vbos, 0)
        vaoId = vaos[0]
        vboId = vbos[0]


        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.size * 4, quadBuffer, GLES30.GL_STATIC_DRAW)


        val stride = 4 * 4
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, stride, 2 * 4)
        GLES30.glBindVertexArray(0)


        val vs = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        programId = GLES30.glCreateProgram().also {
            GLES30.glAttachShader(it, vs)
            GLES30.glAttachShader(it, fs)
            GLES30.glLinkProgram(it)
            val linkStatus = IntArray(1)
            GLES30.glGetProgramiv(it, GLES30.GL_LINK_STATUS, linkStatus, 0)
            if (linkStatus[0] == 0) {
                val log = GLES30.glGetProgramInfoLog(it)
                GLES30.glDeleteProgram(it)
                error("GLSL program link failed: $log")
            }
        }


        uMvpMatrixLoc = GLES30.glGetUniformLocation(programId, "uMvpMatrix")
        uStMatrixLoc = GLES30.glGetUniformLocation(programId, "uStMatrix")
        uOpacityLoc = GLES30.glGetUniformLocation(programId, "uOpacity")
        uColorGradeLoc = GLES30.glGetUniformLocation(programId, "uColorGrade")
        uTemperatureLoc = GLES30.glGetUniformLocation(programId, "uTemperature")
        uVignetteLoc = GLES30.glGetUniformLocation(programId, "uVignette")
        uEffectModeLoc = GLES30.glGetUniformLocation(programId, "uEffectMode")
        uEffectIntensityLoc = GLES30.glGetUniformLocation(programId, "uEffectIntensity")
        uTimeSecLoc = GLES30.glGetUniformLocation(programId, "uTimeSec")
    }


    private fun compileShader(type: Int, src: String): Int = GLES30.glCreateShader(type).also { shader ->
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            error("GLSL shader compile failed: $log")
        }
    }


    fun release() {
        handler.post {
            if (programId != 0) GLES30.glDeleteProgram(programId)
            if (vboId != 0) GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0)
            if (vaoId != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
            if (previewSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, previewSurface)
            if (encoderSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, encoderSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
            renderThread.quitSafely()
        }
    }


    companion object {
        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aTexCoord;
            uniform mat4 uMvpMatrix;
            uniform mat4 uStMatrix;
            out vec2 vTexCoord;
            out vec2 vScreenUv;
            void main() {
                gl_Position = uMvpMatrix * vec4(aPos, 0.0, 1.0);
                vTexCoord = (uStMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
                vScreenUv = aTexCoord;
            }
        """


        private const val FRAGMENT_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;


            in vec2 vTexCoord;
            in vec2 vScreenUv;


            uniform samplerExternalOES uTexture;
            uniform float uOpacity;
            uniform vec3 uColorGrade;      // x=brightness, y=contrast, z=saturation
            uniform float uTemperature;    // -1.0 cool .. +1.0 warm
            uniform float uVignette;       // 0.0 .. 1.0
            uniform int uEffectMode;       // 0..6 VideoEffectPreset
            uniform float uEffectIntensity;// 0.0 .. 1.0
            uniform float uTimeSec;


            out vec4 fragColor;


            float hash(vec2 p) {
                return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453123);
            }


            vec3 applyEffectPreset(vec3 baseRgb, vec2 uv) {
                vec3 fx = baseRgb;
                if (uEffectMode == 1) {
                    // 1: CINEMATIC TEAL & ORANGE SPLIT TONING
                    float luma = dot(baseRgb, vec3(0.2126, 0.7152, 0.0722));
                    vec3 shadows = vec3(0.05, 0.24, 0.30);
                    vec3 highlights = vec3(1.00, 0.62, 0.32);
                    vec3 graded = mix(baseRgb * shadows * 2.2, baseRgb * highlights * 1.25, smoothstep(0.18, 0.82, luma));
                    fx = mix(baseRgb, graded, 0.75);
                } else if (uEffectMode == 2) {
                    // 2: HIGH-CONTRAST FILM NOIR + SILVER GRAIN
                    float luma = dot(baseRgb, vec3(0.299, 0.587, 0.114));
                    float crunched = smoothstep(0.12, 0.88, luma);
                    float grain = (hash(uv * 800.0 + fract(uTimeSec * 24.0)) - 0.5) * 0.07;
                    fx = vec3(crunched + grain);
                } else if (uEffectMode == 3) {
                    // 3: VHS RETRO SCANLINES + HORIZONTAL JITTER + BLEED
                    float scanline = 0.90 + 0.10 * sin(uv.y * 720.0 + uTimeSec * 12.0);
                    float jitter = (hash(vec2(floor(uv.y * 180.0), floor(uTimeSec * 30.0))) - 0.5) * 0.008;
                    float r = texture(uTexture, clamp(uv + vec2(jitter + 0.004, 0.0), 0.0, 1.0)).r;
                    float g = texture(uTexture, clamp(uv + vec2(jitter, 0.0), 0.0, 1.0)).g;
                    float b = texture(uTexture, clamp(uv + vec2(jitter - 0.004, 0.0), 0.0, 1.0)).b;
                    fx = vec3(r, g, b) * scanline;
                } else if (uEffectMode == 4) {
                    // 4: CHROMATIC ABERRATION PULSE
                    float pulse = 0.006 + 0.008 * abs(sin(uTimeSec * 4.5));
                    vec2 dir = (uv - 0.5) * pulse * 2.0;
                    float r = texture(uTexture, clamp(uv + dir, 0.0, 1.0)).r;
                    float g = baseRgb.g;
                    float b = texture(uTexture, clamp(uv - dir, 0.0, 1.0)).b;
                    fx = vec3(r, g, b);
                } else if (uEffectMode == 5) {
                    // 5: WARM VINTAGE KODAK TONE
                    vec3 warm = vec3(
                        baseRgb.r * 1.12 + 0.03,
                        baseRgb.g * 1.03 + 0.015,
                        baseRgb.b * 0.86 + 0.02
                    );
                    fx = warm;
                } else if (uEffectMode == 6) {
                    // 6: SOFT DREAMY BLOOM (5-TAP KERNEL)
                    vec2 texel = vec2(0.0035, 0.0035);
                    vec3 blur = baseRgb * 0.40;
                    blur += texture(uTexture, clamp(uv + vec2( texel.x,  texel.y), 0.0, 1.0)).rgb * 0.15;
                    blur += texture(uTexture, clamp(uv + vec2(-texel.x,  texel.y), 0.0, 1.0)).rgb * 0.15;
                    blur += texture(uTexture, clamp(uv + vec2( texel.x, -texel.y), 0.0, 1.0)).rgb * 0.15;
                    blur += texture(uTexture, clamp(uv + vec2(-texel.x, -texel.y), 0.0, 1.0)).rgb * 0.15;
                    fx = max(baseRgb, blur * 1.08);
                }
                return mix(baseRgb, fx, clamp(uEffectIntensity, 0.0, 1.0));
            }


            void main() {
                vec4 sampled = texture(uTexture, vTexCoord);
                vec3 rgb = applyEffectPreset(sampled.rgb, vTexCoord);


                // Temperature shift (-1 cool blue .. +1 warm amber)
                rgb.r += uTemperature * 0.12;
                rgb.b -= uTemperature * 0.12;


                // Brightness & Contrast
                rgb = rgb + vec3(uColorGrade.x);
                rgb = (rgb - 0.5) * uColorGrade.y + 0.5;


                // Rec.709 Saturation
                float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
                rgb = mix(vec3(luma), rgb, uColorGrade.z);


                // Smooth radial vignette
                if (uVignette > 0.001) {
                    float dist = distance(vScreenUv, vec2(0.5));
                    float vig = smoothstep(0.85, 0.25, dist * (0.75 + uVignette * 0.85));
                    rgb *= mix(1.0, vig, uVignette);
                }


                fragColor = vec4(clamp(rgb, 0.0, 1.0), sampled.a * uOpacity);
            }
        """
    }
}