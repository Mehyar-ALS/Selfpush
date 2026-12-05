package mby.selfpush.inbox

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import android.widget.Toast
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import java.net.URI
import mby.selfpush.R
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.Sender

/** The push's own title, or one taken from its content: titles are optional. */
internal fun InboxPush.displayTitle(): String = displayTitle(type, title, body, url, file?.name)

internal fun OutgoingPush.displayTitle(): String = displayTitle(type, title, body, url, file?.name)

/** The text under the title: what [displayTitle] did not already show. */
internal fun InboxPush.preview(): String = preview(type, title, body, url, file?.name)

internal fun OutgoingPush.preview(): String = preview(type, title, body, url, file?.name)

private fun displayTitle(type: PushType, title: String, body: String, url: String?, fileName: String?): String = title.ifBlank {
    when (type) {
        PushType.LINK -> url?.let { runCatching { URI(it).host }.getOrNull() ?: it }.orEmpty()
        PushType.NOTE -> body.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        PushType.FILE -> fileName.orEmpty()
    }
}

private fun preview(type: PushType, title: String, body: String, url: String?, fileName: String?): String = when (type) {
    PushType.LINK -> body.ifBlank { url.orEmpty() }
    PushType.NOTE -> if (title.isNotBlank()) body else body.trim().substringAfter('\n', "").trim()
    // The title names the file unless the sender gave one.
    PushType.FILE -> listOfNotNull(fileName.takeIf { title.isNotBlank() }, body.trim().ifBlank { null }).joinToString("\n")
}

/** The push's link, only if it is a web address: anything else is not opened. */
internal fun InboxPush.webLink(): Uri? =
    url?.toUri()?.takeIf { it.scheme == "https" || it.scheme == "http" }

internal fun Resources.typeLabel(push: InboxPush): String = typeLabel(push.type)

internal fun Resources.typeLabel(type: PushType): String = getString(
    when (type) {
        PushType.LINK -> R.string.push_type_link
        PushType.NOTE -> R.string.push_type_note
        PushType.FILE -> R.string.push_type_file
    },
)

/** The file's name and size, such as "photo.jpg, 2.1 MB". */
internal fun Context.fileSummary(name: String, size: Long): String =
    getString(R.string.file_summary, name, Formatter.formatShortFileSize(this, size))

internal fun Resources.targetLabel(target: SendTarget): String = when (target) {
    SendTarget.AllDevices -> getString(R.string.share_all_devices)
    is SendTarget.Device -> target.name
}

/** Where a push came from, or for pushes this phone did not receive, where it went. */
internal fun Resources.originLabel(item: InboxItem): String {
    if (!item.receivedByMe) {
        return getString(R.string.inbox_to, item.push.recipients.joinToString { it.deviceName })
    }
    val sender = item.push.sender
    return when {
        sender.kind == Sender.Kind.WEB -> getString(R.string.inbox_from_web)
        sender.kind == Sender.Kind.AUTOMATION -> getString(R.string.inbox_from_automation, sender.deviceName.orEmpty())
        sender.deviceName != null -> getString(R.string.inbox_from_device, sender.deviceName)
        else -> getString(R.string.inbox_from_removed)
    }
}

internal fun Context.openWebLink(uri: Uri) {
    try {
        startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, R.string.push_no_browser, Toast.LENGTH_SHORT).show()
    }
}

/** Opens a downloaded file in whichever app handles its type. */
internal fun Context.openFile(uri: Uri, mediaType: String) {
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mediaType).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        startActivity(view)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, R.string.file_no_app, Toast.LENGTH_SHORT).show()
    }
}

internal fun Context.copyText(text: String) {
    getSystemService<ClipboardManager>()?.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
    // Android 13 and later confirm copies themselves.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(this, R.string.push_copied, Toast.LENGTH_SHORT).show()
    }
}
