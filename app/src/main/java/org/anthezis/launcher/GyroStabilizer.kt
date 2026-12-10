package org.anthezis.launcher

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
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
 * Gyroscope video stabilisation. The camera writes into a texture owned by this class; for every frame the gyroscope says how the
 * phone really moved and how it would have moved with a smooth hand, and the frame is drawn shifted / turned by the difference into
 * the recorder (and into the viewfinder, so what you see is what is recorded). The picture is enlarged by ~15 % to hide the edges.
 *
 * [kx] / [ky] are the field of view: how far the picture moves (in half-picture units) per radian of phone turn, sideways / up-down.
 * [timestampsMatch] tells whether camera frame times and gyroscope times share a clock (otherwise the newest gyroscope value is used).
 */
class GyroStabilizer(
    private val ctx: Context,
    private val front: Boolean,
    private val sensorOrientation: Int,
    private val camW: Int, private val camH: Int,
    private val kx: Float, private val ky: Float,
    private val timestampsMatch: Boolean,
    private val previewSurface: Surface, private val pw: Int, private val ph: Int,
    private val recorderSurface: Surface, private val rw: Int, private val rh: Int,
) {
    private val thread = HandlerThread("aos-stab").also { it.start() }
    private val h = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglCtx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var prevSurf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recSurf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texId = 0
    private var prog = 0
    private var camSt: SurfaceTexture? = null
    private var camSurface: Surface? = null
    @Volatile private var released = false

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
    }
    private val texM = FloatArray(16); private val extraM = FloatArray(16); private val finalM = FloatArray(16)
    private var matrixChecked = false

    // gyroscope: running sum of the turn rates (radians about the phone's x, y, z), kept in a ring so a frame can ask for its own moment
    private val ringT = LongArray(RING); private val ringA = Array(3) { FloatArray(RING) }
    private var ringN = 0
    private var gyroLast = 0L
    private val ang = FloatArray(3)
    private val smooth = FloatArray(3)
    private var smoothInit = false
    private var lastTs = 0L
    private var sx = 0f; private var sy = 0f; private var sr = 0f

    private val gyro = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            if (gyroLast != 0L) {
                val dt = (e.timestamp - gyroLast) * 1e-9f
                if (dt in 0f..0.2f) { ang[0] += e.values[0] * dt; ang[1] += e.values[1] * dt; ang[2] += e.values[2] * dt }
            }
            gyroLast = e.timestamp
            val i = ringN % RING
            ringT[i] = e.timestamp; ringA[0][i] = ang[0]; ringA[1][i] = ang[1]; ringA[2][i] = ang[2]
            ringN++
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    /** Sets everything up on the stabiliser's own thread; [onReady] gets the surface the camera must write to, [onFail] says why not. */
    fun start(onReady: (Surface) -> Unit, onFail: (String) -> Unit) {
        h.post {
            try {
                initEgl(); initGl()
                val st = SurfaceTexture(texId).also { camSt = it }
                st.setDefaultBufferSize(camW, camH)
                st.setOnFrameAvailableListener({ onFrame() }, h)
                val s = Surface(st); camSurface = s
                val sm = ctx.getSystemService(SensorManager::class.java)
                val g = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: throw RuntimeException("no gyroscope")
                sm.registerListener(gyro, g, SensorManager.SENSOR_DELAY_FASTEST, h)
                onReady(s)
            } catch (e: Throwable) { onFail(e.message ?: e.javaClass.simpleName) }
        }
    }

    /** Stops everything and waits (briefly) until the surfaces are given back, so the camera can use the viewfinder again. */
    fun stop() {
        if (released) return
        released = true
        val done = CountDownLatch(1)
        h.post {
            try { ctx.getSystemService(SensorManager::class.java).unregisterListener(gyro) } catch (_: Throwable) {}
            try { camSt?.setOnFrameAvailableListener(null) } catch (_: Throwable) {}
            try { camSurface?.release() } catch (_: Throwable) {}
            try { camSt?.release() } catch (_: Throwable) {}
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (prevSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, prevSurf)
                    if (recSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, recSurf)
                    if (eglCtx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglCtx)
                    EGL14.eglReleaseThread()
                    EGL14.eglTerminate(display)
                }
            } catch (_: Throwable) {}
            done.countDown()
        }
        try { done.await(1500, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        thread.quitSafely()
    }

    // ---- EGL / GL ---------------------------------------------------------------------------------------------------------------

    private fun initEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        if (!EGL14.eglInitialize(display, v, 0, v, 1)) throw RuntimeException("EGL init failed")
        val attrs = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attrs, 0, cfgs, 0, 1, n, 0) || n[0] <= 0) throw RuntimeException("no EGL config")
        val cfg = cfgs[0]
        eglCtx = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val none = intArrayOf(EGL14.EGL_NONE)
        prevSurf = EGL14.eglCreateWindowSurface(display, cfg, previewSurface, none, 0)
        recSurf = EGL14.eglCreateWindowSurface(display, cfg, recorderSurface, none, 0)
        if (prevSurf == EGL14.EGL_NO_SURFACE || recSurf == EGL14.EGL_NO_SURFACE) throw RuntimeException("EGL surfaces failed")
        if (!EGL14.eglMakeCurrent(display, prevSurf, prevSurf, eglCtx)) throw RuntimeException("EGL make current failed")
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
        val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s))
        return s
    }

    private fun initGl() {
        val vs = """
            uniform mat4 uTex; uniform vec2 uShift; uniform vec2 uScale; uniform float uRot; uniform float uZoom; uniform float uAspect;
            attribute vec2 aPos; varying vec2 vTc;
            void main() {
                vec2 p = aPos * uScale;
                vec2 q = vec2(p.x * uAspect, p.y);
                float c = cos(uRot); float s = sin(uRot);
                q = vec2(c * q.x - s * q.y, s * q.x + c * q.y);
                p = vec2(q.x / uAspect, q.y) * uZoom + uShift * uScale;
                gl_Position = vec4(p, 0.0, 1.0);
                vTc = (uTex * vec4(aPos * 0.5 + 0.5, 0.0, 1.0)).xy;
            }""".trimIndent()
        val fs = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uSampler; varying vec2 vTc;
            void main() { gl_FragColor = texture2D(uSampler, vTc); }""".trimIndent()
        prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, shader(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(prog, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(prog)
        val ok = IntArray(1); GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("link: " + GLES20.glGetProgramInfoLog(prog))
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); texId = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    /** Texture-coordinate turn for cameras whose frames come in sensor orientation (the transform matrix does not turn them upright). */
    private fun extraRotation() {
        Matrix.setIdentityM(extraM, 0)
        fun set(c0x: Float, c0y: Float, c1x: Float, c1y: Float, tx: Float, ty: Float) {
            extraM[0] = c0x; extraM[1] = c0y; extraM[4] = c1x; extraM[5] = c1y; extraM[12] = tx; extraM[13] = ty
        }
        when (sensorOrientation) {
            90 -> set(0f, 1f, -1f, 0f, 1f, 0f)     // t = (1 - y, x)
            270 -> set(0f, -1f, 1f, 0f, 0f, 1f)    // t = (y, 1 - x)
            180 -> set(-1f, 0f, 0f, -1f, 1f, 1f)   // t = (1 - x, 1 - y)
        }
    }

    private fun draw(w: Int, hh: Int, outA: Float) {
        val imgA = camH.toFloat() / camW
        val scx = if (imgA > outA) imgA / outA else 1f
        val scy = if (imgA > outA) 1f else outA / imgA
        GLES20.glViewport(0, 0, w, hh)
        GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uSampler"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTex"), 1, false, finalM, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uShift"), sx, sy)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uScale"), scx, scy)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uRot"), sr)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uZoom"), ZOOM)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uAspect"), outA)
        val loc = GLES20.glGetAttribLocation(prog, "aPos")
        GLES20.glEnableVertexAttribArray(loc)
        GLES20.glVertexAttribPointer(loc, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(loc)
    }

    private fun onFrame() {
        if (released) return
        val st = camSt ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(texM)
            if (!matrixChecked) {
                matrixChecked = true
                // If the system matrix already turns the frame upright (its axes are swapped), do not turn it a second time.
                val turned = Math.abs(texM[1]) > 0.5f || Math.abs(texM[4]) > 0.5f
                if (turned) Matrix.setIdentityM(extraM, 0) else extraRotation()
            }
            Matrix.multiplyMM(finalM, 0, texM, 0, extraM, 0)
            val ts = st.timestamp
            stabilize(ts)
            EGL14.eglMakeCurrent(display, recSurf, recSurf, eglCtx)
            draw(rw, rh, rw.toFloat() / rh)
            EGLExt.eglPresentationTimeANDROID(display, recSurf, ts)
            EGL14.eglSwapBuffers(display, recSurf)
            EGL14.eglMakeCurrent(display, prevSurf, prevSurf, eglCtx)
            draw(pw, ph, pw.toFloat() / ph)
            EGL14.eglSwapBuffers(display, prevSurf)
        } catch (_: Throwable) { }
    }

    // ---- stabilisation maths ----------------------------------------------------------------------------------------------------

    private fun anglesAt(ts: Long, out: FloatArray): Boolean {
        val n = ringN
        if (n == 0) return false
        val count = minOf(n, RING)
        var newest = (n - 1) % RING
        if (!timestampsMatch || ts >= ringT[newest]) { for (k in 0..2) out[k] = ringA[k][newest]; return true }
        // walk back to the last sample that is not newer than the frame, then blend with the one after it
        var i = newest; var steps = 0
        while (steps < count - 1 && ringT[i] > ts) { i = (i - 1 + RING) % RING; steps++ }
        val j = (i + 1) % RING
        val span = (ringT[j] - ringT[i]).toFloat()
        val f = if (span > 0f && ringT[i] <= ts) ((ts - ringT[i]) / span).coerceIn(0f, 1f) else 0f
        for (k in 0..2) out[k] = ringA[k][i] + (ringA[k][j] - ringA[k][i]) * f
        return true
    }

    private val raw = FloatArray(3)

    /** Works out how far to move / turn this frame: the phone's real orientation minus its smoothed one, as picture shift and roll. */
    private fun stabilize(ts: Long) {
        if (!anglesAt(ts, raw)) { sx = 0f; sy = 0f; sr = 0f; return }
        if (!smoothInit) { for (k in 0..2) smooth[k] = raw[k]; smoothInit = true; lastTs = ts }
        val dt = ((ts - lastTs) * 1e-9f).coerceIn(0.001f, 0.1f); lastTs = ts
        val a = dt / (TAU + dt)
        for (k in 0..2) smooth[k] += (raw[k] - smooth[k]) * a
        // the margin hides at most ~0.12 of the picture, so the correction is limited and the smooth path is pulled along when it is
        val limX = 0.12f / ky; val limY = 0.12f / kx; val limZ = 0.045f
        val ex = (raw[0] - smooth[0]).coerceIn(-limX, limX)
        val ey = (raw[1] - smooth[1]).coerceIn(-limY, limY)
        val ez = (raw[2] - smooth[2]).coerceIn(-limZ, limZ)
        smooth[0] = raw[0] - ex; smooth[1] = raw[1] - ey; smooth[2] = raw[2] - ez
        sx = -kx * ey
        sy = if (front) -ky * ex else ky * ex
        sr = if (front) -ez else ez
    }

    companion object {
        private const val RING = 600
        private const val TAU = 0.45f      // seconds: shake faster than this is removed, slower movement (a deliberate pan) is followed
        private const val ZOOM = 1.15f     // enlargement that hides the moving edges
    }
}
