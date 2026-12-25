package com.titan.optics

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.core.os.bundleOf
import java.io.IOException
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves photos and videos through MediaStore (scoped storage).
 * Files are created as pending and only published once fully written.
 */
class MediaStoreSaver(context: Context) {

    private val appContext: Context = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver

    init {
        cleanupStaleTitanCache()
    }

    /** Remove only Titan-owned crash leftovers; never touch gallery files or active recent work. */
    private fun cleanupStaleTitanCache() {
        val cutoff = System.currentTimeMillis() - 6L * 60L * 60L * 1000L
        appContext.cacheDir.listFiles()?.forEach { file ->
            val ownedTemp = file.isFile && (
                file.name.startsWith("gl_") ||
                file.name.startsWith("hdr_") ||
                file.name.startsWith("probe_")
            )
            if (ownedTemp && file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
    }

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    /**
     * Saves the camera JPEG bytes unchanged. Keeping the sensor JPEG avoids a full decode/re-encode
     * copy, preserves the camera's native JPEG quantization and sharply reduces peak heap and storage.
     */
    fun savePhoto(bytes: ByteArray): Uri? {
        if (!isJpeg(bytes)) {
            android.util.Log.w("TitanMediaStore", "Rejected non-JPEG photo payload; refusing to mislabel it")
            return null
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "TitanOptics_${stamp()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/TitanOptics")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { stream -> stream.write(bytes) }
                ?: throw IOException("no output stream")
            publish(uri)
            uri
        } catch (e: Exception) {
            android.util.Log.e("TitanMediaStore", "JPEG save failed", e)
            resolver.delete(uri, null, null)
            null
        }
    }

    private fun isJpeg(bytes: ByteArray): Boolean =
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()

    /** Publishes Astro source/result files without mislabelling their real formats. */
    fun saveAstroFile(file: File, mimeType: String, extension: String): Uri? {
        if (!file.isFile || file.length() <= 0L) return null
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "TitanAstro_${stamp()}.$extension")
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TitanOptics/Astro")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            FileInputStream(file).use { input ->
                resolver.openOutputStream(uri)?.use { output -> input.copyTo(output) }
                    ?: throw IOException("no output stream")
            }
            publish(uri)
            uri
        } catch (e: Exception) {
            android.util.Log.e("TitanMediaStore", "Astro file save failed", e)
            resolver.delete(uri, null, null)
            null
        }
    }

    /** Publishes the untouched sensor DNG selected by Moon mode. */
    fun saveMoonDng(file: File): Uri? {
        if (!file.isFile || file.length() <= 0L) return null
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "TitanMoon_${stamp()}.dng")
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TitanOptics/Moon")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            FileInputStream(file).use { input ->
                resolver.openOutputStream(uri)?.use { output -> input.copyTo(output) }
                    ?: throw IOException("no output stream")
            }
            publish(uri)
            uri
        } catch (e: Exception) {
            android.util.Log.e("TitanMediaStore", "Moon DNG save failed", e)
            resolver.delete(uri, null, null)
            null
        }
    }

    /** Publishes the single rendered Moon JPEG; temporary burst frames remain app-private. */
    fun saveMoonJpeg(bytes: ByteArray): Uri? {
        if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return null
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "TitanMoon_${stamp()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TitanOptics/Moon")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IOException("no output stream")
            publish(uri)
            uri
        } catch (e: Exception) {
            android.util.Log.e("TitanMediaStore", "Moon JPEG save failed", e)
            resolver.delete(uri, null, null)
            null
        }
    }

    /** Deletes a photo URI created by Titan only after a replacement JPEG was saved successfully. */
    fun deletePhoto(uri: Uri): Boolean = try {
        resolver.delete(uri, null, null) > 0
    } catch (e: Exception) {
        android.util.Log.w("TitanMediaStore", "Could not remove superseded original photo", e)
        false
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
