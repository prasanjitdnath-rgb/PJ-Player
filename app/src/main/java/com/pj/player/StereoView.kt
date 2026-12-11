package com.pj.player

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** 3D modes. */
object Stereo {
    const val OFF = 0
    const val TWO_SIDE = 1   // one picture per eye, side by side (VR / Cardboard viewer)
    const val ANAGLYPH = 2   // red / blue overlay for anaglyph glasses
}

/**
 * Draws the ExoPlayer video through our own OpenGL surface so the two eye images can be placed side by side or overlaid red/blue.
 * Normal 2D videos work too (both eyes get the picture, with an adjustable depth shift); videos that are already
 * Side-by-Side 3D use their left/right halves.
 */
class StereoGlView(ctx: Context) : GLSurfaceView(ctx) {
    var onSurface: ((Surface) -> Unit)? = null
    private val renderer = StereoRenderer(
        onNewSurface = { s -> post { onSurface?.invoke(s) } },
        requestRender = { requestRender() },
    )

    init {
        setEGLContextClientVersion(2)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun configure(mode: Int, sourceIsSbs: Boolean, depth: Float, swap: Boolean, videoW: Int, videoH: Int) {
        renderer.mode = mode
        renderer.sbs = sourceIsSbs
        renderer.depth = depth
        renderer.swap = swap
        renderer.videoW = videoW
        renderer.videoH = videoH
        requestRender()
    }

    fun release() { queueEvent { renderer.releaseGl() } }
}

private class StereoRenderer(
    private val onNewSurface: (Surface) -> Unit,
    private val requestRender: () -> Unit,
) : GLSurfaceView.Renderer {

    @Volatile var mode = Stereo.TWO_SIDE
    @Volatile var sbs = false
    @Volatile var depth = 0.5f
    @Volatile var swap = false
    @Volatile var videoW = 0
    @Volatile var videoH = 0

    private var program = 0
    private var tex = 0
    private var st: SurfaceTexture? = null
    private var surface: Surface? = null
    private val stMatrix = FloatArray(16)
    private var viewW = 1
    private var viewH = 1
    private var locPos = 0
    private var locTex = 0
    private var locSt = 0
    private var locLayout = 0
    private var locEye = 0
    private var locSwap = 0
    private var locShift = 0
    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = buildProgram(VERTEX, FRAGMENT)
        locPos = GLES20.glGetAttribLocation(program, "aPos")
        locTex = GLES20.glGetUniformLocation(program, "uTex")
        locSt = GLES20.glGetUniformLocation(program, "uST")
        locLayout = GLES20.glGetUniformLocation(program, "uLayout")
        locEye = GLES20.glGetUniformLocation(program, "uEye")
        locSwap = GLES20.glGetUniformLocation(program, "uSwap")
        locShift = GLES20.glGetUniformLocation(program, "uShift")

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        tex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        releaseGl()
        val s = SurfaceTexture(tex)
        s.setOnFrameAvailableListener { requestRender() }
        val sf = Surface(s)
        st = s; surface = sf
        onNewSurface(sf)
    }

    fun releaseGl() {
        runCatching { surface?.release() }
        runCatching { st?.release() }
        surface = null; st = null
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) { viewW = width; viewH = height }

    /** Aspect ratio of ONE eye picture (half-width SBS files are stretched back to the full frame ratio). */
    private fun eyeAspect(): Float {
        val w = videoW; val h = videoH
        if (w <= 0 || h <= 0) return 16f / 9f
        val a = w.toFloat() / h
        return if (sbs && a >= 3f) a / 2f else a
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val s = st ?: return
        try { s.updateTexImage(); s.getTransformMatrix(stMatrix) } catch (_: Throwable) { return }

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glUniform1i(locTex, 0)
        GLES20.glUniformMatrix4fv(locSt, 1, false, stMatrix, 0)
        GLES20.glUniform1i(locLayout, if (sbs) 0 else 1)
        GLES20.glUniform1i(locSwap, if (swap) 1 else 0)
        GLES20.glUniform1f(locShift, 0.03f * depth)   // up to 3 % of the width, flat (2D) sources only
        GLES20.glEnableVertexAttribArray(locPos)
        GLES20.glVertexAttribPointer(locPos, 2, GLES20.GL_FLOAT, false, 8, quad)

        val ea = eyeAspect()
        if (mode == Stereo.ANAGLYPH) drawEye(2, 0, 0, viewW, viewH, ea)
        else {
            drawEye(0, 0, 0, viewW / 2, viewH, ea)
            drawEye(1, viewW / 2, 0, viewW - viewW / 2, viewH, ea)
        }
    }

    /** eye: 0 left, 1 right, 2 red/blue overlay. Letterboxes the picture inside the given region. */
    private fun drawEye(eye: Int, x: Int, y: Int, w: Int, h: Int, aspect: Float) {
        if (w <= 0 || h <= 0) return
        val vw: Int; val vh: Int
        if (w.toFloat() / h > aspect) { vh = h; vw = (h * aspect).toInt() } else { vw = w; vh = (w / aspect).toInt() }
        GLES20.glViewport(x + (w - vw) / 2, y + (h - vh) / 2, vw, vh)
        GLES20.glUniform1i(locEye, eye)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun compile(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        return sh
    }

    private fun buildProgram(v: String, f: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, v))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, f))
        GLES20.glLinkProgram(p)
        return p
    }

    private companion object {
        const val VERTEX = """
            attribute vec2 aPos;
            varying vec2 vT;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vT = aPos * 0.5 + 0.5;
            }
        """
        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vT;
            uniform samplerExternalOES uTex;
            uniform mat4 uST;
            uniform int uLayout;
            uniform int uEye;
            uniform int uSwap;
            uniform float uShift;
            vec3 eyeColor(int eye, vec2 t) {
                int e = eye;
                if (uSwap == 1) { e = 1 - eye; }
                vec2 p;
                if (uLayout == 0) {
                    p = vec2(t.x * 0.5 + (e == 1 ? 0.5 : 0.0), t.y);
                } else {
                    float sh = (e == 1 ? -uShift : uShift);
                    p = vec2(clamp(t.x + sh, 0.0, 1.0), t.y);
                }
                return texture2D(uTex, (uST * vec4(p, 0.0, 1.0)).xy).rgb;
            }
            void main() {
                if (uEye == 2) {
                    vec3 l = eyeColor(0, vT);
                    vec3 r = eyeColor(1, vT);
                    gl_FragColor = vec4(l.r, r.g, r.b, 1.0);
                } else {
                    gl_FragColor = vec4(eyeColor(uEye, vT), 1.0);
                }
            }
        """
    }
}
