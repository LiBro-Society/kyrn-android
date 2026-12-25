package app.kyrn.features.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import app.kyrn.util.KyrnConstants
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom

/**
 * Clean-room EXIF-safe image downscaling and chat media cleanup helper (pure MPL-2.0).
 * Replaces upstream `FileUtils` and `ImageUtils`.
 */
object MediaHelper {
    const val MAX_MESH_IMAGE_BYTES = KyrnConstants.Media.MAX_MESH_IMAGE_BYTES
    const val MAX_MESH_INPUT_BYTES = KyrnConstants.Media.MAX_MESH_INPUT_BYTES
    private const val MAX_INPUT_DIMENSION = KyrnConstants.Media.MAX_INPUT_DIMENSION
    private const val MAX_INPUT_PIXELS = KyrnConstants.Media.MAX_INPUT_PIXELS
    private val EDGE_STEPS = intArrayOf(512, 384, 256)
    private val QUALITY_STEPS = intArrayOf(82, 72, 62, 52, 42)
    private val random = SecureRandom()

    fun downscaleForMesh(context: Context, uri: Uri, maxBytes: Int = MAX_MESH_IMAGE_BYTES): String? {
        if (!uri.scheme.equals("content", ignoreCase = true)) return null
        return try {
            val resolver = context.contentResolver
            val declaredLength = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
            }.getOrNull()
            if (declaredLength != null && declaredLength > MAX_MESH_INPUT_BYTES) {
                return null
            }
            val raw = resolver.openInputStream(uri)?.use { stream ->
                readBounded(stream, MAX_MESH_INPUT_BYTES)
            } ?: return null
            val jpeg = stripAndScale(raw, maxBytes) ?: return null
            val dir = File(context.filesDir, "images/outgoing").apply { mkdirs() }
            val name = buildRandomName()
            val outFile = resolveChildStrict(dir, name)
            try {
                FileOutputStream(outFile).use { fos -> fos.write(jpeg) }
            } catch (e: Exception) {
                runCatching { outFile.delete() }
                throw e
            }
            outFile.absolutePath
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    fun stripAndScale(rawBytes: ByteArray, maxBytes: Int = MAX_MESH_IMAGE_BYTES): ByteArray? {
        if (rawBytes.isEmpty() || rawBytes.size.toLong() > MAX_MESH_INPUT_BYTES || maxBytes <= 0) return null
        var decoded: Bitmap? = null
        var upright: Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            if (!withinPixelBounds(bounds.outWidth, bounds.outHeight)) return null

            val sample = computeSampleSize(bounds.outWidth, bounds.outHeight, EDGE_STEPS.first())
            decoded = BitmapFactory.decodeByteArray(
                rawBytes,
                0,
                rawBytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return null

            val orientation = readExifOrientation(rawBytes)
            upright = applyOrientation(decoded, orientation)
            encodeWithinBudget(upright, maxBytes)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            if (upright != null && upright !== decoded) {
                runCatching { upright.recycle() }
            }
            if (decoded != null) {
                runCatching { decoded.recycle() }
            }
        }
    }

    fun clearAllMedia(context: Context): Boolean {
        val app = context.applicationContext
        val targets = listOf(
            File(app.filesDir, "images"),
            File(app.filesDir, "files"),
            File(app.filesDir, "voicenotes"),
            File(app.cacheDir, "images"),
            File(app.cacheDir, "files")
        )
        var allCleared = true
        for (dir in targets) {
            if (dir.exists()) {
                val removed = runCatching { dir.deleteRecursively() }.getOrDefault(false)
                if (!removed && dir.exists()) {
                    allCleared = false
                }
            }
        }
        return allCleared
    }

    private fun withinPixelBounds(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        if (width > MAX_INPUT_DIMENSION || height > MAX_INPUT_DIMENSION) return false
        return width.toLong() * height.toLong() <= MAX_INPUT_PIXELS
    }

    private fun computeSampleSize(width: Int, height: Int, maxEdge: Int): Int {
        val longest = maxOf(width, height)
        var sample = 1
        while (sample <= Int.MAX_VALUE / 2 && longest / (sample * 2) >= maxEdge) {
            sample *= 2
        }
        return sample
    }

    private fun readExifOrientation(bytes: ByteArray): Int = runCatching {
        ByteArrayInputStream(bytes).use {
            ExifInterface(it).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun applyOrientation(source: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return source
        }
        return try {
            val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            if (rotated !== source) runCatching { source.recycle() }
            rotated
        } catch (_: Exception) {
            source
        } catch (_: OutOfMemoryError) {
            source
        }
    }

    private fun encodeWithinBudget(bitmap: Bitmap, maxBytes: Int): ByteArray? {
        if (maxBytes <= 0 || bitmap.width <= 0 || bitmap.height <= 0) return null
        for (edge in EDGE_STEPS) {
            val longest = maxOf(bitmap.width, bitmap.height)
            val candidate = if (longest <= edge) {
                bitmap
            } else {
                val scale = edge.toFloat() / longest.toFloat()
                val w = (bitmap.width * scale).toInt().coerceAtLeast(1)
                val h = (bitmap.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, w, h, true)
            }
            try {
                for (quality in QUALITY_STEPS) {
                    val bytes = ByteArrayOutputStream().use { out ->
                        if (!candidate.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                            return null
                        }
                        out.toByteArray()
                    }
                    if (bytes.size <= maxBytes) return bytes
                }
            } finally {
                if (candidate !== bitmap) runCatching { candidate.recycle() }
            }
        }
        return null
    }

    private fun readBounded(stream: InputStream, maxBytes: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun buildRandomName(): String {
        val suffix = ByteArray(8).also(random::nextBytes)
        val hex = suffix.joinToString("") { "%02x".format(it) }
        return "img_$hex.jpg"
    }

    private fun resolveChildStrict(dir: File, fileName: String): File {
        val dirCanonical = dir.canonicalFile
        val child = File(dirCanonical, fileName).canonicalFile
        if (child.parentFile != dirCanonical) {
            throw IOException("Output path escaped target directory")
        }
        return child
    }
}
