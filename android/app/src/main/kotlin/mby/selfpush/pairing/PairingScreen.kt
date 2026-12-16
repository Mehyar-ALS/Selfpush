@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package mby.selfpush.pairing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import mby.selfpush.R
import mby.selfpush.core.data.PairingError
import mby.selfpush.core.model.EncryptionPeer
import mby.selfpush.core.model.PeerState
import mby.selfpush.share.ShareTargetColor
import mby.selfpush.ui.clickableRow
import mby.selfpush.ui.readableWidth

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairingScreen(onBack: () -> Unit, viewModel: PairingViewModel = hiltViewModel()) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val inExchange = ui.step != PairingStep.Overview
    BackHandler(enabled = inExchange) { viewModel.backToOverview() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.pairing_title)) },
                navigationIcon = {
                    IconButton(onClick = { if (inExchange) viewModel.backToOverview() else onBack() }) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back))
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .readableWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (val step = ui.step) {
                PairingStep.Overview -> {
                    Overview(ui, viewModel)
                    TestMessages(ui, viewModel)
                }
                is PairingStep.ShowCode -> {
                    Text(stringResource(R.string.pairing_code_body))
                    QrCode(
                        step.code.qrText,
                        stringResource(R.string.pairing_code_qr_description),
                        Modifier.widthIn(max = 480.dp).fillMaxWidth().align(Alignment.CenterHorizontally),
                    )
                    Text(stringResource(R.string.pairing_code_waiting))
                    TextButton(onClick = viewModel::backToOverview) { Text(stringResource(R.string.pairing_cancel)) }
                }
                PairingStep.Scan -> {
                    Text(stringResource(R.string.pairing_scan_help))
                    if (ui.busy) {
                        LoadingIndicator(Modifier.align(Alignment.CenterHorizontally))
                    } else {
                        QrScanner(
                            onScanned = viewModel::onScanned,
                            modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f),
                        )
                    }
                    TextButton(onClick = viewModel::backToOverview) { Text(stringResource(R.string.pairing_cancel)) }
                }
                is PairingStep.Waiting -> {
                    Text(stringResource(R.string.pairing_waiting, step.peerName))
                    LoadingIndicator(Modifier.align(Alignment.CenterHorizontally))
                    TextButton(onClick = viewModel::backToOverview) { Text(stringResource(R.string.pairing_cancel)) }
                }
                is PairingStep.Compare -> {
                    Text(stringResource(R.string.pairing_compare_body, step.check.peerName))
                    Words(step.check.words)
                    CompareButtons(ui.busy, viewModel::confirm, viewModel::wordsDiffer)
                }
                is PairingStep.Paired -> {
                    Text(stringResource(R.string.pairing_done, step.name))
                    Button(onClick = viewModel::backToOverview) { Text(stringResource(R.string.pairing_done_action)) }
                }
                PairingStep.Mismatch -> {
                    Text(stringResource(R.string.pairing_mismatch))
                    Button(onClick = viewModel::backToOverview) { Text(stringResource(R.string.pairing_done_action)) }
                }
                is PairingStep.Failed -> {
                    Text(stringResource(step.error.message()))
                    if (step.retryScan) {
                        Button(onClick = viewModel::scan) { Text(stringResource(R.string.pairing_scan_again)) }
                    }
                    TextButton(onClick = viewModel::backToOverview) { Text(stringResource(R.string.pairing_start_over)) }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.Overview(ui: PairingUiState, viewModel: PairingViewModel) {
    Text(stringResource(R.string.pairing_intro))
    Button(
        onClick = viewModel::showCode,
        enabled = !ui.busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) {
        Text(stringResource(R.string.pairing_show_code))
    }
    OutlinedButton(
        onClick = viewModel::scan,
        enabled = !ui.busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) {
        Text(stringResource(R.string.pairing_scan_code))
    }
    Text(
        stringResource(R.string.pairing_devices_title),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.semantics { heading() },
    )
    val peers = ui.peers
    when {
        ui.peersError != null -> {
            Text(stringResource(ui.peersError.message()))
            TextButton(onClick = viewModel::loadPeers) { Text(stringResource(R.string.home_push_retry)) }
        }
        peers == null -> Text(stringResource(R.string.pairing_devices_loading))
        peers.isEmpty() -> Text(stringResource(R.string.pairing_devices_none))
        else -> PeerList(peers, ui.busy, viewModel)
    }
    Text(stringResource(R.string.pairing_explanation), style = MaterialTheme.typography.bodySmall)
    Text(
        stringResource(R.string.pairing_words_credit),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ColumnScope.TestMessages(ui: PairingUiState, viewModel: PairingViewModel) {
    val inbox by viewModel.inbox.collectAsStateWithLifecycle()
    var text by rememberSaveable { mutableStateOf("") }
    Text(
        stringResource(R.string.encrypted_test_heading),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.semantics { heading() },
    )
    Text(stringResource(R.string.encrypted_test_intro))
    OutlinedTextField(
        value = text,
        onValueChange = { text = it.take(MAX_TEST_LENGTH) },
        label = { Text(stringResource(R.string.encrypted_test_label)) },
        modifier = Modifier.fillMaxWidth(),
    )
    Button(
        onClick = { viewModel.sendTest(text) },
        enabled = !ui.busy && text.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.encrypted_test_send))
    }
    when (val sent = ui.testSend) {
        null -> Unit
        is TestSend.Sent -> Text(stringResource(R.string.encrypted_test_sent, sent.to.joinToString(", ")))
        is TestSend.Failed -> Text(stringResource(sent.error.message()))
    }
    if (inbox.messages.isNotEmpty() || inbox.rejected > 0) {
        Text(
            stringResource(R.string.encrypted_test_received),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() },
        )
        inbox.messages.forEach { message ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(message.senderName, style = MaterialTheme.typography.labelLarge)
                    Text(message.text)
                }
            }
        }
        if (inbox.rejected > 0) {
            Text(pluralStringResource(R.plurals.encrypted_test_rejected, inbox.rejected, inbox.rejected))
        }
        TextButton(onClick = viewModel::clearMessages) { Text(stringResource(R.string.encrypted_test_clear)) }
    }
}

