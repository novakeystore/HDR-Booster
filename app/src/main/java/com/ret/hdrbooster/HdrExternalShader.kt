package com.ret.hdrbooster

import android.content.Context
import android.opengl.GLES30

/**
 * Compiles the decoder-SurfaceTexture compatible fragment shader.
 * Requires a current GLES 3 context and GL_OES_EGL_image_external_essl3.
 */
object HdrExternalShader {
    fun load(context: Context): String =
        context.assets.open("shaders/sdr_to_hdr10_external.frag")
            .bufferedReader()
            .use { it.readText() }

    fun compile(source: String): Int {
        val shader = GLES30.glCreateShader(GLES30.GL_FRAGMENT_SHADER)
        check(shader != 0) { "Could not allocate HDR fragment shader" }
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)

        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] != GLES30.GL_TRUE) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("External HDR shader compilation failed: $log")
        }
        return shader
    }

    fun requireExternalTextureSupport(): Boolean =
        GLES30.glGetString(GLES30.GL_EXTENSIONS)
            ?.contains("GL_OES_EGL_image_external_essl3") == true
}
