package com.example.doubleexposure

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.AttributeSet
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class FrameInfo(val w: Int, val h: Int, val texW: Int, val rot: Int, val mirror: Boolean)

/** Geometry shared by the GPU preview and the tap-to-pick code. */
object Geo {
    /** Cover-crop scale of the upright live frame so it fills a display of aspect da. */
    fun crop(la: Float, da: Float): FloatArray =
        if (da > la) floatArrayOf(1f, la / da) else floatArrayOf(da / la, 1f)

    /**
     * Maps display uv (0,0 = top-left, y down) to camera-buffer uv.
     * Returns [ax0, ax1, ax2, ay0, ay1, ay2]: bx = ax0*u + ax1*v + ax2, by = ay0*u + ay1*v + ay2.
     * rot = clockwise degrees needed to make the buffer upright (ImageInfo.rotationDegrees).
     */
    fun affine(rot: Int, mirror: Boolean, sx: Float, sy: Float): FloatArray {
        var ulA = sx
        var ulC = 0.5f - 0.5f * sx
        if (mirror) {
            ulA = -sx
            ulC = 1f - ulC
        }
        val vlB = sy
        val vlC = 0.5f - 0.5f * sy
        return when (((rot % 360) + 360) % 360) {
            90 -> floatArrayOf(0f, vlB, vlC, -ulA, 0f, 1f - ulC)
            180 -> floatArrayOf(-ulA, 0f, 1f - ulC, 0f, -vlB, 1f - vlC)
            270 -> floatArrayOf(0f, -vlB, 1f - vlC, ulA, 0f, ulC)
            else -> floatArrayOf(ulA, 0f, ulC, 0f, vlB, vlC)
        }
    }
}

private const val VS = """
attribute vec2 aPos;
varying vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = vec2((aPos.x + 1.0) * 0.5, (1.0 - aPos.y) * 0.5);
}
"""

private const val FS = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
varying vec2 vUv;
uniform sampler2D uLive;
uniform sampler2D uStill;
uniform vec3 uAx;
uniform vec3 uAy;
uniform vec2 uTexScale;
uniform float uHasStill;
uniform float uMode;
uniform float uLiveIsBase;
uniform vec3 uKey;
uniform float uTol;
uniform float uSoft;
uniform float uOpacity;
uniform float uFillMatching;
uniform float uBlend;
uniform vec3 uPickRgb;
uniform float uPickH;
uniform float uNeutral;
uniform float uHueTol;
uniform float uEdge;
uniform float uSatMin;
uniform float uVMin;
uniform float uDTol;
uniform float uDEdge;
uniform vec4 uLookA;
uniform vec4 uLookB;

vec3 rgb2hsv(vec3 c) {
    float mx = max(c.r, max(c.g, c.b));
    float mn = min(c.r, min(c.g, c.b));
    float d = mx - mn;
    float h = 0.0;
    if (d > 0.0001) {
        if (mx == c.r) h = mod((c.g - c.b) / d, 6.0);
        else if (mx == c.g) h = (c.b - c.r) / d + 2.0;
        else h = (c.r - c.g) / d + 4.0;
        h *= 60.0;
    }
    float s = mx > 0.0 ? d / mx : 0.0;
    return vec3(h, s, mx);
}

vec3 grade(vec3 c, vec2 uv) {
    c += uLookA.x * 0.2;
    c = (c - 0.5) * (1.0 + uLookA.y) + 0.5;
    float y = dot(c, vec3(0.299, 0.587, 0.114));
    c = vec3(y) + (c - vec3(y)) * (1.0 + uLookA.z);
    c.r += uLookA.w * 0.08;
    c.b -= uLookA.w * 0.08;
    float t = clamp(dot(c, vec3(0.299, 0.587, 0.114)), 0.0, 1.0);
    c += uLookB.z * ((1.0 - t) * (1.0 - t) * vec3(-0.04, 0.02, 0.05) + t * t * vec3(0.05, 0.01, -0.04));
    float f = uLookB.x * 0.15;
    c = c * (1.0 - f) + f;
    float d = distance(uv, vec2(0.5)) * 1.41421356;
    c *= 1.0 - uLookB.y * 0.6 * d * d;
    return clamp(c, 0.0, 1.0);
}