private const val MAX_TEST_LENGTH = 500

@Composable
private fun PeerList(peers: List<EncryptionPeer>, busy: Boolean, viewModel: PairingViewModel) {
    val shareColors by viewModel.shareColors.collectAsStateWithLifecycle()
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val (paired, notPaired) = peers.partition { it.state == PeerState.PAIRED }

    PeerGroup(paired, stringResource(R.string.pairing_status_paired), shareColors) { selectedId = it }
    PeerGroup(
        notPaired.sortedBy { it.state == PeerState.UNAVAILABLE },
        stringResource(R.string.pairing_status_not_paired),
        shareColors,
    ) { selectedId = it }

    peers.firstOrNull { it.deviceId == selectedId }?.let { peer ->
        val pairedBy = peer.pairedBy
        val explanation = if (peer.state == PeerState.PAIRED && pairedBy != null) {
            stringResource(R.string.pairing_state_paired_by, pairedBy)
        } else {
            stringResource(peer.state.message())
        }
        // Active paired devices would be accepted again through vouching.
        val canForget = peer.state == PeerState.KEYS_CHANGED || peer.state == PeerState.UNAVAILABLE
        AlertDialog(
            onDismissRequest = { selectedId = null },
            title = { Text(peer.name) },
            text = { Text(explanation, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(onClick = { selectedId = null }) {
                    Text(stringResource(R.string.pairing_done_action))
                }
            },
            dismissButton = if (canForget) {
                {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            selectedId = null
                            viewModel.forget(peer.deviceId)
                        },
                    ) { Text(stringResource(R.string.pairing_forget_action)) }
                }
            } else {
                null
            },
        )
    }
}

@Composable
private fun PeerGroup(
    peers: List<EncryptionPeer>,
    title: String,
    shareColors: Map<String, String>,
    onSelect: (String) -> Unit,
) {
    if (peers.isEmpty()) return

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() },
        )
        peers.forEach { peer ->
            Card(Modifier.fillMaxWidth()) {
                ListItem(
                    headlineContent = { Text(peer.name) },
                    leadingContent = {
                        val color = ShareTargetColor.fromId(shareColors[peer.deviceId])
                        Surface(shape = CircleShape, color = Color(color.background), contentColor = Color.White) {
                            Icon(
                                painterResource(R.drawable.ic_smartphone),
                                contentDescription = null,
                                modifier = Modifier.size(40.dp).padding(8.dp),
                            )
                        }
                    },
                    supportingContent = {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val pairedBy = peer.pairedBy
                            Text(
                                if (peer.state == PeerState.PAIRED && pairedBy != null) {
                                    stringResource(R.string.pairing_summary_paired_by, pairedBy)
                                } else {
                                    stringResource(peer.state.summary())
                                },
                            )
                            PeerStatus(peer.state)
                        }
                    },
                    trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    modifier = Modifier.heightIn(min = 48.dp).clickableRow { onSelect(peer.deviceId) },
                )
            }
        }
    }
}

