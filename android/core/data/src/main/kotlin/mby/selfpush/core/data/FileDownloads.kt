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
import androidx.datastore.core.DataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mby.selfpush.core.model.PushFile
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.SelfpushApi

/** Where saving a received file stands. */
sealed interface DownloadStatus {
    data object Running : DownloadStatus

    /** In Downloads; [mediaType] is what it was saved as, for opening it. */
    data class Saved(val uri: Uri, val mediaType: String) : DownloadStatus

    /** The server no longer keeps the file. */
    data object Expired : DownloadStatus

    /** [reason] is the server's message, or null when the connection or storage failed. */
    data class Failed(val reason: String?) : DownloadStatus
}

/** What became of saving a received file. */
internal sealed interface DownloadResult {
    /** In Downloads; [mediaType] is what it was saved as, for opening it. */
    data class Saved(val uri: Uri, val mediaType: String) : DownloadResult

    /** The server no longer keeps the file. */
    data object Expired : DownloadResult

    data object SignedOut : DownloadResult

    /** [reason] is the server's message, or null when the connection or storage failed. */
    data class Failed(val reason: String?) : DownloadResult
}

/**
 * Saves received files to the phone's Downloads. A download runs for the
 * app, not its screen, so leaving the screen doesn't stop it, and a saved
 * file is remembered until it is deleted from Downloads or the phone signs
 * out. A file stays hidden while it downloads and is deleted unless all of it
 * arrives with the right checksum.
 */
@Singleton
class FileDownloads @Inject internal constructor(
    @param:ApplicationContext private val context: Context,
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
    private val store: DataStore<LocalState>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Downloads running or failed since the app started, by file ID. */
    private val current = MutableStateFlow<Map<String, DownloadStatus>>(emptyMap())

    /** Where [fileId] stands; null when it was never saved here, or the saved copy was deleted. */
    fun status(fileId: String): Flow<DownloadStatus?> =
        combine(current.map { it[fileId] }, store.data.map { it.downloads[fileId] }) { live, saved -> live to saved }
            .distinctUntilChanged()
            .map { (live, saved) ->
                live ?: saved?.let { DownloadStatus.Saved(Uri.parse(it.uri), it.mediaType) }?.takeIf { exists(it.uri) }
            }
            .flowOn(Dispatchers.IO)

    /** Saves [file] unless it is already downloading; the result shows in [status]. */
    fun start(file: PushFile) {
        var started = false
        current.update {
            if (it[file.id] == DownloadStatus.Running) it else it + (file.id to DownloadStatus.Running).also { started = true }
        }
        if (!started) return
        scope.launch {
            val status = when (val result = save(file)) {
                is DownloadResult.Saved -> {
                    remember(file.id, result)
                    null
                }
                DownloadResult.Expired -> DownloadStatus.Expired
                // The screen closes on its own once the sign-out reaches the inbox.
                DownloadResult.SignedOut -> null
                is DownloadResult.Failed -> DownloadStatus.Failed(result.reason)
            }
            current.update { if (status == null) it - file.id else it + (file.id to status) }
        }
    }

    private suspend fun remember(fileId: String, saved: DownloadResult.Saved) {
        store.updateData { state ->
            if (state.session == null) state
            else state.copy(downloads = state.downloads + (fileId to SavedDownload(saved.uri.toString(), saved.mediaType)))
        }
    }

    /** Whether the saved copy is still in Downloads; the user may have deleted it. */
    private fun exists(uri: Uri): Boolean = runCatching {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.moveToFirst() } == true
    }.getOrDefault(false)

    internal suspend fun save(file: PushFile): DownloadResult = withContext(Dispatchers.IO) {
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
