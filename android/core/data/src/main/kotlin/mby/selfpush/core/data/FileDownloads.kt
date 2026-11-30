package mby.selfpush.core.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import mby.selfpush.core.model.PushFile
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.SelfpushApi

/** What became of saving a received file. */
sealed interface DownloadResult {
    /** In Downloads; [mediaType] is what it was saved as, for opening it. */
    data class Saved(val uri: Uri, val mediaType: String) : DownloadResult

    /** The server no longer keeps the file. */
    data object Expired : DownloadResult

    data object SignedOut : DownloadResult

    /** [reason] is the server's message, or null when the connection or storage failed. */
    data class Failed(val reason: String?) : DownloadResult
}

/**
 * Saves received files to the phone's Downloads. A file stays hidden while it
 * downloads and is deleted unless all of it arrives with the right checksum.
 */
@Singleton
class FileDownloads @Inject internal constructor(
    @param:ApplicationContext private val context: Context,
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
) {
    suspend fun save(file: PushFile): DownloadResult = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val mediaType = mediaTypeFor(file)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, mediaType)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }.getOrNull()
            ?: return@withContext DownloadResult.Failed(null)
        var kept = false
        try {
            val out = resolver.openOutputStream(uri) ?: return@withContext DownloadResult.Failed(null)
            when (val result = out.use { stream -> sessions.authenticated { api.downloadAttachment(it, file, stream) } }) {
                null -> DownloadResult.SignedOut
                is ApiResult.Success -> {
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                    kept = true
                    DownloadResult.Saved(uri, mediaType)
                }
                is ApiResult.HttpError ->
                    if (result.status == 410) DownloadResult.Expired
                    else DownloadResult.Failed(result.message ?: result.code ?: "HTTP ${result.status}")
                is ApiResult.NetworkError -> DownloadResult.Failed(null)
                is ApiResult.InvalidResponse -> DownloadResult.Failed(result.reason)
            }
        } catch (e: IOException) {
            DownloadResult.Failed(null)
        } finally {
            if (!kept) withContext(NonCancellable) { runCatching { resolver.delete(uri, null, null) } }
        }
    }

    /**
     * The type to save as. Android adds an extension that matches the type,
     * so a name that has one decides the type itself; otherwise a sender's
     * wrong hint could turn "notes.txt" into "notes.txt.html".
     */
    private fun mediaTypeFor(file: PushFile): String {
        val extension = file.name.substringAfterLast('.', "").lowercase()
        if (extension.isNotEmpty()) {
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: OCTET_STREAM
        }
        return file.mediaType.substringBefore(';').trim().lowercase().takeIf(MEDIA_TYPE::matches) ?: OCTET_STREAM
    }

    private companion object {
        const val OCTET_STREAM = "application/octet-stream"
        val MEDIA_TYPE = Regex("""[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*""")
    }
}
