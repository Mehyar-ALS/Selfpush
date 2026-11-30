package mby.selfpush.inbox

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.os.Build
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
internal fun InboxPush.displayTitle(): String = displayTitle(type, title, body, url)

internal fun OutgoingPush.displayTitle(): String = displayTitle(type, title, body, url)

/** The text under the title: what [displayTitle] did not already show. */
internal fun InboxPush.preview(): String = preview(type, title, body, url)

internal fun OutgoingPush.preview(): String = preview(type, title, body, url)

private fun displayTitle(type: PushType, title: String, body: String, url: String?): String = title.ifBlank {
    when (type) {
        PushType.LINK -> url?.let { runCatching { URI(it).host }.getOrNull() ?: it }.orEmpty()
        PushType.NOTE -> body.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }
}

private fun preview(type: PushType, title: String, body: String, url: String?): String = when (type) {
    PushType.LINK -> body.ifBlank { url.orEmpty() }
    PushType.NOTE -> if (title.isNotBlank()) body else body.trim().substringAfter('\n', "").trim()
}

/** The push's link, only if it is a web address: anything else is not opened. */
internal fun InboxPush.webLink(): Uri? =
    url?.toUri()?.takeIf { it.scheme == "https" || it.scheme == "http" }

internal fun Resources.typeLabel(push: InboxPush): String = typeLabel(push.type)

internal fun Resources.typeLabel(type: PushType): String =
    getString(if (type == PushType.LINK) R.string.push_type_link else R.string.push_type_note)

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

internal fun Context.copyText(text: String) {
    getSystemService<ClipboardManager>()?.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
    // Android 13 and later confirm copies themselves.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(this, R.string.push_copied, Toast.LENGTH_SHORT).show()
    }
}
