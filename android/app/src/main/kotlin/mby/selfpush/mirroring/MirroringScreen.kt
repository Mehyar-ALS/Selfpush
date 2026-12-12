package mby.selfpush.mirroring

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import mby.selfpush.R
import mby.selfpush.ui.SettingsGroup
import mby.selfpush.ui.SettingsRow
import mby.selfpush.ui.SettingsSwitchRow
import mby.selfpush.ui.clickableRow
import mby.selfpush.ui.readableWidth
import mby.selfpush.ui.rememberNotificationAccess

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MirroringScreen(onOpenApps: () -> Unit, viewModel: MirroringViewModel = hiltViewModel()) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val notifications = rememberNotificationAccess()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var disclosure by rememberSaveable { mutableStateOf(false) }
    var smsBlocked by rememberSaveable { mutableStateOf(false) }
    val smsPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val granted = SMS_PERMISSIONS.all { result[it] == true || context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        smsBlocked = !granted
        viewModel.setShareSms(granted)
    }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    LifecycleResumeEffect(Unit) {
        viewModel.refreshAccess()
        onPauseOrDispose { }
    }

    fun openAccessSettings() {
        val detail = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val intent = if (detail) {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, viewModel.listener.flattenToString())
        } else {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        }
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    val testPosted = stringResource(R.string.mirror_test_posted)
    val testOff = stringResource(R.string.mirror_test_off)
    val testNoNotifications = stringResource(R.string.mirror_test_notifications_off)

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(title = { Text(stringResource(R.string.tab_mirroring)) }, scrollBehavior = scrollBehavior)
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { innerPadding ->
        if (!ui.loaded) return@Scaffold
        val settings = ui.settings
        val canSend = !viewModel.unsupported
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .readableWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StatusCard(
                problem = ui.problem,
                settingsOn = settings.sendEnabled,
                apps = settings.allowedPackages.size,
                phones = ui.pairedCount,
                onGrant = { disclosure = true },
                onChooseApps = onOpenApps,
            )

            SettingsGroup(
                stringResource(R.string.mirror_send_section),
                rows = listOf(
                    {
                        SettingsSwitchRow(
                            stringResource(R.string.mirror_send),
                            checked = settings.sendEnabled,
                            enabled = canSend,
                            supporting = stringResource(if (settings.sendEnabled) R.string.mirror_send_on else R.string.mirror_send_off),
                            onCheckedChange = { on ->
                                viewModel.setSend(on)
                                if (on && !ui.accessGranted) disclosure = true
                            },
                        )
                    },
                    {
                        SettingsRow(
                            stringResource(R.string.mirror_apps),
                            supporting = if (settings.allowedPackages.isEmpty()) {
                                stringResource(R.string.mirror_apps_none)
                            } else {
                                pluralStringResource(R.plurals.mirror_apps_chosen, settings.allowedPackages.size, settings.allowedPackages.size)
                            },
                            trailing = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                            modifier = Modifier.clickableRow(enabled = canSend, onClick = onOpenApps),
                        )
                    },
                    {
                        SettingsSwitchRow(
                            stringResource(R.string.mirror_skip_silent),
                            checked = settings.skipSilent,
                            enabled = canSend,
                            supporting = stringResource(R.string.mirror_skip_silent_help),
                            onCheckedChange = { viewModel.setSkipSilent(it) },
                        )
                    },
                    {
                        SettingsSwitchRow(
                            stringResource(R.string.mirror_allow_actions),
                            checked = settings.allowActions,
                            enabled = canSend,
                            supporting = stringResource(R.string.mirror_allow_actions_help),
                            onCheckedChange = { viewModel.setAllowActions(it) },
                        )
                    },
                    {
                        SettingsRow(
                            stringResource(R.string.mirror_test),
                            supporting = stringResource(R.string.mirror_test_help),
                            modifier = Modifier.clickableRow(enabled = canSend) {
                                scope.launch {
                                    val message = when (viewModel.sendTest()) {
                                        TestResult.POSTED -> testPosted
                                        TestResult.MIRRORING_OFF -> testOff
                                        TestResult.NOTIFICATIONS_OFF -> testNoNotifications.also { notifications.request() }
                                    }
                                    snackbar.showSnackbar(message)
                                }
                            },
                        )
                    },
                ),
            )

            if (viewModel.smsCapable) {
                val shared = settings.smsShared && ui.smsGranted
                SettingsGroup(
                    stringResource(R.string.sms_section),
                    rows = listOf(
                        {
                            SettingsSwitchRow(
                                stringResource(R.string.sms_share),
                                checked = shared,
                                supporting = stringResource(if (shared) R.string.sms_share_on else R.string.sms_share_help),
                                onCheckedChange = { on ->
                                    if (on) {
                                        smsPermissions.launch((SMS_PERMISSIONS + SMS_OPTIONAL_PERMISSIONS).toTypedArray())
                                    } else {
                                        smsBlocked = false
                                        viewModel.setShareSms(false)
                                    }
                                },
                            )
                        },
                    ),
                )
                if (smsBlocked || (settings.smsShared && !ui.smsGranted)) {
                    SmsBlockedCard(onOpenAppInfo = {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                        )
                    })
                }
            }

            SettingsGroup(
                stringResource(R.string.mirror_show_section),
                rows = listOf(
                    {
                        SettingsSwitchRow(
                            stringResource(R.string.mirror_show),
                            checked = settings.showFromOthers,
                            supporting = stringResource(R.string.mirror_show_help),
                            onCheckedChange = { on ->
                                viewModel.setShow(on)
                                if (on && !notifications.enabled) notifications.request()
                            },
                        )
                    },
                    {
                        SettingsRow(
                            stringResource(R.string.mirror_sound),
                            supporting = stringResource(R.string.mirror_sound_help),
                            trailing = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                            modifier = Modifier.clickableRow {
                                context.startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                                )
                            },
                        )
                    },
                ),
            )
        }
    }

    if (disclosure) {
        AlertDialog(
            onDismissRequest = { disclosure = false },
            icon = { Icon(painterResource(R.drawable.ic_lock), contentDescription = null) },
            title = { Text(stringResource(R.string.mirror_disclosure_title)) },
            text = { Text(stringResource(R.string.mirror_disclosure_body)) },
            confirmButton = {
                TextButton(onClick = {
                    disclosure = false
                    openAccessSettings()
                }) { Text(stringResource(R.string.mirror_disclosure_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { disclosure = false }) { Text(stringResource(R.string.mirror_disclosure_cancel)) }
            },
        )
    }
}

/**
 * Android refused the SMS permissions. For an app installed from a file it
 * does so without asking, as a "restricted setting", until the user allows it.
 */
@Composable
private fun SmsBlockedCard(onOpenAppInfo: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ),
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
                Icon(painterResource(R.drawable.ic_warning), contentDescription = null, modifier = Modifier.size(24.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.sms_blocked_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.sms_blocked_body), style = MaterialTheme.typography.bodyMedium)
                }
            }
            FilledTonalButton(onClick = onOpenAppInfo, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.sms_blocked_open))
            }
        }
    }
}

