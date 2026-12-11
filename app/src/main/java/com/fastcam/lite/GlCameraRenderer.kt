package com.fastcam.lite

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class AspectMode(val label: String, val ratioPortrait: Float) {
    RATIO_3_4("3:4", 3f / 4f),
    RATIO_1_1("1:1", 1f);

    fun next(): AspectMode = if (this == RATIO_3_4) RATIO_1_1 else RATIO_3_4
}

/**
 * Pipeline OpenGL ES 3.0 thuần siêu nhẹ:
 * - Nhận frame Camera2 qua SurfaceTexture (GL_TEXTURE_EXTERNAL_OES).
 * - Áp dụng 3D LUT (.cube) bằng phần cứng GPU (GL_TEXTURE_3D + GL_LINEAR).
 * - Tự động center-crop theo tỷ lệ 3:4 hoặc 1:1 không làm méo hình.
 * - Xuất đồng thời ra SurfaceView (xem trước) và MediaRecorder Surface (quay phim có LUT).
 */
class GlCameraRenderer(
    private val onCameraSurfaceReady: (Surface) -> Unit
) {
    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec2 aPosition;
            layout(location = 1) in vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            uniform vec2 uCropScale;
            out vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vec2 cropped = (aTexCoord - 0.5) * uCropScale + 0.5;
                vTexCoord = (uTexMatrix * vec4(cropped, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES uCameraTex;
            uniform mediump sampler3D uLutTex;
            uniform int uHasLut;
            uniform float uLutSize;
            in vec2 vTexCoord;
            out vec4 fragColor;
            void main() {
                vec4 color = texture(uCameraTex, vTexCoord);
                if (uHasLut == 1) {
                    float scale = (uLutSize - 1.0) / uLutSize;
                    float offset = 0.5 / uLutSize;
                    vec3 coord = clamp(color.rgb, 0.0, 1.0) * scale + offset;
                    color.rgb = texture(uLutTex, coord).rgb;
                }
                fragColor = vec4(color.rgb, 1.0);
            }
        """

        // Fullscreen quad (x, y, u, v)
        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
    }

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var dummySurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var uTexMatrixLoc = -1
    private var uCropScaleLoc = -1
    private var uCameraTexLoc = -1
    private var uLutTexLoc = -1
    private var uHasLutLoc = -1
    private var uLutSizeLoc = -1

    private var cameraTexId = 0
    private var lutTexId = 0
    private var hasLut = false
    private var lutSize = 0f

    private var surfaceTexture: SurfaceTexture? = null
    private var cameraInputSurface: Surface? = null
    private val texMatrix = FloatArray(16)
    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_VERTICES)
            position(0)
        }

    private var previewWidth = 1080
    private var previewHeight = 1440
    private var sourceBufferPortraitRatio = 3f / 4f
    private var targetAspectMode = AspectMode.RATIO_3_4
    private var encoderWidth = 1080
    private var encoderHeight = 1440

    fun start() {
        if (glThread != null) return
        glThread = HandlerThread("FastCamGL", Process.THREAD_PRIORITY_DISPLAY).also {
            it.start()
            glHandler = Handler(it.looper)
        }
        glHandler?.post { initGl() }
    }

    fun setPreviewSurface(surface: Surface?, width: Int, height: Int) {
        glHandler?.post {
            releasePreviewEglSurface()
            previewWidth = width
            previewHeight = height
            if (surface != null && surface.isValid && eglDisplay != EGL14.EGL_NO_DISPLAY && eglConfig != null) {
                val attrs = intArrayOf(EGL14.EGL_NONE)
                previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0)
            }
        }
    }

    fun setCameraBufferSize(width: Int, height: Int) {
        glHandler?.post {
            surfaceTexture?.setDefaultBufferSize(width, height)
            val w = minOf(width, height)
            val h = maxOf(width, height)
            if (w > 0 && h > 0) {
                sourceBufferPortraitRatio = w.toFloat() / h.toFloat()
            }
        }
    }

    fun setAspectMode(mode: AspectMode) {
        glHandler?.post {
            targetAspectMode = mode
        }
    }

    fun setLut(lut: LutData?) {
        glHandler?.post {
            uploadLutTexture(lut)
        }
    }

    fun startVideoRecordingSurface(surface: Surface, width: Int, height: Int) {
        val latch = CountDownLatch(1)
        glHandler?.post {
            try {
                releaseEncoderEglSurface()
                encoderWidth = width
                encoderHeight = height
                if (surface.isValid && eglDisplay != EGL14.EGL_NO_DISPLAY && eglConfig != null) {
                    val attrs = intArrayOf(EGL14.EGL_NONE)
                    encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0)
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(1, TimeUnit.SECONDS)
    }

    fun stopVideoRecordingSurface() {
        val latch = CountDownLatch(1)
        glHandler?.post {
            try {
                releaseEncoderEglSurface()
            } finally {
                latch.countDown()
            }
        }
        latch.await(1, TimeUnit.SECONDS)
    }

    fun release() {
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        handler.post {
            try {
                releaseGl()
            } finally {
                latch.countDown()
            }
        }
        latch.await(1, TimeUnit.SECONDS)
        glThread?.quitSafely()
        glThread = null
        glHandler = null
    }

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0] ?: return

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)

        val pbufferAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        dummySurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        uTexMatrixLoc = GLES30.glGetUniformLocation(program, "uTexMatrix")
        uCropScaleLoc = GLES30.glGetUniformLocation(program, "uCropScale")
        uCameraTexLoc = GLES30.glGetUniformLocation(program, "uCameraTex")
        uLutTexLoc = GLES30.glGetUniformLocation(program, "uLutTex")
        uHasLutLoc = GLES30.glGetUniformLocation(program, "uHasLut")
        uLutSizeLoc = GLES30.glGetUniformLocation(program, "uLutSize")

        val texIds = IntArray(2)
        GLES30.glGenTextures(2, texIds, 0)
        cameraTexId = texIds[0]
        lutTexId = texIds[1]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(cameraTexId).apply {
            setDefaultBufferSize(1920, 1440)
            setOnFrameAvailableListener({ onFrameAvailable() }, glHandler)
        }
        surfaceTexture = st
        cameraInputSurface = Surface(st)
        onCameraSurfaceReady(cameraInputSurface!!)
    }

    private fun uploadLutTexture(lut: LutData?) {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return
        EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
        if (lut == null) {
            hasLut = false
            lutSize = 0f
            return
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        lut.rgbaBuffer.position(0)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGBA8,
            lut.size,
            lut.size,
            lut.size,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            lut.rgbaBuffer
        )
        hasLut = true
        lutSize = lut.size.toFloat()
    }

    private fun onFrameAvailable() {
        val st = surfaceTexture ?: return
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return

        val makeCurrentTarget = if (previewEglSurface != EGL14.EGL_NO_SURFACE) previewEglSurface else dummySurface
        EGL14.eglMakeCurrent(eglDisplay, makeCurrentTarget, makeCurrentTarget, eglContext)
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)

        // 1. Vẽ ra màn hình xem trước (SurfaceView)
        if (previewEglSurface != EGL14.EGL_NO_SURFACE && previewWidth > 0 && previewHeight > 0) {
            drawQuad(previewWidth, previewHeight, targetAspectMode.ratioPortrait)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
        }

        // 2. Nếu đang quay phim -> vẽ tiếp ra MediaRecorder Surface (có LUT & đúng tỷ lệ!)
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && encoderWidth > 0 && encoderHeight > 0) {
            EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
            val encoderAspect = encoderWidth.toFloat() / encoderHeight.toFloat()
            drawQuad(encoderWidth, encoderHeight, encoderAspect)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, st.timestamp)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
        }
    }

    private fun drawQuad(viewportW: Int, viewportH: Int, targetRatio: Float) {
        GLES30.glViewport(0, 0, viewportW, viewportH)
        GLES30.glUseProgram(program)

        val scaleX: Float
        val scaleY: Float
        if (targetRatio > sourceBufferPortraitRatio) {
            scaleX = 1f
            scaleY = sourceBufferPortraitRatio / targetRatio
        } else {
            scaleX = targetRatio / sourceBufferPortraitRatio
            scaleY = 1f
        }

        GLES30.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES30.glUniform2f(uCropScaleLoc, scaleX, scaleY)
        GLES30.glUniform1i(uHasLutLoc, if (hasLut) 1 else 0)
        GLES30.glUniform1f(uLutSizeLoc, lutSize)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glUniform1i(uCameraTexLoc, 0)

        if (hasLut) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
            GLES30.glUniform1i(uLutTexLoc, 1)
        }

        val stride = 4 * 4
        vertexBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, stride, vertexBuffer)

        vertexBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, stride, vertexBuffer)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        return shader
    }

    private fun releasePreviewEglSurface() {
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun releaseEncoderEglSurface() {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun releaseGl() {
        releaseEncoderEglSurface()
        releasePreviewEglSurface()
        cameraInputSurface?.release()
        cameraInputSurface = null
        surfaceTexture?.release()
        surfaceTexture = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (dummySurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, dummySurface)
                dummySurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }
}
