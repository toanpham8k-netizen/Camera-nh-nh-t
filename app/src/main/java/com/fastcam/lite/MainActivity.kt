package com.fastcam.lite

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.net.Uri
import android.os.Bundle
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Activity chính kế thừa trực tiếp android.app.Activity (không dùng AppCompat)
 * để giảm tối đa độ trễ khởi động (Cold Start) và dung lượng APK.
 */
class MainActivity : Activity(), CameraController.Listener {

    private companion object {
        const val REQ_CAMERA = 100
    }

    private lateinit var cameraController: CameraController
    private lateinit var photoSaver: PhotoSaver

    private lateinit var surfaceView: AutoFitSurfaceView
    private lateinit var focusOverlay: FocusOverlayView
    private lateinit var shutterFlashView: View
    private lateinit var btnFlash: ImageButton
    private lateinit var txtZoomBadge: TextView
    private lateinit var lensBar: LinearLayout
    private lateinit var imgThumbnail: ImageView
    private lateinit var btnShutter: View
    private lateinit var btnSwitchCamera: ImageButton
    private lateinit var permissionContainer: View

    private var orientationListener: OrientationEventListener? = null
    private var lastPhotoUri: Uri? = null

    // Trạng thái điều chỉnh EV bằng vuốt dọc sau khi chạm lấy nét
    private var evMin = 0
    private var evMax = 0
    private var evCurrent = 0
    private var isDraggingEv = false
    private var dragStartY = 0f
    private var dragStartEv = 0
    private var isScaling = false

    private val hideZoomBadgeRunnable = Runnable {
        txtZoomBadge.visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        cameraController = CameraController(this, this)
        photoSaver = PhotoSaver(contentResolver)

        // Mở phần cứng camera NGAY LẬP TỨC song song với việc inflate UI
        if (hasCameraPermission()) {
            cameraController.openCamera()
        }

        setContentView(R.layout.activity_main)
        bindViews()
        setupSurface()
        setupGestures()
        setupOrientationListener()

        if (!hasCameraPermission()) {
            permissionContainer.visibility = View.VISIBLE
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    private fun bindViews() {
        surfaceView = findViewById(R.id.surfaceView)
        focusOverlay = findViewById(R.id.focusOverlay)
        shutterFlashView = findViewById(R.id.shutterFlashView)
        btnFlash = findViewById(R.id.btnFlash)
        txtZoomBadge = findViewById(R.id.txtZoomBadge)
        lensBar = findViewById(R.id.lensBar)
        imgThumbnail = findViewById(R.id.imgThumbnail)
        btnShutter = findViewById(R.id.btnShutter)
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera)
        permissionContainer = findViewById(R.id.permissionContainer)

        // Bo tròn thumbnail bằng OutlineProvider nhẹ
        imgThumbnail.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        imgThumbnail.clipToOutline = true

        btnShutter.setOnClickListener {
            triggerCapture()
        }

        btnSwitchCamera.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            focusOverlay.hideImmediate()
            cameraController.switchCamera()
        }

        btnFlash.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            updateFlashIcon(cameraController.cycleFlash())
        }

        imgThumbnail.setOnClickListener {
            openLastPhotoInGallery()
        }

        findViewById<Button>(R.id.btnGrantPermission).setOnClickListener {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }

