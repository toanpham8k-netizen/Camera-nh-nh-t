package com.fastcam.lite

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class FlashMode {
    AUTO, ON, OFF;

    fun next(): FlashMode = when (this) {
        AUTO -> ON
        ON -> OFF
        OFF -> AUTO
    }
}

data class LensOption(
    val label: String,
    val cameraId: String,
    val zoomRatio: Float,
    val isSeparateCamera: Boolean
)

/**
 * Lõi Camera2 thuần tối ưu cho điện thoại Xiaomi (Android 10+):
 * - Mở camera song song ngay từ onCreate() trên HandlerThread ưu tiên cao.
 * - Mọi thao tác state chạy tuần tự trên cameraHandler để tránh race condition.
 * - Hỗ trợ đa ống kính (cả logical zoom < 1x lẫn physical camera riêng trên Xiaomi).
 * - Hỗ trợ Tap-to-focus, chỉnh EV mượt, Zoom mượt, Flash Auto/On/Off, chụp nhanh không chặn preview.
 */
class CameraController(
    context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onPreviewSizeReady(width: Int, height: Int)
        fun onLensOptionsUpdated(options: List<LensOption>, activeIndex: Int)
        fun onZoomChanged(zoomRatio: Float)
        fun onExposureRangeReady(minEv: Int, maxEv: Int, currentEv: Int)
        fun onFlashAvailabilityChanged(available: Boolean)
        fun onShutterFired()
        fun onJpegCaptured(bytes: ByteArray, jpegOrientation: Int, isFrontCamera: Boolean)
        fun onError(message: String)
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null

    // Thông tin camera hiện tại
    private var isFrontFacing = false
    private var activeCameraId: String? = null
    private var characteristics: CameraCharacteristics? = null
    private var sensorOrientation = 90
    private var activeArraySize = Rect(0, 0, 4000, 3000)
    private var previewSize = Size(1440, 1080)
    private var captureSize = Size(4000, 3000)
    private var bestFpsRange: Range<Int>? = null

    // Danh sách camera back / front phát hiện được
    private var backMainCameraId: String? = null
    private var frontCameraId: String? = null
    private var lensOptions: List<LensOption> = emptyList()
    private var activeLensIndex = 0

    // Trạng thái điều khiển
    var flashMode: FlashMode = FlashMode.AUTO
        private set
    private var flashAvailable = false
    private var minZoom = 1.0f
    private var maxZoom = 8.0f
    private var currentZoom = 1.0f
    private var evRange: Range<Int> = Range(0, 0)
    private var currentEv = 0
    private var deviceOrientationDegrees = 0

    // State machine cho chụp ảnh có flash / precapture
    private enum class CaptureState { PREVIEW, WAITING_PRECAPTURE, CAPTURE_TRIGGERED }
    private var captureState = CaptureState.PREVIEW
    private var precaptureTimeoutRunnable: Runnable? = null
    private var resetFocusRunnable: Runnable? = null

    private var isOpening = false
    private var isStarted = false

    fun startThread() {
        if (bgThread != null) return
        bgThread = HandlerThread("FastCamBg", Process.THREAD_PRIORITY_DISPLAY).also {
            it.start()
            bgHandler = Handler(it.looper)
        }
    }

    fun stopThread() {
        bgThread?.quitSafely()
        try {
            bgThread?.join(500)
        } catch (_: InterruptedException) {
        }
        bgThread = null
        bgHandler = null
    }

    /**
     * Gọi sớm nhất có thể (ngay trong onCreate/onResume khi đã có quyền CAMERA)
     * để mở phần cứng camera song song với quá trình khởi tạo SurfaceView.
     */
    private var isVideoRecording = false

    fun setVideoRecordingMode(recording: Boolean) {
        bgHandler?.post {
            if (isVideoRecording == recording) return@post
            isVideoRecording = recording
            updateRepeatingPreview()
        }
    }

    fun openCamera() {
        startThread()
        bgHandler?.post {
            isStarted = true
            if (backMainCameraId == null && frontCameraId == null) {
                discoverCameras()
            }
            val targetId = activeCameraId ?: if (isFrontFacing) frontCameraId else backMainCameraId
            if (targetId == null) {
                postMain { listener.onError("Không tìm thấy camera trên thiết bị") }
                return@post
            }
            openCameraInternal(targetId)
        }
    }

    fun setPreviewSurface(surface: Surface?) {
        startThread()
        bgHandler?.post {
            previewSurface = surface
            if (surface != null && cameraDevice != null && captureSession == null) {
                createCaptureSessionInternal()
            }
        }
    }

    fun closeCamera() {
        val handler = bgHandler ?: return
        handler.post {
            isStarted = false
            isOpening = false
            cancelPendingTimers()
            closeSessionAndDevice()
        }
    }

    fun updateDeviceOrientation(degrees: Int) {
        deviceOrientationDegrees = degrees
    }

    fun switchCamera() {
        bgHandler?.post {
            if (!isStarted) return@post
            val nextFront = !isFrontFacing
            val targetId = if (nextFront) frontCameraId else backMainCameraId
            if (targetId == null) return@post

            isFrontFacing = nextFront
            currentZoom = 1.0f
            currentEv = 0
            closeSessionAndDevice()
            openCameraInternal(targetId)
        }
    }

    fun selectLens(index: Int) {
        bgHandler?.post {
            if (!isStarted || index !in lensOptions.indices) return@post
            val option = lensOptions[index]
            activeLensIndex = index

            if (option.isSeparateCamera && option.cameraId != activeCameraId) {
                currentZoom = 1.0f
                currentEv = 0
                closeSessionAndDevice()
                openCameraInternal(option.cameraId)
            } else {
                applyZoomInternal(option.zoomRatio)
                postMain { listener.onLensOptionsUpdated(lensOptions, activeLensIndex) }
            }
        }
    }

    fun cycleFlash(): FlashMode {
        flashMode = flashMode.next()
        bgHandler?.post { updateRepeatingPreview() }
        return flashMode
    }

    fun setZoom(zoomRatio: Float) {
        bgHandler?.post {
            applyZoomInternal(zoomRatio)
        }
    }

    fun scaleZoom(scaleFactor: Float) {
        bgHandler?.post {
            val target = (currentZoom * scaleFactor).coerceIn(minZoom, maxZoom)
            applyZoomInternal(target)
        }
    }

    fun setExposureCompensation(ev: Int) {
        bgHandler?.post {
            val clamped = ev.coerceIn(evRange.lower, evRange.upper)
            if (clamped == currentEv) return@post
            currentEv = clamped
            updateRepeatingPreview()
        }
    }

    /**
     * Chạm lấy nét theo tọa độ chuẩn hóa [0..1] trên SurfaceView.
     */
    fun triggerFocus(normX: Float, normY: Float) {
        bgHandler?.post {
            val session = captureSession ?: return@post
            val builder = previewRequestBuilder ?: return@post
            val chars = characteristics ?: return@post

            val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            if (maxAfRegions <= 0 && maxAeRegions <= 0) return@post

            val meteringRect = computeMeteringRectangle(normX, normY)

            try {
                // Reset EV nhẹ về 0 khi chạm điểm lấy nét mới
                currentEv = 0
                postMain { listener.onExposureRangeReady(evRange.lower, evRange.upper, currentEv) }

                applyCommonPreviewSettings(builder)
                if (maxAfRegions > 0) {
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                }
                if (maxAeRegions > 0) {
                    builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
                }

                // Gửi 1 frame trigger AF
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                session.capture(builder.build(), previewCallback, bgHandler)

                // Tiếp tục preview giữ vùng metering nhưng bỏ trigger
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                session.setRepeatingRequest(builder.build(), previewCallback, bgHandler)

                // Sau 4 giây tự quay lại lấy nét liên tục (CONTINUOUS_PICTURE)
                resetFocusRunnable?.let { bgHandler?.removeCallbacks(it) }
                resetFocusRunnable = Runnable { resetFocusToContinuous() }.also {
                    bgHandler?.postDelayed(it, 4000L)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun capturePhoto() {
        bgHandler?.post {
            if (cameraDevice == null || captureSession == null || imageReader == null) return@post
            if (captureState != CaptureState.PREVIEW) return@post

            // Khi flash tắt hoặc camera không có flash -> bắn thẳng không cần chờ precapture (siêu nhanh)
            val needPrecapture = flashAvailable && (flashMode == FlashMode.ON || flashMode == FlashMode.AUTO)
            if (!needPrecapture) {
                captureState = CaptureState.CAPTURE_TRIGGERED
                fireStillCapture()
            } else {
                runPrecaptureSequence()
            }
        }
    }

    private fun discoverCameras() {
        try {
            val ids = cameraManager.cameraIdList
            var backMain: String? = null
            var front: String? = null

            for (id in ids) {
                val c = cameraManager.getCameraCharacteristics(id)
                val facing = c.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK && backMain == null) {
                    backMain = id
                } else if (facing == CameraCharacteristics.LENS_FACING_FRONT && front == null) {
                    front = id
                }
            }
            backMainCameraId = backMain
            frontCameraId = front
        } catch (_: CameraAccessException) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal(cameraId: String) {
        if (isOpening || (cameraDevice != null && activeCameraId == cameraId)) return
        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            characteristics = chars
            activeCameraId = cameraId
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            activeArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: Rect(0, 0, 4000, 3000)
            flashAvailable = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

            // Zoom range
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (zoomRange != null) {
                    minZoom = zoomRange.lower
                    maxZoom = min(zoomRange.upper, 10.0f)
                } else {
                    minZoom = 1.0f
                    maxZoom = min(chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f, 10.0f)
                }
            } else {
                minZoom = 1.0f
                maxZoom = min(chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f, 10.0f)
            }
            currentZoom = 1.0f.coerceIn(minZoom, maxZoom)

            // EV range
            evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
            currentEv = 0

            // Chọn dải FPS mượt (ưu tiên 30..60 hoặc 30..30)
            bestFpsRange = chooseBestFpsRange(
                chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            )

            // Chọn kích thước ảnh chụp (ưu tiên 4:3 độ phân giải cao nhất) và preview 4:3 mượt (tối đa 1440x1080)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map != null) {
                captureSize = chooseBestJpegSize(map.getOutputSizes(ImageFormat.JPEG))
                previewSize = chooseBestPreviewSize(
                    map.getOutputSizes(android.graphics.SurfaceTexture::class.java),
                    captureSize
                )
            }

            // Cập nhật danh sách ống kính cho camera sau
            buildLensOptions(cameraId)

            postMain {
                listener.onPreviewSizeReady(previewSize.width, previewSize.height)
                listener.onFlashAvailabilityChanged(flashAvailable)
                listener.onExposureRangeReady(evRange.lower, evRange.upper, currentEv)
                listener.onZoomChanged(currentZoom)
                listener.onLensOptionsUpdated(lensOptions, activeLensIndex)
            }

            // Chuẩn bị ImageReader (maxImages = 3 để bấm chụp liên tiếp không khựng)
            imageReader?.close()
            imageReader = ImageReader.newInstance(
                captureSize.width,
                captureSize.height,
                ImageFormat.JPEG,
                3
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        val jpegOrientation = computeJpegOrientation()
                        listener.onJpegCaptured(bytes, jpegOrientation, isFrontFacing)
                    } finally {
                        image.close()
                    }
                }, bgHandler)
            }

            isOpening = true
            cameraManager.openCamera(cameraId, deviceStateCallback, bgHandler)
        } catch (e: Exception) {
            isOpening = false
            postMain { listener.onError("Không thể mở camera: ${e.message}") }
        }
    }

    /**
     * Xây dựng dải nút chọn ống kính (vd: 0.5x / 1x / 2x).
     * Hỗ trợ cả logical zoom < 1x lẫn ống kính góc siêu rộng physical riêng biệt trên Xiaomi.
     */
    private fun buildLensOptions(currentId: String) {
        if (isFrontFacing) {
            lensOptions = emptyList()
            activeLensIndex = 0
            return
        }

        val options = mutableListOf<LensOption>()
        val mainId = backMainCameraId ?: currentId

        if (currentId == mainId && minZoom < 0.95f) {
            val wideLabel = if (minZoom <= 0.55f) "0.5x" else "${(minZoom * 10f).roundToInt() / 10f}x"
            options.add(LensOption(wideLabel, mainId, minZoom, false))
        } else {
            val ultrawideId = findSeparateUltrawideCameraId()
            if (ultrawideId != null) {
                options.add(LensOption("0.5x", ultrawideId, 1.0f, true))
            }
        }

        options.add(LensOption("1x", mainId, 1.0f, currentId != mainId))
        if (maxZoom >= 2.0f || currentId != mainId) {
            options.add(LensOption("2x", mainId, 2.0f, currentId != mainId))
        }

        lensOptions = options
        activeLensIndex = options.indexOfFirst {
            it.cameraId == currentId && abs(it.zoomRatio - currentZoom) < 0.15f
        }.coerceAtLeast(0)
    }

    private fun findSeparateUltrawideCameraId(): String? {
        val mainId = backMainCameraId ?: return null
        return try {
            val mainChars = cameraManager.getCameraCharacteristics(mainId)
            val mainFocal = mainChars
                .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull() ?: return null

            // Kiểm tra cả cameraIdList lẫn physicalCameraIds (Xiaomi thường đặt ống kính 0.5x ở ID 2, 3 hoặc 21)
            val candidateIds = LinkedHashSet<String>()
            candidateIds.addAll(cameraManager.cameraIdList)
            candidateIds.addAll(mainChars.physicalCameraIds)
            listOf("2", "3", "21").forEach { candidateIds.add(it) }

            var bestWideId: String? = null
            var smallestFocal = mainFocal * 0.78f

            for (id in candidateIds) {
                if (id == mainId) continue
                val c = try {
                    cameraManager.getCameraCharacteristics(id)
                } catch (_: Exception) {
                    continue
                }
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: continue
                if (focal < smallestFocal) {
                    smallestFocal = focal
                    bestWideId = id
                }
            }
            bestWideId
        } catch (_: Exception) {
            null
        }
    }

    private val deviceStateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            isOpening = false
            if (!isStarted) {
                camera.close()
                return
            }
            cameraDevice = camera
            if (previewSurface != null) {
                createCaptureSessionInternal()
            }
        }

        override fun onDisconnected(camera: CameraDevice) {
            isOpening = false
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
        }

        override fun onError(camera: CameraDevice, error: Int) {
            isOpening = false
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
            postMain { listener.onError("Lỗi phần cứng camera (mã $error)") }
        }
    }

    private fun createCaptureSessionInternal() {
        val device = cameraDevice ?: return
        val surface = previewSurface ?: return
        val readerSurface = imageReader?.surface ?: return
        if (!surface.isValid) return

        try {
            val outputs = listOf(
                OutputConfiguration(surface),
                OutputConfiguration(readerSurface)
            )
            val executor = java.util.concurrent.Executor { command ->
                bgHandler?.post(command)
            }
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null || !isStarted) {
                            session.close()
                            return
                        }
                        captureSession = session
                        startPreviewInternal()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        postMain { listener.onError("Không thể cấu hình phiên camera") }
                    }
                }
            )
            device.createCaptureSession(config)
        } catch (e: Exception) {
            postMain { listener.onError("Lỗi tạo phiên camera: ${e.message}") }
        }
    }

    private fun startPreviewInternal() {
        val device = cameraDevice ?: return
        val surface = previewSurface ?: return
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
            }
            previewRequestBuilder = builder
            applyCommonPreviewSettings(builder)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            captureSession?.setRepeatingRequest(builder.build(), previewCallback, bgHandler)
        } catch (_: Exception) {
        }
    }

    private fun updateRepeatingPreview() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        try {
            applyCommonPreviewSettings(builder)
            session.setRepeatingRequest(builder.build(), previewCallback, bgHandler)
        } catch (_: Exception) {
        }
    }

    private fun applyCommonPreviewSettings(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentEv)
        bestFpsRange?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        if (isVideoRecording) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        applyFlashToRequest(builder, isStillCapture = false)
        applyZoomToRequest(builder)
    }

    private fun applyFlashToRequest(builder: CaptureRequest.Builder, isStillCapture: Boolean) {
        if (!flashAvailable) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            return
        }
        if (isVideoRecording && !isStillCapture) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (flashMode == FlashMode.ON) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            return
        }
        when (flashMode) {
            FlashMode.OFF -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            }
            FlashMode.ON -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                if (isStillCapture) {
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                }
            }
            FlashMode.AUTO -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
            }
        }
    }

    private fun applyZoomInternal(zoomRatio: Float) {
        val clamped = zoomRatio.coerceIn(minZoom, maxZoom)
        if (abs(clamped - currentZoom) < 0.005f) return
        currentZoom = clamped
        updateRepeatingPreview()
        postMain { listener.onZoomChanged(currentZoom) }
    }

    private fun applyZoomToRequest(builder: CaptureRequest.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom)
        } else {
            val cropW = (activeArraySize.width() / currentZoom).roundToInt()
            val cropH = (activeArraySize.height() / currentZoom).roundToInt()
            val left = (activeArraySize.width() - cropW) / 2
            val top = (activeArraySize.height() - cropH) / 2
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
        }
    }

    private fun resetFocusToContinuous() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        try {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, null)
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, null)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            session.capture(builder.build(), previewCallback, bgHandler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), previewCallback, bgHandler)
        } catch (_: Exception) {
        }
    }

    private fun runPrecaptureSequence() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        try {
            captureState = CaptureState.WAITING_PRECAPTURE
            builder.set(
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START
            )
            session.capture(builder.build(), previewCallback, bgHandler)
            builder.set(
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE
            )

            // Timeout an toàn 1.5s phòng trường hợp HAL của một số ROM không trả về AE_STATE_CONVERGED
            precaptureTimeoutRunnable?.let { bgHandler?.removeCallbacks(it) }
            precaptureTimeoutRunnable = Runnable {
                if (captureState == CaptureState.WAITING_PRECAPTURE) {
                    captureState = CaptureState.CAPTURE_TRIGGERED
                    fireStillCapture()
                }
            }.also {
                bgHandler?.postDelayed(it, 1500L)
            }
        } catch (_: Exception) {
            captureState = CaptureState.PREVIEW
        }
    }

    private fun fireStillCapture() {
        val device = cameraDevice ?: run {
            captureState = CaptureState.PREVIEW
            return
        }
        val session = captureSession ?: run {
            captureState = CaptureState.PREVIEW
            return
        }
        val readerSurface = imageReader?.surface ?: run {
            captureState = CaptureState.PREVIEW
            return
        }

        try {
            precaptureTimeoutRunnable?.let { bgHandler?.removeCallbacks(it) }
            val stillBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(readerSurface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentEv)
                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, computeJpegOrientation())
                applyFlashToRequest(this, isStillCapture = true)
                applyZoomToRequest(this)
            }

            postMain { listener.onShutterFired() }

            session.capture(
                stillBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        captureState = CaptureState.PREVIEW
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: android.hardware.camera2.CaptureFailure
                    ) {
                        captureState = CaptureState.PREVIEW
                    }
                },
                bgHandler
            )
        } catch (_: Exception) {
            captureState = CaptureState.PREVIEW
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureProgressed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            partialResult: CaptureResult
        ) {
            processCaptureResult(partialResult)
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            processCaptureResult(result)
        }

        private fun processCaptureResult(result: CaptureResult) {
            if (captureState != CaptureState.WAITING_PRECAPTURE) return
            val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
            if (aeState == null ||
                aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
            ) {
                captureState = CaptureState.CAPTURE_TRIGGERED
                fireStillCapture()
            }
        }
    }

    private fun computeJpegOrientation(): Int {
        val deviceRotation = ((deviceOrientationDegrees + 45) / 90 * 90) % 360
        return if (isFrontFacing) {
            (sensorOrientation - deviceRotation + 360) % 360
        } else {
            (sensorOrientation + deviceRotation) % 360
        }
    }

    private fun computeMeteringRectangle(normX: Float, normY: Float): MeteringRectangle {
        val x = normX.coerceIn(0f, 1f)
        val y = normY.coerceIn(0f, 1f)
        val adjustedX = if (isFrontFacing) 1f - x else x

        // Chuyển tọa độ màn hình portrait sang tọa độ cảm biến
        val sensorX: Float
        val sensorY: Float
        when (sensorOrientation) {
            90 -> {
                sensorX = y
                sensorY = 1f - adjustedX
            }
            270 -> {
                sensorX = 1f - y
                sensorY = adjustedX
            }
            180 -> {
                sensorX = 1f - adjustedX
                sensorY = 1f - y
            }
            else -> {
                sensorX = adjustedX
                sensorY = y
            }
        }

        val cx = (sensorX * activeArraySize.width()).roundToInt()
        val cy = (sensorY * activeArraySize.height()).roundToInt()
        val halfSize = (min(activeArraySize.width(), activeArraySize.height()) * 0.08f).roundToInt()

        val rect = Rect(
            max(0, cx - halfSize),
            max(0, cy - halfSize),
            min(activeArraySize.width(), cx + halfSize),
            min(activeArraySize.height(), cy + halfSize)
        )
        return MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    private fun chooseBestJpegSize(sizes: Array<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(4000, 3000)
        // Ưu tiên tỷ lệ 4:3 độ phân giải lớn nhất (chuẩn cảm biến điện thoại)
        val fourThree = sizes.filter { abs(it.width.toFloat() / it.height - 4f / 3f) < 0.05f }
        val pool = if (fourThree.isNotEmpty()) fourThree else sizes.toList()
        return pool.maxByOrNull { it.width.toLong() * it.height.toLong() } ?: sizes[0]
    }

    private fun chooseBestFpsRange(ranges: Array<Range<Int>>?): Range<Int>? {
        if (ranges.isNullOrEmpty()) return null
        // Ưu tiên dải có max 60fps với min <= 30 (chuyển mượt cả sáng lẫn tối), kế đến 30..30
        return ranges.firstOrNull { it.upper == 60 && it.lower in 15..30 }
            ?: ranges.firstOrNull { it.upper == 30 && it.lower == 30 }
            ?: ranges.filter { it.upper >= 30 }.maxByOrNull { it.upper * 100 + it.lower }
    }

    private fun chooseBestPreviewSize(sizes: Array<Size>?, jpegSize: Size): Size {
        if (sizes.isNullOrEmpty()) return Size(1440, 1080)
        val targetRatio = jpegSize.width.toFloat() / jpegSize.height
        // Giới hạn tối ưu 1440x1080 (giảm 44% băng thông GPU so với 1920x1440, vẫn sắc nét 1:1 màn hình 1080p)
        val candidates = sizes.filter {
            it.width <= 1440 && it.height <= 1080 &&
                abs(it.width.toFloat() / it.height - targetRatio) < 0.05f
        }
        if (candidates.isNotEmpty()) {
            return candidates.maxByOrNull { it.width * it.height }!!
        }
        val fallback1920 = sizes.filter {
            it.width <= 1920 && it.height <= 1440 &&
                abs(it.width.toFloat() / it.height - targetRatio) < 0.05f
        }
        if (fallback1920.isNotEmpty()) {
            return fallback1920.maxByOrNull { it.width * it.height }!!
        }
        return sizes.filter { it.width <= 1440 }
            .maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height }!!
    }

    private fun cancelPendingTimers() {
        precaptureTimeoutRunnable?.let { bgHandler?.removeCallbacks(it) }
        resetFocusRunnable?.let { bgHandler?.removeCallbacks(it) }
        precaptureTimeoutRunnable = null
        resetFocusRunnable = null
    }

    private fun closeSessionAndDevice() {
        captureState = CaptureState.PREVIEW
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        previewRequestBuilder = null

        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
    }

    private fun postMain(action: () -> Unit) {
        mainHandler.post(action)
    }
}
