package mby.selfpush.pairing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (val step = ui.step) {
                PairingStep.Overview -> Overview(ui, viewModel)
                is PairingStep.ShowOffer -> {
                    Text(stringResource(R.string.pairing_offer_body, step.pairing.peerName))
                    QrCode(
                        step.pairing.qrText,
                        stringResource(R.string.pairing_offer_qr_description),
                        Modifier.widthIn(max = 480.dp).fillMaxWidth().align(Alignment.CenterHorizontally),
                    )
                    Text(stringResource(R.string.pairing_offer_next, step.pairing.peerName))
                    Button(onClick = viewModel::scanReply, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.pairing_scan_reply))
                    }
                    TextButton(onClick = viewModel::backToOverview) { Text(stringResource(R.string.pairing_cancel)) }
                }
                is PairingStep.Scan -> {
                    Text(
                        stringResource(
                            if (step.forReply) R.string.pairing_scan_reply_help else R.string.pairing_scan_offer_help,
                        ),
                    )
                    if (ui.busy) {
                        CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                    } else {
                        QrScanner(
                            onScanned = viewModel::onScanned,
                            modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f),
                        )
                    }
                    TextButton(onClick = viewModel::backToOverview) { Text(stringResource(R.string.pairing_cancel)) }
                }
                is PairingStep.ShowReply -> {
                    Text(stringResource(R.string.pairing_reply_body, step.check.peerName))
                    step.check.replyQrText?.let {
                        QrCode(
                            it,
                            stringResource(R.string.pairing_reply_qr_description),
                            Modifier.widthIn(max = 480.dp).fillMaxWidth().align(Alignment.CenterHorizontally),
                        )
                    }
                    Words(step.check.words)
                    Text(stringResource(R.string.pairing_reply_compare, step.check.peerName))
                    CompareButtons(ui.busy, viewModel::confirm, viewModel::wordsDiffer)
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
                        Button(onClick = viewModel::scanAgain) { Text(stringResource(R.string.pairing_scan_again)) }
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
    Button(onClick = viewModel::scanOffer, enabled = !ui.busy, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.pairing_scan_offer))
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
        else -> peers.forEach { peer -> PeerCard(peer, ui.busy, viewModel) }
    }
    Text(
        stringResource(R.string.pairing_words_credit),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun PeerCard(peer: EncryptionPeer, busy: Boolean, viewModel: PairingViewModel) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(peer.name, style = MaterialTheme.typography.titleSmall)
            Text(stringResource(peer.state.message()))
            when (peer.state) {
                PeerState.UNPAIRED -> Button(onClick = { viewModel.offerTo(peer.deviceId) }, enabled = !busy) {
                    Text(stringResource(R.string.pairing_pair_action))
                }
                PeerState.PAIRED, PeerState.KEYS_CHANGED, PeerState.UNAVAILABLE ->
                    OutlinedButton(onClick = { viewModel.forget(peer.deviceId) }, enabled = !busy) {
                        Text(stringResource(R.string.pairing_forget_action))
                    }
                PeerState.NOT_READY -> Unit
            }
        }
    }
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
