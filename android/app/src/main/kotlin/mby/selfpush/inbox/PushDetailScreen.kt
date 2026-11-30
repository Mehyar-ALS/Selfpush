package mby.selfpush.inbox

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import mby.selfpush.R
import mby.selfpush.core.model.DeliveryState
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.Recipient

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
    val resources = LocalResources.current

    Scaffold(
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
        when (val state = ui) {
            PushDetailUiState.Loading -> Unit
            PushDetailUiState.Missing -> Text(
                stringResource(R.string.detail_missing),
                modifier = modifier.padding(16.dp),
            )
            is PushDetailUiState.Shown -> PushContent(state.item, state.myDeviceId, modifier)
        }
    }
}

@Composable
private fun PushContent(item: InboxItem, myDeviceId: String, modifier: Modifier) {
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
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
        Text(
            stringResource(R.string.detail_meta, resources.originLabel(item), resources.relativeTime(push.createdAt, now)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (link != null) {
                Button(onClick = { context.openWebLink(link) }) { Text(stringResource(R.string.push_open_link)) }
                OutlinedButton(onClick = { context.copyText(push.copyText) }) { Text(stringResource(R.string.push_copy)) }
            } else {
                Button(onClick = { context.copyText(push.copyText) }) { Text(stringResource(R.string.push_copy)) }
            }
        }

        HorizontalDivider()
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

/** How far a push got to one device, matching recipientStatus on the website. */
private fun Resources.deliveryLabel(recipient: Recipient, now: Instant): String {
    recipient.openedAt?.let { return getString(R.string.recipient_opened, relativeTime(it, now)) }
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
