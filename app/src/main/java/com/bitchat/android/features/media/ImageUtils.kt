package com.bitchat.android.features.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.SecureRandom

object ImageUtils {
    const val MAX_MESH_IMAGE_BYTES = 56 * 1024
    const val MAX_MESH_INPUT_BYTES = 10L * 1024L * 1024L
    private val MESH_EDGE_STEPS = intArrayOf(512, 384, 256)
    private val MESH_QUALITY_STEPS = intArrayOf(82, 72, 62, 52, 42)
    private val secureRandom = SecureRandom()

    /**
     * Prepares a picked image for 1-to-1 offline mesh delivery: enforces the 10 MB raw input cap,
     * normalizes EXIF orientation, strips all metadata via fresh JPEG compression, scales/compresses
     * to fit within [maxBytes] (56 KB default), and writes a generic filename under `images/outgoing/`.
     */
    fun downscaleForMesh(context: Context, uri: Uri, maxBytes: Int = MAX_MESH_IMAGE_BYTES): String? {
        return try {
            val resolver = context.contentResolver
            val declaredSize = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
            }.getOrNull()
            if (declaredSize != null && declaredSize > MAX_MESH_INPUT_BYTES) {
                return null
            }
            val rawBytes = resolver.openInputStream(uri)?.use { stream ->
                readBounded(stream, MAX_MESH_INPUT_BYTES)
            } ?: return null
            val jpegBytes = stripAndScale(rawBytes, maxBytes) ?: return null
            val dir = File(context.filesDir, "images/outgoing").apply { mkdirs() }
            val rand4 = "%04x".format(secureRandom.nextInt(0x10000))
            val outFile = File(dir, "img_${System.currentTimeMillis()}_$rand4.jpg")
            try {
                FileOutputStream(outFile).use { fos ->
                    fos.write(jpegBytes)
                }
            } catch (e: Exception) {
                runCatching { outFile.delete() }
                throw e
            }
            outFile.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    fun stripAndScale(rawBytes: ByteArray, maxBytes: Int = MAX_MESH_IMAGE_BYTES): ByteArray? {
        if (rawBytes.isEmpty() || rawBytes.size.toLong() > MAX_MESH_INPUT_BYTES) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val maxEdge = MESH_EDGE_STEPS.first()
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(
            rawBytes,
            0,
            rawBytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return null

        val exifRotation = try {
            val exif = ExifInterface(ByteArrayInputStream(rawBytes))
            orientationToDegrees(
                exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            )
        } catch (_: Exception) {
            0
        }
        val upright = if (exifRotation != 0) rotateBitmap(decoded, exifRotation) else decoded
        return try {
            compressBitmapToBudget(upright, maxBytes)
        } finally {
            runCatching { upright.recycle() }
        }
    }

    fun compressBitmapToBudget(bitmap: Bitmap, maxBytes: Int = MAX_MESH_IMAGE_BYTES): ByteArray? =
        compressBitmapToBudget(bitmap, maxBytes) { bmp, quality ->
            ByteArrayOutputStream().use { baos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                baos.toByteArray()
            }
        }

    internal fun compressBitmapToBudget(
        bitmap: Bitmap,
        maxBytes: Int,
        encodeJpeg: (Bitmap, Int) -> ByteArray
    ): ByteArray? {
        if (maxBytes <= 0 || bitmap.width <= 0 || bitmap.height <= 0) return null
        for (edge in MESH_EDGE_STEPS) {
            val longest = maxOf(bitmap.width, bitmap.height)
            val scaled = if (longest <= edge) {
                bitmap
            } else {
                val ratio = edge.toFloat() / longest.toFloat()
                val targetW = (bitmap.width * ratio).toInt().coerceAtLeast(1)
                val targetH = (bitmap.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            }
            try {
                for (quality in MESH_QUALITY_STEPS) {
                    val bytes = encodeJpeg(scaled, quality)
                    if (bytes.isNotEmpty() && bytes.size <= maxBytes) {
                        return bytes
                    }
                }
            } finally {
                if (scaled !== bitmap) {
                    runCatching { scaled.recycle() }
                }
            }
        }
        return null
    }

    private fun readBounded(stream: InputStream, maxBytes: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }
    fun downscaleAndSaveToAppFiles(context: Context, uri: Uri, maxDim: Int = 512, quality: Int = 85): String? {
        return try {
            val resolver = context.contentResolver
            val exifRotation = resolver.openInputStream(uri)?.use { getRotationDegreesFromExif(it) } ?: 0

            // Reopen for decode as the previous stream is consumed
            val input = resolver.openInputStream(uri) ?: return null
            val original = BitmapFactory.decodeStream(input)
            input.close()
            original ?: return null

            val oriented = if (exifRotation != 0) rotateBitmap(original, exifRotation) else original

            val w = oriented.width
            val h = oriented.height
            val scale = (maxOf(w, h).toFloat() / maxDim.toFloat()).coerceAtLeast(1f)
            val newW = (w / scale).toInt().coerceAtLeast(1)
            val newH = (h / scale).toInt().coerceAtLeast(1)
            val scaled = if (scale > 1f) Bitmap.createScaledBitmap(oriented, newW, newH, true) else oriented
            val dir = File(context.filesDir, "images/outgoing").apply { mkdirs() }
            val outFile = File(dir, "img_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, fos)
            }
            try { if (oriented !== original) original.recycle() } catch (_: Exception) {}
            try { if (scaled !== oriented) oriented.recycle() } catch (_: Exception) {}
            outFile.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    fun downscalePathAndSaveToAppFiles(context: Context, path: String, maxDim: Int = 512, quality: Int = 85): String? {
        return try {
            val original = BitmapFactory.decodeFile(path) ?: return null
            val exifRotation = getRotationDegreesFromExif(path)
            val oriented = if (exifRotation != 0) rotateBitmap(original, exifRotation) else original

            val w = oriented.width
            val h = oriented.height
            val scale = (maxOf(w, h).toFloat() / maxDim.toFloat()).coerceAtLeast(1f)
            val newW = (w / scale).toInt().coerceAtLeast(1)
            val newH = (h / scale).toInt().coerceAtLeast(1)
            val scaled = if (scale > 1f) Bitmap.createScaledBitmap(oriented, newW, newH, true) else oriented
            val dir = File(context.filesDir, "images/outgoing").apply { mkdirs() }
            val outFile = File(dir, "img_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, fos)
            }
            try { if (oriented !== original) original.recycle() } catch (_: Exception) {}
            try { if (scaled !== oriented) oriented.recycle() } catch (_: Exception) {}
            outFile.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    fun loadBitmapWithExifOrientation(path: String): Bitmap? {
        return try {
            val base = BitmapFactory.decodeFile(path) ?: return null
            val rotation = getRotationDegreesFromExif(path)
            if (rotation != 0) rotateBitmap(base, rotation) else base
        } catch (_: Exception) {
            null
        }
    }

    private fun rotateBitmap(src: Bitmap, degrees: Int): Bitmap {
        return try {
            val m = Matrix()
            m.postRotate(degrees.toFloat())
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true).also { rotated ->
                if (rotated !== src) {
                    try { src.recycle() } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
            src
        }
    }

    private fun getRotationDegreesFromExif(path: String): Int = try {
        val exif = ExifInterface(path)
        orientationToDegrees(exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL))
    } catch (_: Exception) { 0 }

    private fun getRotationDegreesFromExif(stream: InputStream): Int = try {
        val exif = ExifInterface(stream)
        orientationToDegrees(exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL))
    } catch (_: Exception) { 0 }

    private fun orientationToDegrees(orientation: Int): Int = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        ExifInterface.ORIENTATION_TRANSPOSE -> 90
        ExifInterface.ORIENTATION_TRANSVERSE -> 270
        else -> 0
    }
}
