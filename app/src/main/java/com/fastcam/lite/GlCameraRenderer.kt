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
 * Pipeline OpenGL ES 3.0 thuần tối ưu hiệu năng và chống màn hình đen trên Xiaomi (Adreno/Mali):
 * - Dùng 2 shader riêng: programPlain (không LUT - cực nhẹ) và programLut (3D LUT phần cứng).
 * - Khởi tạo sẵn identity 3D texture 2x2x2 để tránh lỗi incomplete sampler3D trên Adreno.
 * - Lưu pending preview surface để không bao giờ bị mất Surface khi initGl() chạy song song.
 * - Giảm tối đa số lần gọi eglMakeCurrent mỗi frame để giữ 60fps mát máy.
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

        // Shader siêu nhẹ khi không bật LUT
        private const val FRAGMENT_SHADER_PLAIN = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES uCameraTex;
            in vec2 vTexCoord;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(texture(uCameraTex, vTexCoord).rgb, 1.0);
            }
        """

        // Shader 3D LUT phần cứng
        private const val FRAGMENT_SHADER_LUT = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            precision mediump sampler3D;
            uniform samplerExternalOES uCameraTex;
            uniform sampler3D uLutTex;
            uniform float uLutScale;
            uniform float uLutOffset;
            in vec2 vTexCoord;
            out vec4 fragColor;
            void main() {
                vec3 rgb = texture(uCameraTex, vTexCoord).rgb;
                vec3 coord = clamp(rgb, 0.0, 1.0) * uLutScale + uLutOffset;
                fragColor = vec4(texture(uLutTex, coord).rgb, 1.0);
            }
        """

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
    private var currentEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    // Shader Plain (không LUT)
    private var programPlain = 0
    private var plainTexMatrixLoc = -1
    private var plainCropScaleLoc = -1
    private var plainCameraTexLoc = -1

    // Shader LUT
    private var programLut = 0
    private var lutTexMatrixLoc = -1
    private var lutCropScaleLoc = -1
    private var lutCameraTexLoc = -1
    private var lutTexLoc = -1
    private var lutScaleLoc = -1
    private var lutOffsetLoc = -1

    private var cameraTexId = 0
    private var lutTexId = 0
    private var hasLut = false
    private var lutScale = 0f
    private var lutOffset = 0f
    private var pendingLut: LutData? = null
    private var isGlInitialized = false

    private var pendingPreviewSurface: Surface? = null
    private var previewWidth = 0
    private var previewHeight = 0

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
            pendingPreviewSurface = surface
            previewWidth = width
            previewHeight = height
            if (isGlInitialized) {
                attachPreviewSurfaceInternal()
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
            pendingLut = lut
            if (isGlInitialized) {
                uploadLutTexture(lut)
            }
        }
    }

    fun startVideoRecordingSurface(surface: Surface, width: Int, height: Int) {
        val latch = CountDownLatch(1)
        glHandler?.post {
            try {
                releaseEncoderEglSurface()
                encoderWidth = width
                encoderHeight = height
                if (isGlInitialized && surface.isValid && eglConfig != null) {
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
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return

        // Dùng EGL_OPENGL_ES2_BIT để tương thích 100% mọi chip Qualcomm/MediaTek trên Xiaomi
        eglConfig = chooseEglConfig(withRecordable = true) ?: chooseEglConfig(withRecordable = false) ?: return

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) return

        val pbufferAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        dummySurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0)
        makeCurrentIfNeeded(dummySurface)

        programPlain = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER_PLAIN)
        plainTexMatrixLoc = GLES30.glGetUniformLocation(programPlain, "uTexMatrix")
        plainCropScaleLoc = GLES30.glGetUniformLocation(programPlain, "uCropScale")
        plainCameraTexLoc = GLES30.glGetUniformLocation(programPlain, "uCameraTex")

        programLut = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER_LUT)
        lutTexMatrixLoc = GLES30.glGetUniformLocation(programLut, "uTexMatrix")
        lutCropScaleLoc = GLES30.glGetUniformLocation(programLut, "uCropScale")
        lutCameraTexLoc = GLES30.glGetUniformLocation(programLut, "uCameraTex")
        lutTexLoc = GLES30.glGetUniformLocation(programLut, "uLutTex")
        lutScaleLoc = GLES30.glGetUniformLocation(programLut, "uLutScale")
        lutOffsetLoc = GLES30.glGetUniformLocation(programLut, "uLutOffset")

        val texIds = IntArray(2)
        GLES30.glGenTextures(2, texIds, 0)
        cameraTexId = texIds[0]
        lutTexId = texIds[1]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // Khởi tạo sẵn identity 3D LUT 2x2x2 để texture luôn hợp lệ trên mọi driver GPU
        initIdentityLutTexture()

        isGlInitialized = true
        if (pendingLut != null) {
            uploadLutTexture(pendingLut)
        }
        if (pendingPreviewSurface != null) {
            attachPreviewSurfaceInternal()
        }

        val st = SurfaceTexture(cameraTexId).apply {
            setDefaultBufferSize(1440, 1080)
            setOnFrameAvailableListener({ onFrameAvailable() }, glHandler)
        }
        surfaceTexture = st
        cameraInputSurface = Surface(st)
        onCameraSurfaceReady(cameraInputSurface!!)
    }

    private fun chooseEglConfig(withRecordable: Boolean): EGLConfig? {
        val attrs = if (withRecordable) {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
        } else {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
        }
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attrs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            return null
        }
        return configs[0]
    }

    private fun attachPreviewSurfaceInternal() {
        releasePreviewEglSurface()
        val surface = pendingPreviewSurface ?: return
        val cfg = eglConfig ?: return
        if (!surface.isValid) return

        val attrs = intArrayOf(EGL14.EGL_NONE)
        previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, attrs, 0)
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            makeCurrentIfNeeded(previewEglSurface)
        }
    }

    private fun initIdentityLutTexture() {
        val identity = ByteBuffer.allocateDirect(2 * 2 * 2 * 4).order(ByteOrder.nativeOrder())
        for (b in 0..1) {
            for (g in 0..1) {
                for (r in 0..1) {
                    identity.put((r * 255).toByte())
                    identity.put((g * 255).toByte())
                    identity.put((b * 255).toByte())
                    identity.put(255.toByte())
                }
            }
        }
        identity.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8,
            2, 2, 2, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, identity
        )
    }

    private fun uploadLutTexture(lut: LutData?) {
        if (!isGlInitialized) return
        if (lut == null) {
            hasLut = false
            return
        }
        if (currentEglSurface == EGL14.EGL_NO_SURFACE) {
            makeCurrentIfNeeded(dummySurface)
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        synchronized(lut.rgbaBuffer) {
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
            lut.rgbaBuffer.position(0)
        }
        val sizeF = lut.size.toFloat()
        lutScale = (sizeF - 1f) / sizeF
        lutOffset = 0.5f / sizeF
        hasLut = true
    }

    private fun onFrameAvailable() {
        val st = surfaceTexture ?: return
        if (!isGlInitialized) return

        val target = if (previewEglSurface != EGL14.EGL_NO_SURFACE) previewEglSurface else dummySurface
        makeCurrentIfNeeded(target)
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)

        // 1. Vẽ ra màn hình xem trước (SurfaceView)
        if (previewEglSurface != EGL14.EGL_NO_SURFACE && previewWidth > 0 && previewHeight > 0) {
            drawQuad(previewWidth, previewHeight, targetAspectMode.ratioPortrait)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
        }

        // 2. Nếu đang quay phim -> vẽ tiếp ra MediaRecorder Surface
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && encoderWidth > 0 && encoderHeight > 0) {
            makeCurrentIfNeeded(encoderEglSurface)
            val encoderAspect = encoderWidth.toFloat() / encoderHeight.toFloat()
            drawQuad(encoderWidth, encoderHeight, encoderAspect)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, st.timestamp)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
        }
    }

    private fun drawQuad(viewportW: Int, viewportH: Int, targetRatio: Float) {
        GLES30.glViewport(0, 0, viewportW, viewportH)

        val scaleX: Float
        val scaleY: Float
        if (targetRatio > sourceBufferPortraitRatio) {
            scaleX = 1f
            scaleY = sourceBufferPortraitRatio / targetRatio
        } else {
            scaleX = targetRatio / sourceBufferPortraitRatio
            scaleY = 1f
        }

        val useLut = hasLut && programLut != 0
        if (useLut) {
            GLES30.glUseProgram(programLut)
            GLES30.glUniformMatrix4fv(lutTexMatrixLoc, 1, false, texMatrix, 0)
            GLES30.glUniform2f(lutCropScaleLoc, scaleX, scaleY)
            GLES30.glUniform1f(lutScaleLoc, lutScale)
            GLES30.glUniform1f(lutOffsetLoc, lutOffset)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
            GLES30.glUniform1i(lutCameraTexLoc, 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
            GLES30.glUniform1i(lutTexLoc, 1)
        } else {
            GLES30.glUseProgram(programPlain)
            GLES30.glUniformMatrix4fv(plainTexMatrixLoc, 1, false, texMatrix, 0)
            GLES30.glUniform2f(plainCropScaleLoc, scaleX, scaleY)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
            GLES30.glUniform1i(plainCameraTexLoc, 0)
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

    private fun makeCurrentIfNeeded(surface: EGLSurface) {
        if (currentEglSurface === surface) return
        if (EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) {
            currentEglSurface = surface
        }
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        if (vs == 0 || fs == 0) return 0
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linkStatus, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun releasePreviewEglSurface() {
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            if (currentEglSurface === previewEglSurface) {
                makeCurrentIfNeeded(dummySurface)
            }
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun releaseEncoderEglSurface() {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            if (currentEglSurface === encoderEglSurface) {
                makeCurrentIfNeeded(dummySurface)
            }
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun releaseGl() {
        isGlInitialized = false
        releaseEncoderEglSurface()
        releasePreviewEglSurface()
        cameraInputSurface?.release()
        cameraInputSurface = null
        surfaceTexture?.release()
        surfaceTexture = null
        pendingPreviewSurface = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            currentEglSurface = EGL14.EGL_NO_SURFACE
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