@Composable
private fun PeerStatus(state: PeerState) {
    val colors = MaterialTheme.colorScheme
    when (state) {
        PeerState.PAIRED, PeerState.KEYS_CHANGED -> {
            val paired = state == PeerState.PAIRED
            val tint = if (paired) colors.primary else colors.error
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painterResource(if (paired) R.drawable.ic_check else R.drawable.ic_warning),
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    stringResource(if (paired) R.string.pairing_status_paired else R.string.pairing_status_keys_changed),
                    color = tint,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        else -> Surface(
            shape = CircleShape,
            color = colors.surfaceContainer,
            contentColor = colors.onSurfaceVariant,
            border = BorderStroke(1.dp, colors.outline),
        ) {
            Text(
                stringResource(R.string.pairing_status_not_paired),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
    }
}

private fun PeerState.summary() = when (this) {
    PeerState.PAIRED -> R.string.pairing_summary_paired
    PeerState.UNPAIRED -> R.string.pairing_summary_unpaired
    PeerState.NOT_READY -> R.string.pairing_summary_not_ready
    PeerState.KEYS_CHANGED -> R.string.pairing_summary_keys_changed
    PeerState.UNAVAILABLE -> R.string.pairing_summary_unavailable
}

@Composable
private fun Words(words: List<String>) {
    Card(Modifier.fillMaxWidth()) {
        Text(
            words.joinToString("  "),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@Composable
private fun CompareButtons(busy: Boolean, onMatch: () -> Unit, onDiffer: () -> Unit) {
    Button(onClick = onMatch, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.pairing_words_match))
    }
    OutlinedButton(onClick = onDiffer, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.pairing_words_differ))
    }
}

private fun PeerState.message() = when (this) {
    PeerState.PAIRED -> R.string.pairing_state_paired
    PeerState.UNPAIRED -> R.string.pairing_state_unpaired
    PeerState.NOT_READY -> R.string.pairing_state_not_ready
    PeerState.KEYS_CHANGED -> R.string.pairing_state_keys_changed
    PeerState.UNAVAILABLE -> R.string.pairing_state_unavailable
}

private fun PairingError.message() = when (this) {
    PairingError.NOT_READY -> R.string.pairing_error_not_ready
    PairingError.UNAVAILABLE -> R.string.pairing_error_unavailable
    PairingError.NEEDS_ONE_ACCOUNT -> R.string.home_encryption_one_account
    PairingError.PEER_UNAVAILABLE -> R.string.pairing_error_peer_unavailable
    PairingError.KEYS_CHANGED -> R.string.pairing_state_keys_changed
    PairingError.OWN_KEYS_DIFFER -> R.string.pairing_error_own_keys
    PairingError.NO_RECIPIENTS -> R.string.encrypted_test_no_recipients
    PairingError.NOT_A_PAIRING_CODE -> R.string.pairing_error_not_a_code
    PairingError.WRONG_STEP -> R.string.pairing_error_wrong_step
    PairingError.WRONG_SERVER -> R.string.pairing_error_wrong_server
    PairingError.WRONG_ACCOUNT -> R.string.pairing_error_wrong_account
    PairingError.NOT_FOR_THIS_DEVICE -> R.string.pairing_error_not_for_this_device
    PairingError.WRONG_OFFER -> R.string.pairing_error_wrong_offer
    PairingError.EXPIRED -> R.string.pairing_error_expired
    PairingError.KEYS_DIFFER -> R.string.pairing_error_keys_differ
    PairingError.INVALID -> R.string.pairing_error_invalid
    PairingError.ALREADY_USED -> R.string.pairing_error_already_used
}