        updateFlashIcon(cameraController.flashMode)
    }

    private fun setupSurface() {
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                cameraController.setPreviewSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                cameraController.setPreviewSurface(holder.surface)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                cameraController.setPreviewSurface(null)
            }
        })
    }

    private fun setupGestures() {
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    isScaling = true
                    isDraggingEv = false
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    cameraController.scaleZoom(detector.scaleFactor)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    isScaling = false
                }
            }
        )

        val tapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    val w = surfaceView.width.toFloat()
                    val h = surfaceView.height.toFloat()
                    if (w <= 0f || h <= 0f) return false

                    val normX = (e.x / w).coerceIn(0f, 1f)
                    val normY = (e.y / h).coerceIn(0f, 1f)
                    cameraController.triggerFocus(normX, normY)

                    val evEnabled = evMax > evMin
                    focusOverlay.showFocus(
                        e.x + surfaceView.left,
                        e.y + surfaceView.top,
                        evToFraction(0),
                        evEnabled
                    )
                    return true
                }
            }
        )

        surfaceView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (event.pointerCount == 1 && !isScaling) {
                tapDetector.onTouchEvent(event)
                handleEvDrag(event)
            } else {
                isDraggingEv = false
            }
            true
        }
    }

    private fun handleEvDrag(event: MotionEvent) {
        if (evMax <= evMin || !focusOverlay.isShowing()) return
        val density = resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartY = event.y
                dragStartEv = evCurrent
                isDraggingEv = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = dragStartY - event.y // Vuốt lên -> tăng sáng (+)
                if (!isDraggingEv && abs(dy) > 12f * density) {
                    isDraggingEv = true
                }
                if (isDraggingEv) {
                    val totalSpanPx = 220f * density
                    val evDelta = ((dy / totalSpanPx) * (evMax - evMin)).roundToInt()
                    val targetEv = (dragStartEv + evDelta).coerceIn(evMin, evMax)
                    if (targetEv != evCurrent) {
                        evCurrent = targetEv
                        cameraController.setExposureCompensation(evCurrent)
                        focusOverlay.updateEv(evToFraction(evCurrent))
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDraggingEv = false
            }
        }
    }

    private fun setupOrientationListener() {
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation != ORIENTATION_UNKNOWN) {
                    cameraController.updateDeviceOrientation(orientation)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
        if (hasCameraPermission()) {
            permissionContainer.visibility = View.GONE
            cameraController.openCamera()
            val surface = surfaceView.holder.surface
            if (surface != null && surface.isValid) {
                cameraController.setPreviewSurface(surface)
            }
        }
    }

    override fun onPause() {
        orientationListener?.disable()
        cameraController.closeCamera()
        super.onPause()
    }

    override fun onDestroy() {
        cameraController.stopThread()
        photoSaver.shutdown()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            triggerCapture()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode == REQ_CAMERA &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            permissionContainer.visibility = View.GONE
            cameraController.openCamera()
        }
    }

    private fun triggerCapture() {
        btnShutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        btnShutter.animate().scaleX(0.9f).scaleY(0.9f).setDuration(60).withEndAction {
            btnShutter.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
        }.start()
        cameraController.capturePhoto()
    }

    private fun openLastPhotoInGallery() {
        val uri = lastPhotoUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "image/jpeg")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Không tìm thấy ứng dụng Thư viện", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateFlashIcon(mode: FlashMode) {
        val resId = when (mode) {
            FlashMode.AUTO -> R.drawable.ic_flash_auto
            FlashMode.ON -> R.drawable.ic_flash_on
            FlashMode.OFF -> R.drawable.ic_flash_off
        }
        btnFlash.setImageResource(resId)
    }

    private fun evToFraction(ev: Int): Float {
        if (evMax <= evMin) return 0.5f
        return (ev - evMin).toFloat() / (evMax - evMin).toFloat()
    }

    private fun hasCameraPermission(): Boolean {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    // --- CameraController.Listener ---

    override fun onPreviewSizeReady(width: Int, height: Int) {
        surfaceView.holder.setFixedSize(width, height)
        surfaceView.setAspectRatio(width, height)
    }

    override fun onLensOptionsUpdated(options: List<LensOption>, activeIndex: Int) {
        lensBar.removeAllViews()
        if (options.size <= 1) {
            lensBar.visibility = View.GONE
            return
        }
        lensBar.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val padH = (12 * density).roundToInt()

        options.forEachIndexed { index, option ->
            val tv = TextView(this).apply {
                text = option.label
                textSize = 13f
                setPadding(padH, 0, padH, 0)
                setTextColor(if (index == activeIndex) Color.parseColor("#FFD54F") else Color.WHITE)
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    cameraController.selectLens(index)
                }
            }
            lensBar.addView(tv)
        }
    }

    override fun onZoomChanged(zoomRatio: Float) {
        txtZoomBadge.text = String.format(Locale.US, "%.1fx", zoomRatio)
        txtZoomBadge.visibility = View.VISIBLE
        txtZoomBadge.removeCallbacks(hideZoomBadgeRunnable)
        txtZoomBadge.postDelayed(hideZoomBadgeRunnable, 1200L)
    }

    override fun onExposureRangeReady(minEv: Int, maxEv: Int, currentEv: Int) {
        evMin = minEv
        evMax = maxEv
        evCurrent = currentEv
    }

    override fun onFlashAvailabilityChanged(available: Boolean) {
        btnFlash.visibility = if (available) View.VISIBLE else View.INVISIBLE
    }

    override fun onShutterFired() {
        shutterFlashView.alpha = 0.65f
        shutterFlashView.animate().alpha(0f).setDuration(90L).start()
    }

    override fun onJpegCaptured(bytes: ByteArray, jpegOrientation: Int, isFrontCamera: Boolean) {
        photoSaver.saveJpeg(
            jpegBytes = bytes,
            rotationDegrees = jpegOrientation,
            mirrorHorizontal = isFrontCamera,
            onSaved = { uri, thumb ->
                runOnUiThread {
                    lastPhotoUri = uri
                    if (thumb != null) {
                        imgThumbnail.setImageBitmap(thumb)
                    }
                }
            },
            onError = { err ->
                runOnUiThread {
                    Toast.makeText(this, "Lỗi lưu ảnh: ${err.message}", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    override fun onError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
