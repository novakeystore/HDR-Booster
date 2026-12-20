package com.ret.hdrbooster

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLDisplay
import android.opengl.GLES30
import android.content.Context
import java.io.BufferedReader

/**
 * EGL preflight for the future 10-bit HDR render path.
 *
 * A successful result only means the EGL implementation advertises the
 * required extensions and exposes a 10-bit config. It is not proof that a
 * complete decoder -> GPU -> HEVC encoder pipeline works.
 */
data class HdrRenderCapability(
    val es3: Boolean,
    val bt2020Pq: Boolean,
    val tenBitConfig: Boolean,
    val explanation: String
) {
    val supported: Boolean get() = es3 && bt2020Pq && tenBitConfig
}

object HdrRenderPreflight {
    fun inspect(): HdrRenderCapability {
        val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) {
            return HdrRenderCapability(false, false, false, "EGL display unavailable")
        }
        val versions = IntArray(2)
        if (!EGL14.eglInitialize(display, versions, 0, versions, 1)) {
            return HdrRenderCapability(false, false, false, "EGL initialization failed")
        }
        try {
            val extensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty()
            // EGL version is not the OpenGL ES version. The config query below
            // explicitly requests an ES3-renderable 10-bit window config.
            val tenBit = hasTenBitConfig(display)
            val bt2020Pq = extensions.split(' ').contains("EGL_EXT_gl_colorspace_bt2020_pq")
            val explanation = when {
                !bt2020Pq -> "EGL_EXT_gl_colorspace_bt2020_pq is not advertised by this device"
                !tenBit -> "No 10-bit EGL window config with OpenGL ES 3 rendering found"
                else -> "10-bit OpenGL ES 3 config and BT.2020 PQ colorspace are available"
            }
            return HdrRenderCapability(tenBit, bt2020Pq, tenBit, explanation)
        } finally {
            EGL14.eglTerminate(display)
        }
    }

    private fun hasTenBitConfig(display: EGLDisplay): Boolean {
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 10,
            EGL14.EGL_GREEN_SIZE, 10,
            EGL14.EGL_BLUE_SIZE, 10,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(32)
        val count = IntArray(1)
        return EGL14.eglChooseConfig(display, attrs, 0, configs, 0, configs.size, count, 0) &&
            count[0] > 0
    }
}

/** Loads the conversion fragment shader from app/src/main/assets/shaders. */
object HdrShaderSource {
    fun loadSdrToHdr10(context: Context): String =
        context.assets.open("shaders/sdr_to_hdr10.frag").bufferedReader().use(BufferedReader::readText)

    fun compileFragmentShader(source: String): Int {
        val shader = GLES30.glCreateShader(GLES30.GL_FRAGMENT_SHADER)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("HDR shader compile failed: $log")
        }
        return shader
    }
}
