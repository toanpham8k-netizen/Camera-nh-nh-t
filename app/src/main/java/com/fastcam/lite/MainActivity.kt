package com.fastcam.lite

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Outline
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
 * Activity chính kế thừa trực tiếp android.app.Activity (0 thư viện ngoài):
 * - Góc siêu rộng 0.5x + 1x + 2x + pinch-to-zoom.
 * - Thêm & áp 3D LUT (.cube) real-time 60fps bằng OpenGL ES 3.0 cho cả ảnh và video.
 * - Chế độ Chụp ảnh & Quay phim (hỗ trợ LUT trực tiếp khi quay).
 * - Lưới 3x3 và điều chỉnh tỷ lệ 3:4 / 1:1.
 */
class MainActivity : Activity(), CameraController.Listener {

    private companion object {
        const val REQ_CAMERA = 100
        const val REQ_AUDIO = 101
        const val REQ_PICK_LUT = 102
        const val PREFS_NAME = "fastcam_prefs"
        const val KEY_GRID = "grid_enabled"
        const val KEY_ASPECT = "aspect_mode"
        const val KEY_ACTIVE_LUT = "active_lut_id"
    }

    private enum class CaptureMode { PHOTO, VIDEO }

    private lateinit var prefs: SharedPreferences
    private lateinit var cameraController: CameraController
    private lateinit var glRenderer: GlCameraRenderer
    private lateinit var lutManager: LutManager
    private lateinit var photoSaver: PhotoSaver
    private lateinit var videoRecorder: VideoRecorder

    private lateinit var surfaceView: AutoFitSurfaceView
    private lateinit var focusOverlay: FocusOverlayView
    private lateinit var shutterFlashView: View
    private lateinit var btnFlash: ImageButton
    private lateinit var btnAspect: TextView
    private lateinit var btnGrid: ImageButton
    private lateinit var btnLutToggle: ImageButton
    private lateinit var txtZoomBadge: TextView
    private lateinit var txtRecTimer: TextView
    private lateinit var lutScrollView: View
    private lateinit var lutBar: LinearLayout
    private lateinit var lensBar: LinearLayout
    private lateinit var modeBar: View
    private lateinit var btnModePhoto: TextView
    private lateinit var btnModeVideo: TextView
    private lateinit var imgThumbnail: ImageView
    private lateinit var btnShutter: View
    private lateinit var btnSwitchCamera: ImageButton
    private lateinit var permissionContainer: View

    private val uiHandler = Handler(Looper.getMainLooper())
    private var orientationListener: OrientationEventListener? = null

    private var lastMediaUri: Uri? = null
    private var lastMediaMime: String = "image/jpeg"

    private var captureMode = CaptureMode.PHOTO
    private var aspectMode = AspectMode.RATIO_3_4
    private var gridEnabled = false
    private var lutBarVisible = false
    private var activeLutId = LutManager.ID_NONE
    private var activeLutData: LutData? = null
    private var pendingStartRecordingAfterAudioPerm = false

