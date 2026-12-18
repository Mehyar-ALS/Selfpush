@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package mby.selfpush.onboarding

import androidx.compose.foundation.Image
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
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import mby.selfpush.R
import mby.selfpush.core.data.EnrollFailure
import mby.selfpush.core.model.SignOutReason
import mby.selfpush.navigation.IncomingLink
import mby.selfpush.ui.readableWidth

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

    SignInForm(
        ui, signOutReason, viewModel::dismissSignOutReason, viewModel::onServerChange,
        viewModel::onKeyChange, viewModel::onNameChange, viewModel::enroll,
    )
}

@Composable
internal fun SignInForm(
    ui: OnboardingUiState,
    signOutReason: SignOutReason?,
    onDismiss: () -> Unit,
    onServerChange: (String) -> Unit,
    onKeyChange: (String) -> Unit,
    onNameChange: (String) -> Unit,
    onEnroll: () -> Unit,
) {
    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .readableWidth()
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (signOutReason != null) {
                SignOutNotice(signOutReason, onDismiss = onDismiss)
            }
            val serverUrl = ui.serverUrl
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Image(painterResource(R.drawable.flight), contentDescription = null, modifier = Modifier.size(112.dp, 92.dp))
                Text(stringResource(R.string.onboarding_title), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                Text(
                    stringResource(R.string.onboarding_intro),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
            ) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val serverInvalid = ui.server.isNotBlank() && serverUrl == null
                    OutlinedTextField(
                        shape = MaterialTheme.shapes.small,
                        value = ui.server,
                        onValueChange = onServerChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !ui.busy,
                        label = { Text(stringResource(R.string.onboarding_server)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_desktop), contentDescription = null) },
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
                        shape = MaterialTheme.shapes.small,
                        value = ui.key,
                        onValueChange = onKeyChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !ui.busy,
                        label = { Text(stringResource(R.string.onboarding_key)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_lock), contentDescription = null) },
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
                        shape = MaterialTheme.shapes.small,
                        value = ui.deviceName,
                        onValueChange = onNameChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !ui.busy,
                        label = { Text(stringResource(R.string.onboarding_name)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_smartphone), contentDescription = null) },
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
                onClick = onEnroll,
                enabled = ui.canSubmit,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                if (ui.busy) {
                    LoadingIndicator(Modifier.size(28.dp), color = LocalContentColor.current)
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
