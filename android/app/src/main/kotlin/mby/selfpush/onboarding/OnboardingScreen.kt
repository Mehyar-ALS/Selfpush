package mby.selfpush.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import mby.selfpush.R
import mby.selfpush.core.data.EnrollFailure
import mby.selfpush.core.model.SignOutReason
import mby.selfpush.navigation.IncomingLink

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingScreen(
    signOutReason: SignOutReason?,
    incomingLink: IncomingLink?,
    onLinkConsumed: () -> Unit,
    viewModel: OnboardingViewModel = hiltViewModel(),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()

    LaunchedEffect(incomingLink) {
        if (incomingLink != null) {
            viewModel.prefill(incomingLink.link)
            onLinkConsumed()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { TopAppBar(title = { Text(stringResource(R.string.onboarding_title)) }) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (signOutReason != null) {
                SignOutNotice(signOutReason, onDismiss = viewModel::dismissSignOutReason)
            }
            val serverUrl = ui.serverUrl
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Text(
                    stringResource(R.string.onboarding_intro),
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val serverInvalid = ui.server.isNotBlank() && serverUrl == null
                    OutlinedTextField(
                        value = ui.server,
                        onValueChange = viewModel::onServerChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !ui.busy,
                        label = { Text(stringResource(R.string.onboarding_server)) },
                        placeholder = { Text(stringResource(R.string.onboarding_server_placeholder)) },
                        supportingText = {
                            Text(
                                when {
                                    serverInvalid -> stringResource(R.string.onboarding_server_invalid)
                                    serverUrl != null -> stringResource(
                                        R.string.onboarding_server_target,
                                        serverUrl.displayHost(),
                                    )
                                    else -> stringResource(R.string.onboarding_server_hint)
                                },
                            )
                        },
                        isError = serverInvalid,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next,
                        ),
                    )

                    val keyInvalid = keyLooksWrong(ui.key)
                    OutlinedTextField(
                        value = ui.key,
                        onValueChange = viewModel::onKeyChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !ui.busy,
                        label = { Text(stringResource(R.string.onboarding_key)) },
                        supportingText = {
                            Text(stringResource(if (keyInvalid) R.string.onboarding_key_invalid else R.string.onboarding_key_hint))
                        },
                        isError = keyInvalid,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Next,
                        ),
                    )

                    OutlinedTextField(
                        value = ui.deviceName,
                        onValueChange = viewModel::onNameChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !ui.busy,
                        label = { Text(stringResource(R.string.onboarding_name)) },
                        supportingText = {
                            Text(
                                stringResource(
                                    if (ui.nameValid) R.string.onboarding_name_hint
                                    else R.string.onboarding_name_invalid,
                                ),
                            )
                        },
                        isError = !ui.nameValid,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    )
                }
            }

            ui.failure?.let { ErrorText(stringResource(it.message())) }
            if (ui.linkRejected) ErrorText(stringResource(R.string.onboarding_link_rejected))

            Button(
                onClick = viewModel::enroll,
                enabled = ui.canSubmit,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                shape = CircleShape,
            ) {
                if (ui.busy) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Text(
                        if (serverUrl != null) stringResource(R.string.onboarding_submit_to, serverUrl.displayHost())
                        else stringResource(R.string.onboarding_submit),
                    )
                }
            }
        }
    }
}

@Composable
private fun SignOutNotice(reason: SignOutReason, onDismiss: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    ) {
        Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 8.dp, bottom = 4.dp)) {
            Text(
                stringResource(
                    when (reason) {
                        SignOutReason.REVOKED -> R.string.signed_out_revoked
                        SignOutReason.REMOVED -> R.string.signed_out_removed
                        SignOutReason.CREDENTIAL_LOST -> R.string.signed_out_credential_lost
                    },
                ),
                modifier = Modifier.padding(end = 8.dp),
            )
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.onboarding_dismiss))
            }
        }
    }
}

@Composable
private fun ErrorText(text: String) {
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

/** True once the typed key cannot become valid; a partly typed key is not an error. */
internal fun keyLooksWrong(value: String): Boolean {
    val stripped = value.uppercase().filterNot { it == '-' || it.isWhitespace() }
    return stripped.length > 32 || stripped.any { it !in 'A'..'Z' && it !in '2'..'7' }
}

/** Hides the usual https:// so the host stands out; plain HTTP stays visible. */
private fun String.displayHost() = removePrefix("https://")

private fun EnrollFailure.message() = when (this) {
    EnrollFailure.INVALID_KEY -> R.string.enroll_invalid_key
    EnrollFailure.KEY_EXPIRED -> R.string.enroll_key_expired
    EnrollFailure.KEY_USED -> R.string.enroll_key_used
    EnrollFailure.KEY_CANCELLED -> R.string.enroll_key_cancelled
    EnrollFailure.RATE_LIMITED -> R.string.enroll_rate_limited
    EnrollFailure.NETWORK -> R.string.enroll_network
    EnrollFailure.NOT_SELFPUSH -> R.string.enroll_not_selfpush
    EnrollFailure.SERVER -> R.string.enroll_server
    EnrollFailure.KEYSTORE -> R.string.enroll_keystore
}