    // Đếm thời gian quay phim
    private var recordStartElapsedMs = 0L
    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (!videoRecorder.isRecording) return
            val sec = ((SystemClock.elapsedRealtime() - recordStartElapsedMs) / 1000L).toInt()
            val mm = sec / 60
            val ss = sec % 60
            txtRecTimer.text = String.format(Locale.US, "● %02d:%02d", mm, ss)
            uiHandler.postDelayed(this, 500L)
        }
    }

    // Trạng thái điều chỉnh EV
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

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        gridEnabled = prefs.getBoolean(KEY_GRID, false)
        aspectMode = if (prefs.getString(KEY_ASPECT, "3:4") == "1:1") {
            AspectMode.RATIO_1_1
        } else {
            AspectMode.RATIO_3_4
        }
        activeLutId = prefs.getString(KEY_ACTIVE_LUT, LutManager.ID_NONE) ?: LutManager.ID_NONE

        lutManager = LutManager(this)
        photoSaver = PhotoSaver(contentResolver)
        videoRecorder = VideoRecorder(this)
        cameraController = CameraController(this, this)
        glRenderer = GlCameraRenderer { cameraInputSurface ->
            cameraController.setPreviewSurface(cameraInputSurface)
        }
        glRenderer.start()
        glRenderer.setAspectMode(aspectMode)
        if (activeLutId != LutManager.ID_NONE) {
            restoreSavedLutAsync()
        }

        // Mở phần cứng camera NGAY LẬP TỨC song song với việc dựng giao diện
        if (hasCameraPermission()) {
            cameraController.openCamera()
        }

        setContentView(R.layout.activity_main)
        bindViews()
        setupSurface()
        setupGestures()
        setupOrientationListener()
        refreshLutBar()
        updateModeUi()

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
        btnAspect = findViewById(R.id.btnAspect)
        btnGrid = findViewById(R.id.btnGrid)
        btnLutToggle = findViewById(R.id.btnLutToggle)
        txtZoomBadge = findViewById(R.id.txtZoomBadge)
        txtRecTimer = findViewById(R.id.txtRecTimer)
        lutScrollView = findViewById(R.id.lutScrollView)
        lutBar = findViewById(R.id.lutBar)
        lensBar = findViewById(R.id.lensBar)
        modeBar = findViewById(R.id.modeBar)
        btnModePhoto = findViewById(R.id.btnModePhoto)
        btnModeVideo = findViewById(R.id.btnModeVideo)
        imgThumbnail = findViewById(R.id.imgThumbnail)
        btnShutter = findViewById(R.id.btnShutter)
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera)
        permissionContainer = findViewById(R.id.permissionContainer)

        imgThumbnail.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        imgThumbnail.clipToOutline = true

        // Khởi tạo trạng thái tỷ lệ & lưới 3x3 đã lưu
        surfaceView.setTargetAspectRatio(aspectMode.ratioPortrait)
        btnAspect.text = aspectMode.label
        focusOverlay.setGridEnabled(gridEnabled)
        updateGridIconState()
        updateLutIconState()

        // Đồng bộ vùng lưới 3x3 theo đúng khung SurfaceView khi thay đổi kích thước (3:4 <-> 1:1)
        surfaceView.addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
            focusOverlay.setGridBounds(left, top, right, bottom)
        }

        btnShutter.setOnClickListener {
            onShutterClicked()
        }

        btnSwitchCamera.setOnClickListener {
            if (videoRecorder.isRecording) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            focusOverlay.hideImmediate()
            cameraController.switchCamera()
        }

        btnFlash.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            updateFlashIcon(cameraController.cycleFlash())
        }

        btnAspect.setOnClickListener {
            if (videoRecorder.isRecording) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            aspectMode = aspectMode.next()
            prefs.edit().putString(KEY_ASPECT, aspectMode.label).apply()
            btnAspect.text = aspectMode.label
            surfaceView.setTargetAspectRatio(aspectMode.ratioPortrait)
            glRenderer.setAspectMode(aspectMode)
        }

        btnGrid.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            gridEnabled = !gridEnabled
            prefs.edit().putBoolean(KEY_GRID, gridEnabled).apply()
            focusOverlay.setGridEnabled(gridEnabled)
            updateGridIconState()
        }

        btnLutToggle.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            lutBarVisible = !lutBarVisible
            lutScrollView.visibility = if (lutBarVisible) View.VISIBLE else View.GONE
            updateLutIconState()
        }

        btnModePhoto.setOnClickListener {
            if (videoRecorder.isRecording || captureMode == CaptureMode.PHOTO) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            captureMode = CaptureMode.PHOTO
            updateModeUi()
        }

        btnModeVideo.setOnClickListener {
            if (videoRecorder.isRecording || captureMode == CaptureMode.VIDEO) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            captureMode = CaptureMode.VIDEO
            updateModeUi()
        }

        imgThumbnail.setOnClickListener {
            openLastMediaInGallery()
        }

        findViewById<Button>(R.id.btnGrantPermission).setOnClickListener {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }

        updateFlashIcon(cameraController.flashMode)
    }

    private fun setupSurface() {
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                glRenderer.setPreviewSurface(holder.surface, surfaceView.width, surfaceView.height)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                glRenderer.setPreviewSurface(holder.surface, width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                glRenderer.setPreviewSurface(null, 0, 0)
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
                val dy = dragStartY - event.y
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

    // --- LUT UI & Import ---

    private fun refreshLutBar() {
        lutBar.removeAllViews()
        val density = resources.displayMetrics.density
        val padH = (12 * density).roundToInt()
        val marginEnd = (8 * density).roundToInt()

        val items = lutManager.listLuts()
        for (item in items) {
            val isSelected = item.id == activeLutId
            val chip = TextView(this).apply {
                text = item.name
                textSize = 12f
                setPadding(padH, 0, padH, 0)
                gravity = android.view.Gravity.CENTER
                setTextColor(if (isSelected) Color.BLACK else Color.WHITE)
                setBackgroundColor(if (isSelected) Color.parseColor("#FFD54F") else Color.parseColor("#66000000"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                ).apply { this.marginEnd = marginEnd }

                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    selectLut(item)
                }
                if (!item.isBuiltIn) {
                    setOnLongClickListener {
                        if (lutManager.deleteLut(item)) {
                            if (activeLutId == item.id) {
                                activeLutId = LutManager.ID_NONE
                                activeLutData = null
                                prefs.edit().putString(KEY_ACTIVE_LUT, LutManager.ID_NONE).apply()
                                glRenderer.setLut(null)
                            }
                            refreshLutBar()
                            updateLutIconState()
                            Toast.makeText(this@MainActivity, "Đã xóa LUT ${item.name}", Toast.LENGTH_SHORT).show()
                        }
                        true
                    }
                }
            }
            lutBar.addView(chip)
        }

        // Nút "+ LUT" để chọn file .cube từ máy
        val addBtn = TextView(this).apply {
            text = getString(R.string.lut_add)
            textSize = 12f
            setPadding(padH, 0, padH, 0)
            gravity = android.view.Gravity.CENTER
            setTextColor(Color.parseColor("#FFD54F"))
            setBackgroundColor(Color.parseColor("#88000000"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener {
                openCubeFilePicker()
            }
        }
        lutBar.addView(addBtn)
    }

    private fun restoreSavedLutAsync() {
        val savedId = activeLutId
        Thread({
            val item = lutManager.listLuts().firstOrNull { it.id == savedId }
            val loaded = if (item != null) {
                try {
                    lutManager.loadLut(item)
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
            if (loaded != null) {
                activeLutData = loaded
                glRenderer.setLut(loaded)
            } else {
                activeLutId = LutManager.ID_NONE
                activeLutData = null
                prefs.edit().putString(KEY_ACTIVE_LUT, LutManager.ID_NONE).apply()
                glRenderer.setLut(null)
                runOnUiThread {
                    refreshLutBar()
                    updateLutIconState()
                }
            }
        }, "LutRestoreBg").start()
    }

    private fun selectLut(item: LutItem) {
        activeLutId = item.id
        prefs.edit().putString(KEY_ACTIVE_LUT, item.id).apply()
        Thread({
            val loaded = try {
                lutManager.loadLut(item)
            } catch (t: Throwable) {
                runOnUiThread {
                    Toast.makeText(this, "Lỗi đọc LUT: ${t.message}", Toast.LENGTH_SHORT).show()
                }
                null
            }
            activeLutData = loaded
            glRenderer.setLut(loaded)
            runOnUiThread {
                refreshLutBar()
                updateLutIconState()
            }
        }, "LutLoadBg").start()
    }

    private fun openCubeFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_LUT)
        } catch (_: Exception) {
            Toast.makeText(this, "Không mở được trình chọn tệp", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_LUT && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            Thread {
                try {
                    val imported = lutManager.importCubeFile(uri)
                    runOnUiThread {
                        Toast.makeText(this, "Đã thêm LUT: ${imported.name}", Toast.LENGTH_SHORT).show()
                        selectLut(imported)
                    }
                } catch (t: Throwable) {
                    runOnUiThread {
                        Toast.makeText(this, "File .cube không hợp lệ: ${t.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }
    }

    // --- Chụp ảnh & Quay phim ---

    private fun onShutterClicked() {
        if (captureMode == CaptureMode.PHOTO) {
            triggerPhotoCapture()
        } else {
            if (videoRecorder.isRecording) {
                stopVideoRecording()
            } else {
                if (hasAudioPermission()) {
                    startVideoRecording(withAudio = true)
                } else {
                    pendingStartRecordingAfterAudioPerm = true
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
                }
            }
        }
    }

    private fun triggerPhotoCapture() {
        btnShutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        btnShutter.animate().scaleX(0.9f).scaleY(0.9f).setDuration(60).withEndAction {
            btnShutter.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
        }.start()
        cameraController.capturePhoto()
    }

    private fun startVideoRecording(withAudio: Boolean) {
        try {
            val session = videoRecorder.start(aspectMode, withAudio)
            glRenderer.startVideoRecordingSurface(session.inputSurface, session.width, session.height)
            cameraController.setVideoRecordingMode(true)

            recordStartElapsedMs = SystemClock.elapsedRealtime()
            txtRecTimer.text = "● 00:00"
            txtRecTimer.visibility = View.VISIBLE
            uiHandler.post(recTimerRunnable)
            updateModeUi()
            btnShutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        } catch (t: Throwable) {
            Toast.makeText(this, "Không thể quay phim: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopVideoRecording() {
        uiHandler.removeCallbacks(recTimerRunnable)
        txtRecTimer.visibility = View.GONE
        cameraController.setVideoRecordingMode(false)
        glRenderer.stopVideoRecordingSurface()

        val (uri, thumb) = videoRecorder.stop()
        updateModeUi()
        btnShutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)

        if (uri != null) {
            lastMediaUri = uri
            lastMediaMime = "video/mp4"
            if (thumb != null) {
                imgThumbnail.setImageBitmap(thumb)
            }
        }
    }

    private fun updateModeUi() {
        val recording = videoRecorder.isRecording
        modeBar.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        btnAspect.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        btnSwitchCamera.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        imgThumbnail.visibility = if (recording) View.INVISIBLE else View.VISIBLE

        if (captureMode == CaptureMode.PHOTO) {
            btnModePhoto.setTextColor(Color.parseColor("#FFD54F"))
            btnModeVideo.setTextColor(Color.parseColor("#AAFFFFFF"))
            btnShutter.setBackgroundResource(R.drawable.bg_shutter)
        } else {
            btnModePhoto.setTextColor(Color.parseColor("#AAFFFFFF"))
            btnModeVideo.setTextColor(Color.parseColor("#FFD54F"))
            btnShutter.setBackgroundResource(
                if (recording) R.drawable.bg_shutter_recording else R.drawable.bg_shutter_video
            )
        }
    }

    private fun updateGridIconState() {
        btnGrid.setColorFilter(if (gridEnabled) Color.parseColor("#FFD54F") else Color.WHITE)
    }

    private fun updateLutIconState() {
        val active = activeLutId != LutManager.ID_NONE || lutBarVisible
        btnLutToggle.setColorFilter(if (active) Color.parseColor("#FFD54F") else Color.WHITE)
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
        val surface = surfaceView.holder.surface
        if (surface != null && surface.isValid && surfaceView.width > 0 && surfaceView.height > 0) {
            glRenderer.setPreviewSurface(surface, surfaceView.width, surfaceView.height)
        }
        if (hasCameraPermission()) {
            permissionContainer.visibility = View.GONE
            cameraController.openCamera()
        }
    }

    override fun onPause() {
        if (videoRecorder.isRecording) {
            stopVideoRecording()
        }
        orientationListener?.disable()
        cameraController.closeCamera()
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        glRenderer.release()
        cameraController.stopThread()
        photoSaver.shutdown()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            onShutterClicked()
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
        } else if (requestCode == REQ_AUDIO && pendingStartRecordingAfterAudioPerm) {
            pendingStartRecordingAfterAudioPerm = false
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            startVideoRecording(withAudio = granted)
        }
    }

    private fun openLastMediaInGallery() {
        val uri = lastMediaUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, lastMediaMime)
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

    private fun hasAudioPermission(): Boolean {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    // --- CameraController.Listener ---

    override fun onPreviewSizeReady(width: Int, height: Int) {
        glRenderer.setCameraBufferSize(width, height)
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
                    if (videoRecorder.isRecording && option.isSeparateCamera) return@setOnClickListener
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    cameraController.selectLens(index)
                }
            }
            lensBar.addView(tv)
        }
    }

    override fun onZoomChanged(zoomRatio: Float) {
        if (videoRecorder.isRecording) return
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
        val currentAspect = aspectMode
        val currentLut = activeLutData
        photoSaver.saveJpeg(
            jpegBytes = bytes,
            rotationDegrees = jpegOrientation,
            mirrorHorizontal = isFrontCamera,
            aspectMode = currentAspect,
            lutData = currentLut,
            onSaved = { uri, thumb ->
                runOnUiThread {
                    lastMediaUri = uri
                    lastMediaMime = "image/jpeg"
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
