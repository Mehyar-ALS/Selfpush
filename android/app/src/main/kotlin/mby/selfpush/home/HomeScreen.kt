package mby.selfpush.home

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import mby.selfpush.R
import mby.selfpush.core.model.PushProblem
import mby.selfpush.core.model.PushStatus
import mby.selfpush.core.push.DistributorState

private const val DISTRIBUTORS_URL = "https://unifiedpush.org/users/distributors/"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    requestNotifications: Boolean,
    onNotificationsRequested: () -> Unit,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val snackbar = remember { SnackbarHostState() }

    var notificationsEnabled by remember { mutableStateOf(true) }
    var permissionDenied by rememberSaveable { mutableStateOf(false) }
    var confirmRemove by rememberSaveable { mutableStateOf(false) }

    LifecycleResumeEffect(activity) {
        notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        activity?.let(viewModel::onResume)
        onPauseOrDispose { }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notificationsEnabled = granted
        permissionDenied = !granted
    }
    val askForNotifications = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !permissionDenied) {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            // After a denial Android stops showing the prompt, so send the user to settings.
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
        }
    }

    // Asked in context, right after the first enrollment (android-plan.md section 7).
    LaunchedEffect(requestNotifications) {
        if (requestNotifications) {
            onNotificationsRequested()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !NotificationManagerCompat.from(context).areNotificationsEnabled()
            ) {
                permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    val removeFailedText = stringResource(R.string.home_remove_failed)
    LaunchedEffect(ui.removeFailed) {
        if (ui.removeFailed) {
            snackbar.showSnackbar(removeFailedText)
            viewModel.dismissRemoveFailure()
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (ui.accountDisabled) {
                Notice(stringResource(R.string.home_account_disabled), error = true)
            }

            ui.session?.let { session ->
                Section(stringResource(R.string.home_device_title)) {
                    Text(stringResource(R.string.home_device_summary, session.deviceName, session.username))
                    Text(
                        session.server,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Section(stringResource(R.string.home_push_title)) {
                PushContent(
                    push = ui.push,
                    distributor = ui.distributor,
                    onRetry = { activity?.let(viewModel::connect) },
                    onChoose = { activity?.let(viewModel::chooseDistributor) },
                    onShowDistributors = { uriHandler.openUri(DISTRIBUTORS_URL) },
                )
            }

            if (!notificationsEnabled) {
                Section(stringResource(R.string.home_notifications_title)) {
                    Text(stringResource(R.string.home_notifications_body))
                    Button(onClick = askForNotifications) {
                        Text(stringResource(R.string.home_notifications_action))
                    }
                }
            }

            OutlinedButton(
                onClick = { confirmRemove = true },
                enabled = !ui.removing,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(stringResource(R.string.home_remove))
            }
        }
    }

    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text(stringResource(R.string.home_remove_title)) },
            text = { Text(stringResource(R.string.home_remove_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRemove = false
                        viewModel.removeDevice()
                    },
                ) { Text(stringResource(R.string.home_remove_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) { Text(stringResource(R.string.home_remove_cancel)) }
            },
        )
    }
}

@Composable
private fun PushContent(
    push: PushStatus,
    distributor: DistributorState?,
    onRetry: () -> Unit,
    onChoose: () -> Unit,
    onShowDistributors: () -> Unit,
) {
    val problem = push.problem
    when {
        problem is PushProblem.EndpointRejected -> {
            Text(stringResource(R.string.home_push_rejected, problem.message))
            Button(onClick = onRetry) { Text(stringResource(R.string.home_push_retry)) }
        }
        problem is PushProblem.DistributorFailed -> {
            Text(stringResource(R.string.home_push_failed, problem.reason))
            Button(onClick = onRetry) { Text(stringResource(R.string.home_push_retry)) }
        }
        push.registeredWithServer -> {
            val name = (distributor as? DistributorState.Ready)?.label
            Text(
                if (name != null) stringResource(R.string.home_push_ready, name)
                else stringResource(R.string.home_push_ready_unknown),
            )
            push.lastHintAtMillis?.let {
                Text(
                    stringResource(R.string.home_push_last_hint, DateUtils.getRelativeTimeSpanString(it).toString()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        push.endpoint != null -> Text(stringResource(R.string.home_push_sending))
        distributor == null -> Text(stringResource(R.string.home_push_checking))
        distributor is DistributorState.Ready ->
            Text(stringResource(R.string.home_push_connecting, distributor.label))
        distributor == DistributorState.NeedsChoice -> {
            Text(stringResource(R.string.home_push_choose))
            Button(onClick = onChoose) { Text(stringResource(R.string.home_push_choose_action)) }
        }
        else -> {
            Text(stringResource(R.string.home_push_none))
            Button(onClick = onShowDistributors) { Text(stringResource(R.string.home_push_none_action)) }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Notice(text: String, error: Boolean) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = if (error) {
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            )
        } else {
            CardDefaults.cardColors()
        },
    ) {
        Text(text, modifier = Modifier.padding(16.dp))
    }
}