/** The card at the top: what mirroring does, or what is stopping it. */
@Composable
private fun StatusCard(
    problem: MirrorProblem?,
    settingsOn: Boolean,
    apps: Int,
    phones: Int,
    onGrant: () -> Unit,
    onChooseApps: () -> Unit,
) {
    val warning = problem != null && problem != MirrorProblem.NOT_PAIRED
    val colors = if (warning) {
        // Something to do, not an error: the tertiary accent, as Android's own settings use.
        CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        )
    } else {
        CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
    val text = when (problem) {
        MirrorProblem.UNSUPPORTED -> stringResource(R.string.mirror_status_unsupported)
        MirrorProblem.NOT_PAIRED -> stringResource(R.string.mirror_status_not_paired)
        MirrorProblem.NO_ACCESS -> stringResource(R.string.mirror_status_no_access)
        MirrorProblem.NO_APPS -> stringResource(R.string.mirror_status_no_apps)
        null -> if (settingsOn) {
            pluralStringResource(R.plurals.mirror_status_on, phones, apps, phones)
        } else {
            stringResource(R.string.mirror_status_intro)
        }
    }
    Card(colors = colors, shape = MaterialTheme.shapes.extraLarge) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painterResource(if (warning) R.drawable.ic_warning else R.drawable.ic_lock),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
                Text(text, style = MaterialTheme.typography.bodyLarge)
            }
            when (problem) {
                MirrorProblem.NO_ACCESS -> FilledTonalButton(onClick = onGrant, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(R.string.mirror_status_grant))
                }
                MirrorProblem.NO_APPS -> FilledTonalButton(onClick = onChooseApps, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(R.string.mirror_status_choose))
                }
                else -> Unit
            }
        }
    }
}
