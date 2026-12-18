package com.titan.optics

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import android.media.MediaMetadataRetriever
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.core.os.bundleOf
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves photos and videos through MediaStore (scoped storage).
 * Files are created as pending and only published once fully written.
 */
class MediaStoreSaver(context: Context) {

    private val appContext: Context = context.applicationContext
    private val resolver: ContentResolver = context.contentResolver

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /**
     * PNG is the default gallery format. Already-encoded PNG data is passed through unchanged;
     * JPEG fallback captures are losslessly re-encoded to PNG when memory permits. If conversion
     * fails, the original JPEG is retained rather than losing a captured photo.
     */
    fun savePhoto(bytes: ByteArray): Uri? {
        val pngBytes = normalisePhotoToPng(bytes)
        val isPng = pngBytes != null
        val payload = pngBytes ?: bytes
        val extension = if (isPng) "png" else "jpg"
        val mime = if (isPng) "image/png" else "image/jpeg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "TitanOptics_${stamp()}.$extension")
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/TitanOptics")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            val stream = resolver.openOutputStream(uri) ?: throw IOException("no output stream")
            stream.use { it.write(payload) }
            publish(uri)
            uri
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            null
        }
    }


    private fun normalisePhotoToPng(bytes: ByteArray): ByteArray? {
        if (bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()) return bytes

        var bitmap: Bitmap? = null
        var temp: File? = null
        return try {
            temp = File.createTempFile("titan_png_", ".png", appContext.cacheDir)
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }) ?: return null
            bitmap = decoded
            val out = ByteArrayOutputStream()
            if (!decoded.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
            var encoded = out.toByteArray()

            // Keep the source orientation tag on the PNG. AndroidX ExifInterface supports PNG
            // eXIf chunks; if a device build cannot rewrite it, the PNG pixels remain intact.
            runCatching {
                val orientation = ExifInterface(ByteArrayInputStream(bytes)).getAttribute(ExifInterface.TAG_ORIENTATION)
                if (!orientation.isNullOrBlank()) {
                    val exifFile = temp ?: return@runCatching
                    exifFile.writeBytes(encoded)
                    val exif = ExifInterface(exifFile.absolutePath)
                    exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation)
                    exif.saveAttributes()
                    encoded = exifFile.readBytes()
                }
            }
            encoded
        } catch (e: OutOfMemoryError) {
            android.util.Log.w("TitanMediaStore", "PNG conversion skipped by memory pressure; preserving original JPEG")
            null
        } catch (e: Exception) {
            android.util.Log.w("TitanMediaStore", "PNG conversion failed; preserving original JPEG", e)
            null
        } finally {
            bitmap?.recycle()
            temp?.delete()
        }
    }

    /** Creates a pending video entry and returns it with a writable descriptor, or null. */
    fun createPendingVideo(): Pair<Uri, ParcelFileDescriptor>? {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "TitanOptics_${stamp()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/TitanOptics")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        val pfd = try {
            resolver.openFileDescriptor(uri, "rw")
        } catch (e: IOException) {
            null
        }
        if (pfd == null) {
            resolver.delete(uri, null, null)
            return null
        }
        return Pair(uri, pfd)
    }

    /** Publishes a finished recording, or deletes it when recording failed. */
    fun finishVideo(uri: Uri, ok: Boolean) {
        if (ok) publish(uri) else resolver.delete(uri, null, null)
    }

    fun discardVideo(uri: Uri, pfd: ParcelFileDescriptor) {
        try {
            pfd.close()
        } catch (e: IOException) {
        }
        resolver.delete(uri, null, null)
    }

    private fun publish(uri: Uri) {
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    /**
     * Reads the stored pixel size of a saved photo. Uses the file header only, so it is cheap.
     * The size is the raw sensor-oriented size; EXIF rotation is not applied.
     */
    fun probeImage(uri: Uri): Dim? = try {
        resolver.openInputStream(uri)?.use { input ->
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(input, null, opts)
            if (opts.outWidth > 0 && opts.outHeight > 0) Dim(opts.outWidth, opts.outHeight) else null
        }
    } catch (e: IOException) {
        null
    }

    /** Reads the encoded pixel size of a saved video from its container metadata. */
    fun probeVideo(uri: Uri): Dim? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(appContext, uri)
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            if (w != null && h != null && w > 0 && h > 0) Dim(w, h) else null
        } catch (e: RuntimeException) {
            null
        } finally {
            r.release()
        }
    }

    /**
     * Reads a saved video back: encoded size, rotation hint and duration. Returns null if the file cannot be read.
     * This is the evidence the UI shows; the requested settings are never used in its place.
     */
    fun describeVideo(uri: Uri): String? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(appContext, uri)
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: return null
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: return null
            val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) ?: "0"
            val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            String.format(Locale.US, "%sx%s, rotation %s°, %d:%02d", w, h, rotation, ms / 60000, (ms / 1000) % 60)
        } catch (e: RuntimeException) {
            null
        } finally {
            r.release()
        }
    }

    /** Most recent photo or video created by any app, used for the thumbnail. */
    fun latestUri(): Uri? {
        val files = MediaStore.Files.getContentUri("external")
        val args = bundleOf(
            ContentResolver.QUERY_ARG_SQL_SELECTION to "media_type=? OR media_type=?",
            ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS to arrayOf(
                MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
                MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()
            ),
            ContentResolver.QUERY_ARG_SORT_COLUMNS to arrayOf(MediaStore.Files.FileColumns.DATE_ADDED),
            ContentResolver.QUERY_ARG_SORT_DIRECTION to ContentResolver.QUERY_SORT_DIRECTION_DESCENDING,
            ContentResolver.QUERY_ARG_LIMIT to 1
        )
        val projection = arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE)
        resolver.query(files, projection, args, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                val type = cursor.getInt(1)
                val base = if (type == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                }
                return ContentUris.withAppendedId(base, id)
            }
        }
        return null
    }
}
