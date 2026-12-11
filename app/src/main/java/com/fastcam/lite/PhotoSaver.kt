package com.fastcam.lite

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Lưu ảnh JPEG qua MediaStore (Android 10+) trên luồng nền riêng.
 * - Khi tỷ lệ 3:4 và không dùng LUT: lưu thẳng byte gốc từ cảm biến (tốc độ tối đa).
 * - Khi chọn 1:1 hoặc có LUT: xử lý crop + áp 3D LUT trên luồng nền (không làm khựng preview 60fps).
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
        aspectMode: AspectMode,
        lutData: LutData?,
        onSaved: (Uri, Bitmap?) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        executor.execute {
            try {
                val needsProcessing = (aspectMode == AspectMode.RATIO_1_1) || (lutData != null)
                if (!needsProcessing) {
                    val uri = writeToMediaStore(jpegBytes)
                    val thumb = decodeThumbnail(jpegBytes, rotationDegrees, mirrorHorizontal)
                    onSaved(uri, thumb)
                } else {
                    val processed = processBitmap(jpegBytes, rotationDegrees, mirrorHorizontal, aspectMode, lutData)
                    val outBytes = ByteArrayOutputStream(jpegBytes.size).use { baos ->
                        processed.compress(Bitmap.CompressFormat.JPEG, 95, baos)
                        baos.toByteArray()
                    }
                    val uri = writeToMediaStore(outBytes)
                    val thumb = createSmallThumbnail(processed)
                    processed.recycle()
                    onSaved(uri, thumb)
                }
            } catch (t: Throwable) {
                onError(t)
            }
        }
    }

    private fun processBitmap(
        jpegBytes: ByteArray,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        aspectMode: AspectMode,
        lutData: LutData?
    ): Bitmap {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
            ?: throw IllegalStateException("Không decode được ảnh JPEG")

        if (rotationDegrees != 0 || mirrorHorizontal) {
            val matrix = Matrix().apply {
                if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
                if (mirrorHorizontal) postScale(-1f, 1f)
            }
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
            if (rotated !== bmp) bmp.recycle()
            bmp = rotated
        }

        if (aspectMode == AspectMode.RATIO_1_1 && bmp.width != bmp.height) {
            val side = minOf(bmp.width, bmp.height)
            val x = (bmp.width - side) / 2
            val y = (bmp.height - side) / 2
            val cropped = Bitmap.createBitmap(bmp, x, y, side, side)
            if (cropped !== bmp) bmp.recycle()
            bmp = cropped
        }

        if (!bmp.isMutable) {
            val mutable = bmp.copy(Bitmap.Config.ARGB_8888, true)
            bmp.recycle()
            bmp = mutable
        }

        if (lutData != null) {
            apply3dLutInPlace(bmp, lutData)
        }
        return bmp
    }

    /**
     * Áp dụng 3D LUT với nội suy tam tuyến tính (trilinear) trực tiếp trên mảng IntArray
     * để tránh cấp phát rác (zero GC overhead) trên luồng nền.
     */
    private fun apply3dLutInPlace(bitmap: Bitmap, lut: LutData) {
        val w = bitmap.width
        val h = bitmap.height
        val size = lut.size
        val maxIdx = size - 1
        val scale = maxIdx / 255f

        val lutBytes = ByteArray(size * size * size * 4)
        synchronized(lut.rgbaBuffer) {
            lut.rgbaBuffer.position(0)
            lut.rgbaBuffer.get(lutBytes)
            lut.rgbaBuffer.position(0)
        }

        val row = IntArray(w)
        val sizeSq = size * size

        for (y in 0 until h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val p = row[x]
                val rF = ((p shr 16) and 0xFF) * scale
                val gF = ((p shr 8) and 0xFF) * scale
                val bF = (p and 0xFF) * scale

                val r0 = rF.toInt().coerceIn(0, maxIdx)
                val g0 = gF.toInt().coerceIn(0, maxIdx)
                val b0 = bF.toInt().coerceIn(0, maxIdx)
                val r1 = if (r0 < maxIdx) r0 + 1 else maxIdx
                val g1 = if (g0 < maxIdx) g0 + 1 else maxIdx
                val b1 = if (b0 < maxIdx) b0 + 1 else maxIdx

                val dr = rF - r0
                val dg = gF - g0
                val db = bF - b0

                val i000 = (r0 + g0 * size + b0 * sizeSq) shl 2
                val i100 = (r1 + g0 * size + b0 * sizeSq) shl 2
                val i010 = (r0 + g1 * size + b0 * sizeSq) shl 2
                val i110 = (r1 + g1 * size + b0 * sizeSq) shl 2
                val i001 = (r0 + g0 * size + b1 * sizeSq) shl 2
                val i101 = (r1 + g0 * size + b1 * sizeSq) shl 2
                val i011 = (r0 + g1 * size + b1 * sizeSq) shl 2
                val i111 = (r1 + g1 * size + b1 * sizeSq) shl 2

                val outR = trilinear(lutBytes, i000, i100, i010, i110, i001, i101, i011, i111, 0, dr, dg, db)
                val outG = trilinear(lutBytes, i000, i100, i010, i110, i001, i101, i011, i111, 1, dr, dg, db)
                val outB = trilinear(lutBytes, i000, i100, i010, i110, i001, i101, i011, i111, 2, dr, dg, db)

                row[x] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
            bitmap.setPixels(row, 0, w, 0, y, w, 1)
        }
    }

    private fun trilinear(
        lut: ByteArray,
        i000: Int, i100: Int, i010: Int, i110: Int,
        i001: Int, i101: Int, i011: Int, i111: Int,
        channel: Int,
        dr: Float, dg: Float, db: Float
    ): Int {
        val c000 = lut[i000 + channel].toInt() and 0xFF
        val c100 = lut[i100 + channel].toInt() and 0xFF
        val c010 = lut[i010 + channel].toInt() and 0xFF
        val c110 = lut[i110 + channel].toInt() and 0xFF
        val c001 = lut[i001 + channel].toInt() and 0xFF
        val c101 = lut[i101 + channel].toInt() and 0xFF
        val c011 = lut[i011 + channel].toInt() and 0xFF
        val c111 = lut[i111 + channel].toInt() and 0xFF

        val c00 = c000 + (c100 - c000) * dr
        val c10 = c010 + (c110 - c010) * dr
        val c01 = c001 + (c101 - c001) * dr
        val c11 = c011 + (c111 - c011) * dr

        val c0 = c00 + (c10 - c00) * dg
        val c1 = c01 + (c11 - c01) * dg
        return (c0 + (c1 - c0) * db).toInt().coerceIn(0, 255)
    }

    private fun writeToMediaStore(jpegBytes: ByteArray): Uri {
        val fileName = "IMG_${dateFormat.format(Date())}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/FastCam")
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
            inPreferredConfig = Bitmap.Config.RGB_565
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

    private fun createSmallThumbnail(src: Bitmap): Bitmap {
        val maxDim = maxOf(src.width, src.height)
        val scale = 160f / maxDim.coerceAtLeast(1)
        val tw = (src.width * scale).toInt().coerceAtLeast(1)
        val th = (src.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, tw, th, true)
    }

    fun shutdown() {
        executor.shutdown()
    }
}
