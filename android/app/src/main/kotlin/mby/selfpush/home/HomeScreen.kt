package mby.selfpush.home

import android.text.format.DateUtils
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import mby.selfpush.BuildConfig
import mby.selfpush.R
import mby.selfpush.core.data.ThemeMode
import mby.selfpush.core.model.AccountDevice
import mby.selfpush.core.model.EncryptionStatus
import mby.selfpush.core.model.PushProblem
import mby.selfpush.core.model.PushStatus
import mby.selfpush.core.push.DistributorState
import mby.selfpush.push.BuiltInConnectionContent
import mby.selfpush.share.ShareTargetColor
import mby.selfpush.ui.SettingsRow
import mby.selfpush.ui.clickableRow
import mby.selfpush.ui.readableWidth
import mby.selfpush.ui.rememberNotificationAccess

private const val DISTRIBUTORS_URL = "https://unifiedpush.org/users/distributors/"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onOpenPairing: () -> Unit,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val theme by viewModel.theme.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    val uriHandler = LocalUriHandler.current
    val snackbar = remember { SnackbarHostState() }
    val notifications = rememberNotificationAccess()

    var confirmRemove by rememberSaveable { mutableStateOf(false) }
    var colorDevice by remember { mutableStateOf<AccountDevice?>(null) }

    LifecycleResumeEffect(activity) {
        activity?.let(viewModel::onResume)
        onPauseOrDispose { }
    }

    val removeFailedText = stringResource(R.string.home_remove_failed)
    val colorFailedText = stringResource(R.string.home_share_color_failed)
    val refreshFailedText = stringResource(R.string.home_share_refresh_failed)
    LaunchedEffect(ui.session?.server, ui.session?.deviceId, ui.accountDisabled) {
        if (ui.session != null && !ui.accountDisabled) viewModel.loadDevices()
        else colorDevice = null
    }
    LaunchedEffect(ui.removeFailed) {
        if (ui.removeFailed) {
            snackbar.showSnackbar(removeFailedText)
            viewModel.dismissRemoveFailure()
        }
    }
    LaunchedEffect(ui.colorSaveFailed) {
        if (ui.colorSaveFailed) {
            snackbar.showSnackbar(colorFailedText)
            viewModel.dismissColorSaveFailure()
        }
    }
    LaunchedEffect(ui.shortcutRefreshFailed) {
        if (ui.shortcutRefreshFailed) {
            snackbar.showSnackbar(refreshFailedText)
            viewModel.dismissShortcutRefreshFailure()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.device_title)) },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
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
            if (ui.accountDisabled) {
                Notice(stringResource(R.string.home_account_disabled), error = true)
            }

            ui.session?.let { session ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                ) {
                    Row(
                        Modifier.padding(20.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(painterResource(R.drawable.ic_smartphone), contentDescription = null, modifier = Modifier.size(32.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(session.deviceName, style = MaterialTheme.typography.titleLarge)
                            Text(stringResource(R.string.home_device_summary, session.username), style = MaterialTheme.typography.bodyMedium)
                            Text(session.server, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            if (ui.encryption == EncryptionStatus.READY && !ui.accountDisabled) {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                    SettingsRow(
                        headline = stringResource(R.string.home_encryption_pair),
                        supporting = stringResource(R.string.home_encryption_pair_help),
                        leading = { Icon(painterResource(R.drawable.ic_smartphone), contentDescription = null) },
                        trailing = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                        modifier = Modifier.heightIn(min = 48.dp).clickableRow(onClick = onOpenPairing),
                    )
                }
            }

            if (ui.session != null && !ui.accountDisabled) {
                Section(stringResource(R.string.home_share_colors_title)) {
                    Text(stringResource(R.string.home_share_colors_help))
                    val devices = ui.devices
                    when {
                        ui.devicesFailed -> {
                            Text(stringResource(R.string.home_share_devices_failed))
                            TextButton(onClick = viewModel::loadDevices) {
                                Text(stringResource(R.string.home_push_retry))
                            }
                        }
                        devices == null -> Text(stringResource(R.string.home_share_devices_loading))
                        devices.isEmpty() -> Text(stringResource(R.string.home_share_no_devices))
                        else -> devices.forEach { device ->
                            val color = ShareTargetColor.fromId(ui.shareColors[device.id])
                            SettingsRow(
                                headline = device.name,
                                supporting = stringResource(color.label),
                                leading = { ColorPreview(color) },
                                trailing = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
                                modifier = Modifier.clickableRow { colorDevice = device },
                            )
                        }
                    }
                }
            }

            ui.encryption?.let { encryption ->
                Section(stringResource(R.string.home_encryption_title)) {
                    Text(stringResource(encryption.message()))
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

            colorDevice?.let { device ->
                AlertDialog(
                    onDismissRequest = { colorDevice = null },
                    title = { Text(stringResource(R.string.home_share_color_title, device.name)) },
                    text = {
                        Column(
                            Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()).selectableGroup(),
                        ) {
                            ShareTargetColor.entries.forEach { color ->
                                val selected = ShareTargetColor.fromId(ui.shareColors[device.id]) == color
                                Row(
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                                        selected = selected,
                                        role = Role.RadioButton,
                                        onClick = {
                                            ui.session?.let { viewModel.setShareColor(it, device.id, color) }
                                            colorDevice = null
                                        },
                                    ),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(selected = selected, onClick = null)
                                    ColorPreview(color)
                                    Text(stringResource(color.label), modifier = Modifier.padding(start = 8.dp))
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { colorDevice = null }) { Text(stringResource(R.string.home_remove_cancel)) }
                    },
                )
            }

            if (!notifications.enabled) {
                Section(stringResource(R.string.home_notifications_title)) {
                    Text(stringResource(R.string.home_notifications_body))
                    Button(
                        onClick = notifications::request,
                        shape = CircleShape,
                        modifier = Modifier.heightIn(min = 52.dp),
                    ) {
                        Text(stringResource(R.string.home_notifications_action))
                    }
                }
            }

            AppearanceSection(theme, viewModel::setTheme)

            Text(
                stringResource(R.string.home_app_version, BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.home_credit),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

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
private fun AppearanceSection(theme: ThemeMode, onThemeSelected: (ThemeMode) -> Unit) {
    var showThemes by rememberSaveable { mutableStateOf(false) }

    Section(stringResource(R.string.home_appearance_title)) {
        ListItem(
            headlineContent = { Text(stringResource(R.string.home_theme)) },
            supportingContent = { Text(stringResource(theme.label)) },
            modifier = Modifier.clickable(role = Role.Button) { showThemes = true },
            colors = ListItemDefaults.colors(
                containerColor = Color.Transparent,
                headlineColor = MaterialTheme.colorScheme.onSurface,
            ),
        )
    }

    if (showThemes) {
        AlertDialog(
            onDismissRequest = { showThemes = false },
            title = { Text(stringResource(R.string.home_theme)) },
            text = {
                Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                    ThemeMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .selectable(selected = mode == theme, role = Role.RadioButton) {
                                    showThemes = false
                                    onThemeSelected(mode)
                                },
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = mode == theme, onClick = null)
                            Text(stringResource(mode.label), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showThemes = false }) { Text(stringResource(R.string.home_theme_cancel)) }
            },
        )
    }
}

private val ThemeMode.label: Int
    get() = when (this) {
        ThemeMode.SYSTEM -> R.string.home_theme_system
        ThemeMode.LIGHT -> R.string.home_theme_light
        ThemeMode.DARK -> R.string.home_theme_dark
        ThemeMode.BLACK -> R.string.home_theme_black
    }

@Composable
private fun ColorPreview(color: ShareTargetColor) {
    Image(
        painter = painterResource(R.drawable.ic_launcher_foreground),
        contentDescription = null,
        modifier = Modifier.size(36.dp).clip(CircleShape).background(Color(color.background)),
    )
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
        distributor == DistributorState.NeedsChoice -> BuiltInConnectionContent(choose = onChoose)
        else -> BuiltInConnectionContent(showDistributors = onShowDistributors)
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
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

private fun EncryptionStatus.message() = when (this) {
    EncryptionStatus.PREPARING -> R.string.home_encryption_preparing
    EncryptionStatus.READY -> R.string.home_encryption_ready
    EncryptionStatus.NEEDS_ONE_ACCOUNT -> R.string.home_encryption_one_account
    EncryptionStatus.KEYSTORE_UNAVAILABLE -> R.string.home_encryption_keystore
    EncryptionStatus.KEYS_LOST -> R.string.home_encryption_lost
}
