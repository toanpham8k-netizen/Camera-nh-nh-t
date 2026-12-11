package com.fastcam.lite

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Quay phim H.264/AAC từ Surface của GlCameraRenderer (đã áp LUT & crop tỷ lệ 3:4 hoặc 1:1),
 * lưu trực tiếp vào DCIM/FastCam qua MediaStore (Android 10+).
 */
class VideoRecorder(private val context: Context) {

    data class PreparedSession(
        val inputSurface: Surface,
        val width: Int,
        val height: Int
    )

    private val contentResolver: ContentResolver = context.contentResolver
    private val dateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private var recorder: MediaRecorder? = null
    private var currentUri: Uri? = null
    private var currentPfd: ParcelFileDescriptor? = null

    var isRecording: Boolean = false
        private set

    fun start(aspectMode: AspectMode, withAudio: Boolean): PreparedSession {
        val width = 1080
        val height = if (aspectMode == AspectMode.RATIO_1_1) 1080 else 1440

        val fileName = "VID_${dateFormat.format(Date())}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/FastCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Không tạo được file video trong MediaStore")
        val pfd = contentResolver.openFileDescriptor(uri, "rw")
            ?: throw IllegalStateException("Không mở được FileDescriptor cho video")

        currentUri = uri
        currentPfd = pfd

        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        try {
            if (withAudio) {
                mr.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            }
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setOutputFile(pfd.fileDescriptor)
            mr.setVideoEncodingBitRate(14_000_000) // 14 Mbps sắc nét
            mr.setVideoFrameRate(30)
            mr.setVideoSize(width, height)
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (withAudio) {
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioEncodingBitRate(128_000)
                mr.setAudioSamplingRate(44_100)
            }
            mr.prepare()
            val surface = mr.surface
            mr.start()
            recorder = mr
            isRecording = true
            return PreparedSession(surface, width, height)
        } catch (t: Throwable) {
            mr.release()
            cleanupFailedRecording()
            throw t
        }
    }

    fun stop(): Pair<Uri?, Bitmap?> {
        val mr = recorder
        val uri = currentUri
        val pfd = currentPfd
        recorder = null
        currentUri = null
        currentPfd = null
        isRecording = false

        var success = false
        if (mr != null) {
            try {
                mr.stop()
                success = true
            } catch (_: Throwable) {
            } finally {
                mr.release()
            }
        }
        try {
            pfd?.close()
        } catch (_: Throwable) {
        }

        if (uri == null) return Pair(null, null)

        if (!success) {
            try {
                contentResolver.delete(uri, null, null)
            } catch (_: Throwable) {
            }
            return Pair(null, null)
        }

        val doneValues = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        try {
            contentResolver.update(uri, doneValues, null, null)
        } catch (_: Throwable) {
        }

        val thumb = try {
            contentResolver.loadThumbnail(uri, Size(160, 160), null)
        } catch (_: Throwable) {
            null
        }
        return Pair(uri, thumb)
    }

    private fun cleanupFailedRecording() {
        try {
            currentPfd?.close()
        } catch (_: Throwable) {
        }
        currentPfd = null
        currentUri?.let {
            try {
                contentResolver.delete(it, null, null)
            } catch (_: Throwable) {
            }
        }
        currentUri = null
        isRecording = false
    }
}