void main() {
    vec2 lt = vec2(dot(uAx, vec3(vUv, 1.0)), dot(uAy, vec3(vUv, 1.0))) * uTexScale;
    vec3 live = texture2D(uLive, lt).rgb;
    vec3 still = uHasStill > 0.5 ? texture2D(uStill, vUv).rgb : vec3(0.0);
    vec3 outc;

    if (uMode < 0.5) {
        if (uHasStill < 0.5) {
            outc = live;
        } else {
            vec3 base = uLiveIsBase > 0.5 ? live : still;
            vec3 fill = uLiveIsBase > 0.5 ? still : live;
            float d = length(base - uKey) * 0.57735;
            float far = smoothstep(uTol, uTol + max(uSoft, 0.001), d);
            float m = (uFillMatching > 0.5 ? 1.0 - far : far) * uOpacity;
            vec3 bl = fill;
            if (uBlend > 1.5) bl = base * fill;
            else if (uBlend > 0.5) bl = 1.0 - (1.0 - base) * (1.0 - fill);
            outc = mix(base, bl, m);
        }
    } else {
        vec3 rest = uHasStill > 0.5 ? still : vec3(dot(live, vec3(0.299, 0.587, 0.114)));
        float m;
        if (uNeutral > 0.5) {
            float d = length(live - uPickRgb) * 0.57735;
            m = 1.0 - smoothstep(uDTol, uDTol + uDEdge, d);
        } else {
            vec3 hsv = rgb2hsv(live);
            float dh = abs(hsv.x - uPickH);
            if (dh > 180.0) dh = 360.0 - dh;
            float hs = 1.0 - clamp((dh - uHueTol) / uEdge, 0.0, 1.0);
            float ss = clamp((hsv.y - uSatMin) / 0.1 + 1.0, 0.0, 1.0);
            float vs = clamp((hsv.z - uVMin) / 0.05 + 1.0, 0.0, 1.0);
            m = hs * ss * vs;
        }
        outc = mix(rest, live, m);
    }
    if (uLookB.w > 0.5) outc = grade(outc, vUv);
    gl_FragColor = vec4(outc, 1.0);
}
"""

/**
 * Live preview rendered on the GPU. The camera frame is uploaded as a texture and the
 * double-exposure / color-pick masking happens in a fragment shader, so the CPU does no per-pixel work.
 */
class LiveGlView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs) {

    @Volatile var params = Params()

    @Volatile private var frame: FrameInfo? = null
    @Volatile private var stillW = 0
    @Volatile private var stillH = 0
    private var stillBmp: Bitmap? = null
    private var stillDirty = false
    private var stillOn = false
    private val stillLock = Any()

    private val gl = GlRenderer()

    init {
        setEGLContextClientVersion(2)
        setRenderer(gl)
        renderMode = RENDERMODE_WHEN_DIRTY
        preserveEGLContextOnPause = true
    }

    /** Hand over a camera frame (RGBA). Blocks briefly until it is uploaded, so the buffer can be released. */
    fun submitFrame(buf: ByteBuffer, w: Int, h: Int, rowStride: Int, rot: Int, mirror: Boolean) {
        val latch = CountDownLatch(1)
        val cancelled = booleanArrayOf(false)
        queueEvent {
            try {
                synchronized(cancelled) {
                    if (!cancelled[0]) gl.upload(buf, w, h, rowStride, rot, mirror)
                }
            } finally {
                latch.countDown()
            }
        }
        requestRender()
        if (!latch.await(150, TimeUnit.MILLISECONDS)) {
            synchronized(cancelled) { cancelled[0] = true }
        }
    }

    fun setStill(bmp: Bitmap?) {
        synchronized(stillLock) {
            stillBmp = bmp
            stillW = bmp?.width ?: 0
            stillH = bmp?.height ?: 0
            stillDirty = bmp != null
            stillOn = false
        }
        requestRender()
    }

    fun displayAspect(): Float {
        if (stillW > 0 && stillH > 0) return stillW.toFloat() / stillH
        val f = frame ?: return 0.75f
        return if (f.rot % 180 == 0) f.w.toFloat() / f.h else f.h.toFloat() / f.w
    }

    /** Where the image is drawn inside this view (letterboxed). */
    fun imageRect(): RectF {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return RectF()
        val a = displayAspect()
        val ww: Float
        val hh: Float
        if (vw / vh > a) {
            hh = vh; ww = vh * a
        } else {
            ww = vw; hh = vw / a
        }
        val l = (vw - ww) / 2f
        val t = (vh - hh) / 2f
        return RectF(l, t, l + ww, t + hh)
    }

    private inner class GlRenderer : GLSurfaceView.Renderer {
        var ready = false
        var prog = 0
        var texLive = 0
        var texStill = 0
        var liveTexW = 0
        var liveTexH = 0
        var surfW = 1
        var surfH = 1
        val locs = HashMap<String, Int>()
        val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }

        override fun onSurfaceCreated(unused: GL10?, config: EGLConfig?) {
            prog = buildProgram()
            locs.clear()
            val t = IntArray(2)
            GLES20.glGenTextures(2, t, 0)
            texLive = t[0]
            texStill = t[1]
            for (id in t) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            }
            liveTexW = 0
            liveTexH = 0
            synchronized(stillLock) {
                stillDirty = stillBmp != null
                stillOn = false
            }
            ready = true
        }

        override fun onSurfaceChanged(unused: GL10?, width: Int, height: Int) {
            surfW = max1(width)
            surfH = max1(height)
        }

        private fun max1(v: Int) = if (v < 1) 1 else v

        fun upload(buf: ByteBuffer, w: Int, h: Int, rowStride: Int, rot: Int, mirror: Boolean) {
            if (!ready) return
            val texW = rowStride / 4
            if (texW < w || buf.capacity() < texW * h * 4) return
            buf.rewind()
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texLive)
            if (texW != liveTexW || h != liveTexH) {
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, texW, h, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf
                )
                liveTexW = texW
                liveTexH = h
            } else {
                GLES20.glTexSubImage2D(
                    GLES20.GL_TEXTURE_2D, 0, 0, 0, texW, h,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf
                )
            }
            frame = FrameInfo(w, h, texW, rot, mirror)
        }

        private fun u(name: String): Int = locs.getOrPut(name) { GLES20.glGetUniformLocation(prog, name) }

        override fun onDrawFrame(unused: GL10?) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            val f = frame ?: return
            if (!ready || liveTexW == 0) return

            var hasStill = false
            synchronized(stillLock) {
                val b = stillBmp
                if (stillDirty && b != null && !b.isRecycled) {
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texStill)
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
                    stillOn = true
                    stillDirty = false
                }
                hasStill = stillOn
            }

            val pr = params
            val da = displayAspect()
            val la = if (f.rot % 180 == 0) f.w.toFloat() / f.h else f.h.toFloat() / f.w
            val c = Geo.crop(la, da)
            val a = Geo.affine(f.rot, f.mirror, c[0], c[1])

            // letterboxed viewport with the display aspect
            val vw = surfW.toFloat()
            val vh = surfH.toFloat()
            val ww: Float
            val hh: Float
            if (vw / vh > da) {
                hh = vh; ww = vh * da
            } else {
                ww = vw; hh = vw / da
            }
            GLES20.glViewport(((vw - ww) / 2f).toInt(), ((vh - hh) / 2f).toInt(), ww.toInt(), hh.toInt())

            GLES20.glUseProgram(prog)
            val aPos = GLES20.glGetAttribLocation(prog, "aPos")
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texLive)
            GLES20.glUniform1i(u("uLive"), 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texStill)
            GLES20.glUniform1i(u("uStill"), 1)

            GLES20.glUniform3f(u("uAx"), a[0], a[1], a[2])
            GLES20.glUniform3f(u("uAy"), a[3], a[4], a[5])
            GLES20.glUniform2f(u("uTexScale"), f.w.toFloat() / f.texW, 1f)
            GLES20.glUniform1f(u("uHasStill"), if (hasStill) 1f else 0f)
            GLES20.glUniform1f(u("uMode"), if (pr.mode == Mode.COLOR) 1f else 0f)
            GLES20.glUniform1f(u("uLiveIsBase"), if (pr.liveIsBase) 1f else 0f)

            GLES20.glUniform3f(u("uKey"), Color.red(pr.key) / 255f, Color.green(pr.key) / 255f, Color.blue(pr.key) / 255f)
            GLES20.glUniform1f(u("uTol"), pr.tol)
            GLES20.glUniform1f(u("uSoft"), pr.soft)
            GLES20.glUniform1f(u("uOpacity"), pr.opacity)
            GLES20.glUniform1f(u("uFillMatching"), if (pr.fillMatching) 1f else 0f)
            GLES20.glUniform1f(u("uBlend"), pr.blend.toFloat())

            val ck = ColorKey(pr)
            GLES20.glUniform3f(u("uPickRgb"), ck.kr / 255f, ck.kg / 255f, ck.kb / 255f)
            GLES20.glUniform1f(u("uPickH"), ck.ph)
            GLES20.glUniform1f(u("uNeutral"), if (ck.neutral) 1f else 0f)
            GLES20.glUniform1f(u("uHueTol"), ck.hueTol)
            GLES20.glUniform1f(u("uEdge"), ck.edge)
            GLES20.glUniform1f(u("uSatMin"), ck.satMin)
            GLES20.glUniform1f(u("uVMin"), ck.vMin)
            GLES20.glUniform1f(u("uDTol"), ck.dTol)
            GLES20.glUniform1f(u("uDEdge"), ck.dEdge)

            val lk = pr.look.scaled(pr.lookStrength)
            GLES20.glUniform4f(u("uLookA"), lk.bri, lk.con, lk.sat, lk.warm)
            GLES20.glUniform4f(u("uLookB"), lk.fade, lk.vig, lk.split, if (lk.neutral) 0f else 1f)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) Log.e("LiveGlView", "Shader error: " + GLES20.glGetShaderInfoLog(s))
            return s
        }

        private fun buildProgram(): Int {
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, VS))
            GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, FS))
            GLES20.glLinkProgram(p)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) Log.e("LiveGlView", "Link error: " + GLES20.glGetProgramInfoLog(p))
            return p
        }
    }
}
