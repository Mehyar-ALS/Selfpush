@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package mby.selfpush.inbox

import android.content.res.Resources
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import mby.selfpush.R
import mby.selfpush.core.model.DeliveryState
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.PushFile
import mby.selfpush.core.model.Recipient
import mby.selfpush.ui.pushContainerKey
import mby.selfpush.ui.readableWidth
import mby.selfpush.ui.sharedContainer

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PushDetailScreen(
    pushId: String,
    onBack: () -> Unit,
    viewModel: PushDetailViewModel = hiltViewModel<PushDetailViewModel, PushDetailViewModel.Factory>(
        creationCallback = { it.create(pushId) },
    ),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val download by viewModel.download.collectAsStateWithLifecycle()
    val resources = LocalResources.current

    Scaffold(
        // Grows out of the push's card in the inbox, and shrinks back into it.
        modifier = Modifier.sharedContainer(pushContainerKey(pushId), MaterialTheme.shapes.large),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text((ui as? PushDetailUiState.Shown)?.let { resources.typeLabel(it.item.push) }.orEmpty()) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back))
                    }
                },
            )
        },
    ) { innerPadding ->
        val modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .readableWidth()
        when (val state = ui) {
            PushDetailUiState.Loading -> Unit
            PushDetailUiState.Missing -> Text(
                stringResource(R.string.detail_missing),
                modifier = modifier.padding(16.dp),
            )
            is PushDetailUiState.Shown -> PushContent(state.item, state.myDeviceId, download, viewModel::download, modifier)
        }
    }
}

@Composable
private fun PushContent(
    item: InboxItem,
    myDeviceId: String,
    download: DownloadState,
    onDownload: (PushFile) -> Unit,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val push = item.push
    val link = push.webLink()
    val now by rememberNow()

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            SelectionContainer {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (push.title.isNotBlank()) {
                        Text(push.title, style = MaterialTheme.typography.headlineSmall)
                    }
                    push.url?.let {
                        Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
                    }
                    if (push.body.isNotBlank()) {
                        Text(push.body, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
        push.file?.let { FileCard(it, download, now, onDownload = { onDownload(it) }) }
        Text(
            stringResource(R.string.detail_meta, resources.originLabel(item), resources.relativeTime(push.createdAt, now)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val canCopy = push.copyText.isNotBlank()
        if (link != null || canCopy) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (link != null) {
                    Button(onClick = { context.openWebLink(link) }) { Text(stringResource(R.string.push_open_link)) }
                    OutlinedButton(onClick = { context.copyText(push.copyText) }) { Text(stringResource(R.string.push_copy)) }
                } else if (push.file != null) {
                    // The file's own buttons come first.
                    OutlinedButton(onClick = { context.copyText(push.copyText) }) { Text(stringResource(R.string.push_copy)) }
                } else {
                    Button(onClick = { context.copyText(push.copyText) }) { Text(stringResource(R.string.push_copy)) }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.detail_delivery), style = MaterialTheme.typography.titleMedium)
                for (recipient in push.recipients) {
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            if (recipient.deviceId == myDeviceId) {
                                stringResource(R.string.detail_this_phone, recipient.deviceName)
                            } else {
                                recipient.deviceName
                            },
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            resources.deliveryLabel(recipient, now),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (recipient.state == DeliveryState.FAILED) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
    }
}

/** The file of a file push: its name and size, and Download, then Open once it is saved. */
@Composable
private fun FileCard(file: PushFile, download: DownloadState, now: Instant, onDownload: () -> Unit) {
    val context = LocalContext.current
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(file.name, style = MaterialTheme.typography.titleMedium)
            Text(
                Formatter.formatShortFileSize(context, file.size),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // Announced as it changes, since the button that started it is gone.
            Column(
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    download is DownloadState.Saved -> {
                        Text(stringResource(R.string.file_saved), style = MaterialTheme.typography.bodyMedium)
                        Button(onClick = { context.openFile(download.uri, download.mediaType) }) {
                            Text(stringResource(R.string.file_open))
                        }
                    }
                    download == DownloadState.Expired || !file.availableAt(now) -> Text(
                        stringResource(R.string.file_expired),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    download == DownloadState.Running -> Row(verticalAlignment = Alignment.CenterVertically) {
                        LoadingIndicator(Modifier.size(24.dp))
                        Text(
                            stringResource(R.string.file_downloading),
                            Modifier.padding(start = 12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    else -> {
                        if (download is DownloadState.Failed) {
                            Text(
                                download.reason?.let { stringResource(R.string.file_download_failed, it) }
                                    ?: stringResource(R.string.file_download_failed_network),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Button(onClick = onDownload) { Text(stringResource(R.string.file_download)) }
                    }
                }
            }
        }
    }
}

/** How far a push got to one device, matching recipientStatus on the website. */
private fun Resources.deliveryLabel(recipient: Recipient, now: Instant): String {
    recipient.fetchedAt?.let { return getString(R.string.recipient_received, relativeTime(it, now)) }
    val error = recipient.lastError?.takeIf { it.isNotBlank() }
    return when (recipient.state) {
        DeliveryState.SENT -> getString(R.string.recipient_sent)
        DeliveryState.PENDING if recipient.attempts > 0 ->
            error?.let { getString(R.string.recipient_retrying_error, it) } ?: getString(R.string.recipient_retrying)
        DeliveryState.PENDING -> getString(R.string.recipient_pending)
        DeliveryState.NO_ENDPOINT -> getString(R.string.recipient_no_endpoint)
        DeliveryState.FAILED ->
            error?.let { getString(R.string.recipient_failed_error, it) } ?: getString(R.string.recipient_failed)
    }
}
