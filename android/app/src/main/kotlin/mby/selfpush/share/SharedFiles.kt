package mby.selfpush.share

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.InputStream
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mby.selfpush.core.data.OutboxFiles
import mby.selfpush.core.model.OutgoingFile

/**
 * Copies a file another app shared, or one picked in Selfpush, into the app.
 * The other app's address is readable only for a while, so the copy is what
 * gets sent.
 */
class SharedFiles @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val files: OutboxFiles,
) {
    /** Returns null when [uri] can't be read; [type] is the media type the other app gave, if any. */
    suspend fun copy(uri: Uri, type: String? = null): OutgoingFile? {
        // A file:// address could name this app's own private files.
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        val resolver = context.contentResolver
        val shared = withContext(Dispatchers.IO) {
            val input = runCatching { resolver.openInputStream(uri) }.getOrNull() ?: return@withContext null
            Shared(input, fileName(resolver, uri), mediaType(resolver.getType(uri), type))
        } ?: return null
        return files.copy(shared.input, shared.name, shared.mediaType)
    }

    /** Deletes a copy that will not be sent after all. */
    fun discard(file: OutgoingFile) = files.discard(file)

    private class Shared(val input: InputStream, val name: String, val mediaType: String)

    private fun fileName(resolver: ContentResolver, uri: Uri): String {
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
        return shortFileName(name.orEmpty().substringAfterLast('/').trim().ifEmpty { "file" })
    }

    private fun mediaType(fromProvider: String?, fromIntent: String?): String =
        listOfNotNull(fromProvider, fromIntent).firstOrNull { '/' in it && '*' !in it } ?: "application/octet-stream"
}

/** The server takes names up to 255 characters; a longer one loses the end of its base name, not its extension. */
internal fun shortFileName(name: String): String {
    if (name.codePointCount(0, name.length) <= MAX_FILE_NAME) return name
    val extension = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length <= 16 }?.let { ".$it" }.orEmpty()
    val base = name.removeSuffix(extension)
    val keep = MAX_FILE_NAME - extension.length
    return base.substring(0, base.offsetByCodePoints(0, keep)).trimEnd() + extension
}

private const val MAX_FILE_NAME = 255
