package com.visionassistant.infrastructure.android.storage.photo

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.application.workspace.photo.PhotoReader
import com.visionassistant.domain.vision.FrameBuffer
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** No filename from user input and no gallery read, enumeration, location or replacement of existing items. */
fun galleryName(nowMs: Long = System.currentTimeMillis()) = "VisionAssistant_${nowMs}.jpg"

/** The two destinations share encoding and cleanup. Only our own pending MediaStore row can be deleted. */
interface PhotoDestination {
    fun open(): OutputStream
    fun commit()
    fun rollback()
}

@RequiresApi(Build.VERSION_CODES.Q)
class GalleryDestination(private val resolver: ContentResolver) : PhotoDestination {
    private var created: Uri? = null
    override fun open(): OutputStream {
        check(created == null)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, galleryName())
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Vision Assistant")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IOException("Cannot reserve photo")
        created = uri
        return resolver.openOutputStream(uri, "w") ?: throw IOException("Cannot open new photo")
    }

    override fun commit() {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        if (resolver.update(checkNotNull(created), values, null, null) != 1) throw IOException("Cannot publish photo")
        created = null
    }

    override fun rollback() {
        created?.let { resolver.delete(it, null, null) }
        created = null
    }
}

/** Android 9, system CreateDocument only. The provider, not the application, owns the user's chosen URI. */
class DocumentDestination(private val resolver: ContentResolver, private val selected: Uri) : PhotoDestination {
    override fun open(): OutputStream {
        if (selected.scheme != ContentResolver.SCHEME_CONTENT) throw IOException("Unsupported provider")
        return resolver.openOutputStream(selected, "w") ?: throw IOException("Cannot open selected file")
    }
    override fun commit() = Unit
    override fun rollback() = Unit
}

// Export quality is independent of the bytes consumed by inference. No EXIF or GPS data is added.
private const val JPEG_EXPORT_QUALITY = 95

/** Call once per confirmation, on Dispatchers.IO. Failure must never result in a success announcement. */
internal suspend fun exportPhoto(frame: FrameBuffer, destination: PhotoDestination): Saving {
    var committed = false
    var buffer: Bitmap? = null
    return try {
        val bitmap = frame.makePhotoBitmap() ?: return Saving.FAILED
        buffer = bitmap
        currentCoroutineContext().ensureActive()
        destination.open().use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_EXPORT_QUALITY, output)) {
                throw IOException("Encoder rejected photo")
            }
            output.flush()
        }
        currentCoroutineContext().ensureActive()
        if (!frame.isUsable) return Saving.CANCELLED
        destination.commit()
        committed = true
        Saving.SAVED
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        Saving.FAILED
    } catch (_: RuntimeException) {
        Saving.FAILED
    } catch (_: OutOfMemoryError) {
        Saving.FAILED
    } finally {
        if (!committed) {
            try { destination.rollback() } catch (_: RuntimeException) { /* Provider may be gone. */ }
        }
        buffer?.apply { eraseColor(Color.TRANSPARENT); recycle() }
    }
}

suspend fun exportPhoto(photos: PhotoReader, photoId: PhotoId, destination: PhotoDestination): Saving =
    photos.read(photoId) { frame -> exportPhoto(frame, destination) } ?: Saving.CANCELLED
