package mby.selfpush.share

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.core.content.pm.ShortcutManagerCompat
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.InputStream
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mby.selfpush.core.data.OutboxFiles
import mby.selfpush.core.data.OutboxRepository
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.model.AccountDevice
import mby.selfpush.core.model.OutgoingFile
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.model.parseSharedText
import mby.selfpush.core.model.sharedFilePush
import mby.selfpush.core.model.tooLong

data class ShareUiState(
    /** False until the sign-in has been read. */
    val loaded: Boolean = false,
    val signedIn: Boolean = false,
    val accountDisabled: Boolean = false,
    /** A shared file is being copied into the app. */
    val preparing: Boolean = false,
    /** The shared file could not be read. */
    val unreadable: Boolean = false,
    /** What will be sent, or null when the share held nothing to send. */
    val push: OutgoingPush? = null,
    /** The other devices, or null while they load or when they could not be loaded. */
    val devices: List<AccountDevice>? = null,
    val devicesFailed: Boolean = false,
    val directShare: Boolean = false,
    val directTargetFailed: Boolean = false,
    val target: SendTarget = SendTarget.AllDevices,
    val sending: Boolean = false,
    /** The push is queued; the screen closes. */
    val queued: Boolean = false,
) {
    val canSend: Boolean
        get() = signedIn && !accountDisabled && push != null && !push.tooLong && !sending && !queued
}

@HiltViewModel
class ShareViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val sessions: SessionRepository,
    private val outbox: OutboxRepository,
    private val files: OutboxFiles,
) : ViewModel() {
    private val state = MutableStateFlow(ShareUiState())
    val ui: StateFlow<ShareUiState> = state.asStateFlow()
    private var opened = false
    private var shortcutId: String? = null

    /** The app's copy of the shared file, until it is queued. */
    private var copy: OutgoingFile? = null

    /**
     * Reads what was shared: [stream] is a shared file, with [type] as the
     * sharing app described it. Later calls, after the screen is recreated,
     * are ignored.
     */
    fun open(text: String?, subject: String?, stream: Uri?, type: String?, shortcutId: String? = null) {
        if (opened) return
        opened = true
        this.shortcutId = shortcutId
        viewModelScope.launch {
            val session = sessions.state.first() as? SessionState.SignedIn
            val usable = session != null && !session.accountDisabled
            state.update {
                it.copy(
                    loaded = true,
                    signedIn = session != null,
                    accountDisabled = session?.accountDisabled == true,
                    directShare = shortcutId != null,
                    push = if (stream == null) parseSharedText(text, subject) else null,
                    preparing = stream != null && usable,
                )
            }
            if (!usable) return@launch
            if (shortcutId != null) {
                val devices = outbox.otherDevices()
                val currentSession = sessions.state.first() as? SessionState.SignedIn
                val target = if (devices != null && currentSession == session && session != null) {
                    resolveTarget(shortcutId, session.session, devices)
                } else {
                    null
                }
                if (target == null) {
                    state.update { it.copy(directTargetFailed = true) }
                    return@launch
                }
                state.update { it.copy(target = target) }
                if (stream != null) {
                    val file = copyShared(stream, type)
                    copy = file
                    state.update {
                        if (file == null) it.copy(preparing = false, unreadable = true)
                        else it.copy(preparing = false, push = sharedFilePush(file, text, subject))
                    }
                }
                if (sessions.state.first() == session) send()
                else state.update { it.copy(directTargetFailed = true) }
                return@launch
            }
            if (stream == null) {
                if (state.value.canSend) loadDevices()
                return@launch
            }
            launch { loadDevices() }
            val file = copyShared(stream, type)
            copy = file
            state.update {
                if (file == null) it.copy(preparing = false, unreadable = true)
                else it.copy(preparing = false, push = sharedFilePush(file, text, subject))
            }
        }
    }

    fun choose(target: SendTarget) = state.update { it.copy(target = target) }

    fun send() {
        val current = state.value
        val push = current.push ?: return
        if (!current.canSend) return
        state.update { it.copy(sending = true) }
        viewModelScope.launch {
            val queued = outbox.send(push, current.target)
            if (queued) {
                copy = null
                shortcutId?.let { ShortcutManagerCompat.reportShortcutUsed(context, it) }
            }
            state.update { it.copy(sending = false, queued = queued, signedIn = queued) }
        }
    }

    override fun onCleared() {
        // A send still being stored may need the copy; the outbox removes it later if not.
        if (!state.value.sending) copy?.let(files::discard)
    }

    private suspend fun loadDevices() {
        val devices = outbox.otherDevices()?.sortedBy { it.name.lowercase() }
        state.update { it.copy(devices = devices, devicesFailed = devices == null) }
    }

    private suspend fun copyShared(uri: Uri, type: String?): OutgoingFile? {
        // A file:// address could name this app's own private files.
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        val resolver = context.contentResolver
        val shared = withContext(Dispatchers.IO) {
            val input = runCatching { resolver.openInputStream(uri) }.getOrNull() ?: return@withContext null
            Shared(input, fileName(resolver, uri), mediaType(resolver.getType(uri), type))
        } ?: return null
        return files.copy(shared.input, shared.name, shared.mediaType)
    }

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
