package com.fastcam.lite

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Lưu ảnh JPEG qua MediaStore (Android 10+) trên luồng nền riêng,
 * đồng thời tạo thumbnail nhỏ ngay từ mảng byte trong RAM để UI hiển thị tức thì.
 */
class PhotoSaver(private val contentResolver: ContentResolver) {

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PhotoSaverBg").apply {
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    private val dateFormat = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    fun saveJpeg(
        jpegBytes: ByteArray,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        onSaved: (Uri, Bitmap?) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        executor.execute {
            try {
                val uri = writeToMediaStore(jpegBytes)
                val thumb = decodeThumbnail(jpegBytes, rotationDegrees, mirrorHorizontal)
                onSaved(uri, thumb)
            } catch (t: Throwable) {
                onError(t)
            }
        }
    }

    private fun writeToMediaStore(jpegBytes: ByteArray): Uri {
        val fileName = "IMG_${dateFormat.format(Date())}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_DCIM}/FastCam"
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Không thể tạo mục MediaStore mới")

        try {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(jpegBytes)
            } ?: throw IllegalStateException("Không mở được OutputStream cho $uri")

            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        } catch (t: Throwable) {
            contentResolver.delete(uri, null, null)
            throw t
        }
        return uri
    }

    private fun decodeThumbnail(
        jpegBytes: ByteArray,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val target = 160
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= target && bounds.outHeight / (sample * 2) >= target) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565 // Giảm 50% RAM cho thumbnail
        }
        val raw = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts) ?: return null

        if (rotationDegrees == 0 && !mirrorHorizontal) return raw

        val matrix = Matrix().apply {
            if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
            if (mirrorHorizontal) postScale(-1f, 1f)
        }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, false)
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    fun shutdown() {
        executor.shutdown()
    }
}
