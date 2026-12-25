// SPDX-License-Identifier: GPL-3.0-only
package tv.herrin.app

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14.*
import android.opengl.EGLExt
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.util.ArrayDeque
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** One EGL owner per selected clear Profile 5 stream. The display Surface
 * belongs to PlayerView. Only the decoder-facing Surface belongs to us. */
internal class Profile5Surface(
    private val app: Context,
    private val session: String?,
    private val presented: (Surface) -> Unit
) : AutoCloseable {
    private val thread = HandlerThread("Herrin-Profile5").apply { start() }
    private val handler = Handler(thread.looper)
    private var display = EGL_NO_DISPLAY
    private var context = EGL_NO_CONTEXT
    private lateinit var config: android.opengl.EGLConfig
    private var idle = EGL_NO_SURFACE
    private var window = EGL_NO_SURFACE
    private var output: Surface? = null
    private var source: SurfaceTexture? = null
    private var decoded: Surface? = null
    private var table = 0
    private var present = 0
    private var image = 0
    private var lut = 0
    private var fbo = 0
    private val matrix = FloatArray(16)
    private var current: Profile5Rpu.Frame? = null
    private var first = true
    private var frames = 0L
    private var updates = 0L
    private var stage = 1L
    @Volatile var failed = false
        private set
    @Volatile private var closed = false

    private data class DisplayFrame(val timeUs: Long, val releaseNs: Long, val metadata: Profile5Rpu.Frame)
    private val queue = ArrayDeque<DisplayFrame>()

    /** Serialize lifecycle changes with GL draws before Media3 releases a Surface. */
    private fun <T> runGl(block: () -> T): T {
        val task = FutureTask { block() }
        check(handler.post(task))
        return task.get(3, TimeUnit.SECONDS)
    }

    fun open(target: Surface?): Surface = runGl {
        try {
            initGl()
            attach(target)
            checkNotNull(decoded)
        } catch (e: Exception) {
            fail()
            throw e
        }
    }

    fun change(target: Surface?) = runGl { attach(target) }

    fun enqueue(pts: Long, releaseNs: Long, metadata: Profile5Rpu.Frame) {
        synchronized(queue) {
            if (queue.size >= 12) queue.removeFirst()
            queue.addLast(DisplayFrame(pts, releaseNs, metadata))
        }
    }

    fun flush() {
        synchronized(queue) { queue.clear() }
    }

    private fun fail() {
        if (!failed && !closed) RuntimeDiagnostics.record("PLAYBACK", "DV5_DISPLAY_ERROR",
            "STAGE" to stage, "FRAMES" to frames, session = session)
        failed = true
    }

    private fun initGl() {
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
        check(display != EGL_NO_DISPLAY && eglInitialize(display, null, 0, null, 0))
        val options = intArrayOf(EGL_RENDERABLE_TYPE, 0x40, EGL_SURFACE_TYPE, EGL_WINDOW_BIT or EGL_PBUFFER_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE)
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        check(eglChooseConfig(display, options, 0, configs, 0, 1, IntArray(1), 0))
        config = checkNotNull(configs[0])
        context = eglCreateContext(display, config, EGL_NO_CONTEXT, intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE), 0)
        idle = eglCreatePbufferSurface(display, config, intArrayOf(EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE), 0)
        check(context != EGL_NO_CONTEXT && idle != EGL_NO_SURFACE && eglMakeCurrent(display, idle, idle, context))
        stage = 2
        check(glGetString(GL_EXTENSIONS)?.split(' ')?.contains("GL_EXT_YUV_target") == true)
        stage = 3
        table = program(R.raw.profile5_table)
        stage = 4
        present = program(R.raw.profile5_present)
        stage = 5
        image = texture(GL_TEXTURE_EXTERNAL_OES)
        lut = texture(GL_TEXTURE_2D)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 1089, 65, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
        val ids = IntArray(1)
        glGenFramebuffers(1, ids, 0)
        fbo = ids[0]
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, lut, 0)
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        check(glGetError() == GL_NO_ERROR)
        val decoderTexture = SurfaceTexture(image)
        source = decoderTexture
        decoded = Surface(decoderTexture)
        decoderTexture.setOnFrameAvailableListener({ texture ->
            if (!closed && !failed) try { draw(texture) } catch (_: Exception) { fail() }
        }, handler)
    }

    private fun program(fragment: Int): Int {
        val program = glCreateProgram()
        fun add(type: Int, resource: Int) {
            val shader = glCreateShader(type)
            glShaderSource(shader, app.resources.openRawResource(resource).bufferedReader().use { it.readText() })
            glCompileShader(shader)
            val status = IntArray(1)
            glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
            check(status[0] == GL_TRUE)
            glAttachShader(program, shader)
            glDeleteShader(shader)
        }
        add(GL_VERTEX_SHADER, R.raw.profile5_vertex)
        add(GL_FRAGMENT_SHADER, fragment)
        glLinkProgram(program)
        val status = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, status, 0)
        check(status[0] == GL_TRUE)
        return program
    }

    private fun texture(target: Int): Int {
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        glBindTexture(target, id[0])
        glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return id[0]
    }

    private fun attach(target: Surface?) {
        if (target === output) return
        stage = 6
        check(eglMakeCurrent(display, idle, idle, context))
        if (window != EGL_NO_SURFACE) eglDestroySurface(display, window)
        window = EGL_NO_SURFACE
        output = null
        first = true
        if (target == null || !target.isValid) return
        window = eglCreateWindowSurface(display, config, target, intArrayOf(EGL_NONE), 0)
        check(window != EGL_NO_SURFACE && eglMakeCurrent(display, window, window, context))
        output = target
    }

    private fun buildLut(frame: Profile5Rpu.Frame) {
        if (frame.sameTransform(current)) return
        stage = 8
        glUseProgram(table)
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glViewport(0, 0, 1089, 65)
        fun uniform(name: String) = glGetUniformLocation(table, name).also { check(it >= 0) }
        fun mat(name: String, v: FloatArray) {
            val columns = FloatArray(9) { v[(it % 3) * 3 + it / 3] }
            glUniformMatrix3fv(uniform(name), 1, false, columns, 0)
        }
        glUniform4fv(uniform("segments[0]"), 168, frame.pieces, 0)
        mat("nonlinear", frame.color.nonlinear)
        mat("linear", frame.color.linear)
        glUniform3fv(uniform("offset"), 1, frame.color.offsets, 0)
        glUniform1f(uniform("peak"), frame.color.peak)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        check(glGetError() == GL_NO_ERROR)
        updates++
        current = frame
    }

    private fun draw(texture: SurfaceTexture) {
        stage = 7
        glActiveTexture(GL_TEXTURE0)
        texture.updateTexImage()
        val target = output ?: return
        if (!target.isValid) return
        val frame = synchronized(queue) {
            if (queue.isEmpty()) return
            val timestamp = texture.timestamp
            val match = queue.firstOrNull { it.releaseNs == timestamp || it.timeUs * 1000 == timestamp }
            if (match != null) while (queue.first !== match) queue.removeFirst()
            queue.removeFirst()
        }
        buildLut(frame.metadata)
        stage = 9
        glUseProgram(present)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, image)
        glUniform1i(glGetUniformLocation(present, "sourceFrame"), 0)
        glActiveTexture(GL_TEXTURE1)
        glBindTexture(GL_TEXTURE_2D, lut)
        glUniform1i(glGetUniformLocation(present, "colors"), 1)
        texture.getTransformMatrix(matrix)
        glUniformMatrix4fv(glGetUniformLocation(present, "transform"), 1, false, matrix, 0)
        val dims = IntArray(2)
        check(eglQuerySurface(display, window, EGL_WIDTH, dims, 0))
        check(eglQuerySurface(display, window, EGL_HEIGHT, dims, 1))
        glViewport(0, 0, dims[0], dims[1])
        glDrawArrays(GL_TRIANGLES, 0, 3)
        check(glGetError() == GL_NO_ERROR)
        stage = 10
        if (frame.releaseNs > 0) EGLExt.eglPresentationTimeANDROID(display, window, frame.releaseNs)
        check(eglSwapBuffers(display, window))
        frames++
        if (first) {
            first = false
            presented(target)
        }
        if (frames == 1L || frames % 240L == 0L) RuntimeDiagnostics.record("PLAYBACK", "DV5_SDR_PRESENTED",
            "FRAMES" to frames, "TABLES" to updates, "WIDTH" to dims[0].toLong(), "HEIGHT" to dims[1].toLong(),
            session = session)
    }

    override fun close() {
        if (closed) return
        closed = true
        flush()
        handler.post {
            try {
                source?.setOnFrameAvailableListener(null)
                decoded?.release()
                source?.release()
                if (display != EGL_NO_DISPLAY) {
                    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
                    if (window != EGL_NO_SURFACE) eglDestroySurface(display, window)
                    if (idle != EGL_NO_SURFACE) eglDestroySurface(display, idle)
                    if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context)
                    eglReleaseThread()
                    eglTerminate(display)
                }
            } finally { thread.quitSafely() }
        }
    }
}
