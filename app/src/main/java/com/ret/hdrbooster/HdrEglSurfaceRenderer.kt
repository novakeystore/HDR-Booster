package com.ret.hdrbooster

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Renders decoded SurfaceTexture frames into a HEVC encoder input Surface.
 *
 * This is the GPU bridge only. The caller must configure the decoder to output
 * into decoderSurface, drain the encoder, mux audio/video, and validate output.
 * The encoder input surface must support the BT.2020 PQ EGL colorspace.
 */
class HdrEglSurfaceRenderer(
    private val encoderInputSurface: Surface,
    width: Int,
    height: Int,
    private val fragmentShaderSource: String,
    private val peakLuminanceNits: Float,
    private val exposure: Float
) : AutoCloseable {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var context = EGL14.EGL_NO_CONTEXT
    private var windowSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var textureId = 0
    private var positionLocation = -1
    private var texCoordLocation = -1
    private var matrixLocation = -1
    private var peakLocation = -1
    private var exposureLocation = -1
    private val transform = FloatArray(16)
    private val frameBuffer: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(
                -1f, -1f, 0f, 1f,
                 1f, -1f, 1f, 1f,
                -1f,  1f, 0f, 0f,
                 1f,  1f, 1f, 0f
            ))
            position(0)
        }

    val decoderSurfaceTexture: SurfaceTexture
    val decoderSurface: Surface

    init {
        require(width > 0 && height > 0)
        check(display != EGL14.EGL_NO_DISPLAY) { "EGL display unavailable" }
        val versions = IntArray(2)
        check(EGL14.eglInitialize(display, versions, 0, versions, 1)) { "EGL initialize failed" }

        val configAttrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 10,
            EGL14.EGL_GREEN_SIZE, 10,
            EGL14.EGL_BLUE_SIZE, 10,
            EGL14.EGL_ALPHA_SIZE, 2,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<android.opengl.EGLConfig>(32)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, configAttrs, 0, configs, 0, configs.size, count, 0) && count[0] > 0) {
            "No 10-bit EGL window configuration"
        }
        val config = configs[0] ?: error("EGL config missing")
        val contextAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttrs, 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "Could not create GLES 3 context" }

        // EGL_EXT_gl_colorspace_bt2020_pq: create a PQ output surface, not a default SDR surface.
        val surfaceAttrs = intArrayOf(0x309D, 0x3340, EGL14.EGL_NONE)
        windowSurface = EGL14.eglCreateWindowSurface(display, config, encoderInputSurface, surfaceAttrs, 0)
        check(windowSurface != EGL14.EGL_NO_SURFACE) { "Could not create BT.2020 PQ encoder EGL surface" }
        check(EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)) { "Could not make EGL context current" }

        val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
        check(extensions.contains("GL_OES_EGL_image_external_essl3")) {
            "External OES texture extension is unavailable"
        }
        textureId = IntArray(1).also {
            GLES30.glGenTextures(1, it, 0)
        }[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        decoderSurfaceTexture = SurfaceTexture(textureId).apply { setDefaultBufferSize(width, height) }
        decoderSurface = Surface(decoderSurfaceTexture)

        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderSource)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        check(linked[0] == GLES20.GL_TRUE) { "HDR shader link failed: ${GLES20.glGetProgramInfoLog(program)}" }

        positionLocation = GLES20.glGetAttribLocation(program, "aPosition")
        texCoordLocation = GLES20.glGetAttribLocation(program, "aTexCoord")
        matrixLocation = GLES20.glGetUniformLocation(program, "uTextureMatrix")
        peakLocation = GLES20.glGetUniformLocation(program, "uPeakLuminanceNits")
        exposureLocation = GLES20.glGetUniformLocation(program, "uExposure")
    }

    /** Call after decoderSurfaceTexture signals a new frame. */
    fun renderLatestFrame(presentationTimeNs: Long) {
        check(EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)) { "EGL make-current failed" }
        decoderSurfaceTexture.updateTexImage()
        decoderSurfaceTexture.getTransformMatrix(transform)

        GLES20.glViewport(0, 0, EGL14.eglQuerySurfaceWidth(display, windowSurface), EGL14.eglQuerySurfaceHeight(display, windowSurface))
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        frameBuffer.position(0)
        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 16, frameBuffer)
        frameBuffer.position(2)
        GLES20.glEnableVertexAttribArray(texCoordLocation)
        GLES20.glVertexAttribPointer(texCoordLocation, 2, GLES20.GL_FLOAT, false, 16, frameBuffer)
        GLES20.glUniformMatrix4fv(matrixLocation, 1, false, transform, 0)
        GLES20.glUniform1f(peakLocation, peakLuminanceNits)
        GLES20.glUniform1f(exposureLocation, exposure)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGLExt.eglPresentationTimeANDROID(display, windowSurface, presentationTimeNs)
        check(EGL14.eglSwapBuffers(display, windowSurface)) { "EGL swap failed" }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed: $log")
        }
        return shader
    }

    override fun close() {
        try { decoderSurface.release() } catch (_: Exception) { }
        try { decoderSurfaceTexture.release() } catch (_: Exception) { }
        if (display != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (program != 0) GLES20.glDeleteProgram(program)
                if (textureId != 0) GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                if (windowSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, windowSurface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            } catch (_: Exception) { }
        }
    }

    private companion object {
        const val VERTEX_SHADER = """
            #version 300 es
            in vec2 aPosition;
            in vec2 aTexCoord;
            uniform mat4 uTextureMatrix;
            out vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uTextureMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """
    }
}
