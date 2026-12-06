package com.example.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.scale
import androidx.core.net.toUri
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

object ImageUtils {

    suspend fun uriToBase64(
        context: Context,
        uri: Uri,
        maxWidth: Int = 800,
        quality: Int = 65
    ): String? = withContext(Dispatchers.IO) {
        var originalBitmap: Bitmap? = null
        var scaledBitmap: Bitmap? = null
        try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }

            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
                return@withContext null
            }

            var sampleSize = 1
            val safeMax = maxWidth.coerceAtLeast(100)
            while ((boundsOpts.outWidth / sampleSize) > safeMax * 2 || (boundsOpts.outHeight / sampleSize) > safeMax * 2) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            originalBitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: return@withContext null

            val width = originalBitmap.width
            val height = originalBitmap.height
            if (width <= 0 || height <= 0) return@withContext null

            scaledBitmap = if (width > safeMax) {
                val newHeight = (height.toFloat() * (safeMax.toFloat() / width.toFloat())).toInt().coerceAtLeast(1)
                originalBitmap.scale(safeMax, newHeight)
            } else {
                originalBitmap
            }

            val outputStream = ByteArrayOutputStream()
            outputStream.use { out ->
                scaledBitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val byteArray = out.toByteArray()
                val base64 = Base64.encodeToString(byteArray, Base64.NO_WRAP)
                "data:image/jpeg;base64,$base64"
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        } finally {
            try {
                if (scaledBitmap != null && scaledBitmap !== originalBitmap && !scaledBitmap.isRecycled) {
                    scaledBitmap.recycle()
                }
                if (originalBitmap != null && !originalBitmap.isRecycled) {
                    originalBitmap.recycle()
                }
            } catch (_: Throwable) {}
        }
    }

    fun bitmapToBase64(bitmap: Bitmap, maxWidth: Int = 600, quality: Int = 65): String? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        var scaledBitmap: Bitmap? = null
        return try {
            val width = bitmap.width
            val height = bitmap.height
            val safeMax = maxWidth.coerceAtLeast(100)
            scaledBitmap = if (width > safeMax) {
                val newHeight = (height.toFloat() * (safeMax.toFloat() / width.toFloat())).toInt().coerceAtLeast(1)
                bitmap.scale(safeMax, newHeight)
            } else {
                bitmap
            }
            ByteArrayOutputStream().use { outputStream ->
                scaledBitmap.compress(Bitmap.CompressFormat.JPEG, quality, outputStream)
                val byteArray = outputStream.toByteArray()
                val base64 = Base64.encodeToString(byteArray, Base64.NO_WRAP)
                "data:image/jpeg;base64,$base64"
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            null
        } finally {
            try {
                if (scaledBitmap != null && scaledBitmap !== bitmap && !scaledBitmap.isRecycled) {
                    scaledBitmap.recycle()
                }
            } catch (_: Throwable) {}
        }
    }

    /**
     * Accurately determines if a string represents an image (data URI, base64 header, or image URL).
     * NEVER returns true for a PDF.
     */
    fun isImage(data: String): Boolean {
        if (data.isBlank()) return false
        val s = data.trim()
        if (s.startsWith("data:image/", ignoreCase = true)) return true
        if (s.startsWith("/9j/") || s.startsWith("iVBORw0KGgo") || s.startsWith("R0lGOD")) return true

        // Strip query params and hash for clean extension check
        val clean = s.substringBefore("?").substringBefore("#").lowercase()
        return clean.endsWith(".jpg") || clean.endsWith(".jpeg") || clean.endsWith(".png") ||
               clean.endsWith(".webp") || clean.endsWith(".gif") || clean.endsWith(".bmp") || clean.endsWith(".svg")
    }

    /**
     * Resolves an image source into a lightweight Coil model (File, ByteArray, or String).
     * NEVER decodes full Bitmaps synchronously on the UI thread!
     */
    fun resolveImageModel(data: String): Any {
        if (data.isBlank()) return ""
        val s = data.trim()
        try {
            if (s.startsWith("file://")) {
                val path = s.toUri().path ?: s.removePrefix("file://")
                val f = File(path)
                if (f.exists() && f.length() > 0) return f
            } else if (s.startsWith("/") && File(s).exists()) {
                return File(s)
            }
            if (s.startsWith("data:image", ignoreCase = true) || s.startsWith("/9j/") || s.startsWith("iVBORw") || s.startsWith("R0lGOD")) {
                val base64Str = if (s.contains("base64,")) s.substringAfter("base64,") else s
                return Base64.decode(base64Str, Base64.DEFAULT)
            }
        } catch (_: Throwable) {}
        return s
    }

    /**
     * Builds a remembered, hardware-safe, downsampled Coil ImageRequest so decoding and caching
     * run off the UI thread without OOM crashes across low-RAM or older Android ROMs.
     */
    @Composable
    fun rememberCoilImageRequest(data: String, maxSizePx: Int = 800): Any {
        val context = LocalContext.current
        return remember(data, maxSizePx) {
            val model = resolveImageModel(data)
            if (model is String && model.isBlank()) {
                ""
            } else {
                ImageRequest.Builder(context)
                    .data(model)
                    .size(maxSizePx)
                    .crossfade(true)
                    .allowHardware(false)
                    .build()
            }
        }
    }
}

