package com.fastcam.lite

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow
import kotlin.math.roundToInt

data class LutData(
    val id: String,
    val name: String,
    val size: Int,
    val rgbaBuffer: ByteBuffer, // size * size * size * 4 bytes (R, G, B, 255)
    val isBuiltIn: Boolean = false
)

data class LutItem(
    val id: String,
    val name: String,
    val isBuiltIn: Boolean,
    val file: File? = null
)

/**
 * Đọc chuẩn file 3D LUT (.cube) và quản lý thư mục LUT nội bộ.
 * Không dùng thư viện ngoài, xuất trực tiếp ByteBuffer RGBA8 cho OpenGL ES 3.0 GL_TEXTURE_3D.
 */
class LutManager(private val context: Context) {

    companion object {
        const val ID_NONE = "none"
        const val ID_BUILTIN_FILM = "builtin_film"
        const val ID_BUILTIN_BW = "builtin_bw"
    }

    private val lutDir: File = File(context.filesDir, "luts").apply {
        if (!exists()) mkdirs()
    }

    fun listLuts(): List<LutItem> {
        val result = mutableListOf(
            LutItem(ID_NONE, "Gốc", isBuiltIn = true),
            LutItem(ID_BUILTIN_FILM, "Film", isBuiltIn = true),
            LutItem(ID_BUILTIN_BW, "B&W", isBuiltIn = true)
        )
        val userFiles = lutDir.listFiles { f ->
            f.isFile && f.name.endsWith(".cube", ignoreCase = true)
        }?.sortedBy { it.name.lowercase() } ?: emptyList()

        for (file in userFiles) {
            val cleanName = file.nameWithoutExtension.take(14)
            result.add(LutItem("file_${file.name}", cleanName, isBuiltIn = false, file = file))
        }
        return result
    }

    fun importCubeFile(uri: Uri): LutItem {
        val displayName = queryDisplayName(uri) ?: "LUT_${System.currentTimeMillis()}.cube"
        val safeName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val finalName = if (safeName.endsWith(".cube", ignoreCase = true)) safeName else "$safeName.cube"
        val dest = File(lutDir, finalName)

        // Kiểm tra tính hợp lệ trước khi lưu
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { out -> input.copyTo(out) }
        } ?: throw IllegalStateException("Không đọc được file LUT")

        try {
            dest.inputStream().use { parseCubeStream(it, "file_${dest.name}", dest.nameWithoutExtension) }
        } catch (t: Throwable) {
            dest.delete()
            throw t
        }
        return LutItem("file_${dest.name}", dest.nameWithoutExtension.take(14), isBuiltIn = false, file = dest)
    }

    fun deleteLut(item: LutItem): Boolean {
        if (item.isBuiltIn) return false
        return item.file?.delete() == true
    }

    fun loadLut(item: LutItem): LutData? {
        return when (item.id) {
            ID_NONE -> null
            ID_BUILTIN_FILM -> generateFilmLut()
            ID_BUILTIN_BW -> generateBwLut()
            else -> {
                val f = item.file ?: return null
                if (!f.exists()) return null
                f.inputStream().use { parseCubeStream(it, item.id, item.name) }
            }
        }
    }

    /**
     * Parse file Adobe .cube:
     * Thứ tự chuẩn trong .cube: R chạy nhanh nhất, sau đó G, cuối cùng B — khớp 100% với GL_TEXTURE_3D (x=R, y=G, z=B).
     */
    private fun parseCubeStream(stream: InputStream, id: String, name: String): LutData {
        var lutSize = 0
        val values = ArrayList<Float>(33 * 33 * 33 * 3)

        BufferedReader(InputStreamReader(stream)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val trimmed = line!!.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

                if (trimmed.startsWith("LUT_3D_SIZE", ignoreCase = true)) {
                    val parts = trimmed.split(Regex("\\s+"))
                    if (parts.size >= 2) {
                        lutSize = parts[1].toIntOrNull() ?: 0
                    }
                    continue
                }
                if (trimmed.startsWith("TITLE", ignoreCase = true) ||
                    trimmed.startsWith("DOMAIN_", ignoreCase = true) ||
                    trimmed.startsWith("LUT_1D_", ignoreCase = true)
                ) {
                    continue
                }

                val parts = trimmed.split(Regex("\\s+"))
                if (parts.size >= 3) {
                    val r = parts[0].toFloatOrNull() ?: continue
                    val g = parts[1].toFloatOrNull() ?: continue
                    val b = parts[2].toFloatOrNull() ?: continue
                    values.add(r)
                    values.add(g)
                    values.add(b)
                }
            }
        }

        if (lutSize < 2 || lutSize > 65) {
            throw IllegalArgumentException("Kích thước LUT_3D_SIZE không hợp lệ ($lutSize)")
        }
        val expectedTriplets = lutSize * lutSize * lutSize
        if (values.size < expectedTriplets * 3) {
            throw IllegalArgumentException("Dữ liệu file .cube bị thiếu (${values.size / 3}/$expectedTriplets)")
        }

        val buffer = ByteBuffer.allocateDirect(expectedTriplets * 4).order(ByteOrder.nativeOrder())
        var idx = 0
        for (i in 0 until expectedTriplets) {
            val r = (values[idx++].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
            val g = (values[idx++].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
            val b = (values[idx++].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
            buffer.put(r)
            buffer.put(g)
            buffer.put(b)
            buffer.put(255.toByte())
        }
        buffer.position(0)
        return LutData(id, name, lutSize, buffer, isBuiltIn = false)
    }

    private fun generateFilmLut(): LutData {
        val size = 17
        val buffer = ByteBuffer.allocateDirect(size * size * size * 4).order(ByteOrder.nativeOrder())
        val denom = (size - 1).toFloat()
        for (bIdx in 0 until size) {
            val b = bIdx / denom
            for (gIdx in 0 until size) {
                val g = gIdx / denom
                for (rIdx in 0 until size) {
                    val r = rIdx / denom
                    // Tông màu film ấm nhẹ, S-curve dịu, shadow hơi xanh rêu
                    val rOut = (smoothContrast(r) * 1.05f + 0.015f).coerceIn(0f, 1f)
                    val gOut = (smoothContrast(g) * 1.01f + 0.005f).coerceIn(0f, 1f)
                    val bOut = (smoothContrast(b) * 0.92f + 0.03f * (1f - b)).coerceIn(0f, 1f)
                    buffer.put((rOut * 255f).roundToInt().toByte())
                    buffer.put((gOut * 255f).roundToInt().toByte())
                    buffer.put((bOut * 255f).roundToInt().toByte())
                    buffer.put(255.toByte())
                }
            }
        }
        buffer.position(0)
        return LutData(ID_BUILTIN_FILM, "Film", size, buffer, isBuiltIn = true)
    }

    private fun generateBwLut(): LutData {
        val size = 17
        val buffer = ByteBuffer.allocateDirect(size * size * size * 4).order(ByteOrder.nativeOrder())
        val denom = (size - 1).toFloat()
        for (bIdx in 0 until size) {
            val b = bIdx / denom
            for (gIdx in 0 until size) {
                val g = gIdx / denom
                for (rIdx in 0 until size) {
                    val r = rIdx / denom
                    val lum = (0.299f * r + 0.587f * g + 0.114f * b).coerceIn(0f, 1f)
                    val contrasted = smoothContrast(lum.pow(1.06f))
                    val v = (contrasted * 255f).roundToInt().toByte()
                    buffer.put(v)
                    buffer.put(v)
                    buffer.put(v)
                    buffer.put(255.toByte())
                }
            }
        }
        buffer.position(0)
        return LutData(ID_BUILTIN_BW, "B&W", size, buffer, isBuiltIn = true)
    }

    private fun smoothContrast(v: Float): Float {
        // S-curve nhẹ tăng độ nổi khối
        val s = v * v * (3f - 2f * v)
        return (v * 0.72f + s * 0.28f).coerceIn(0f, 1f)
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
