@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package mby.selfpush.share

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import java.text.NumberFormat
import javax.inject.Inject
import mby.selfpush.MainActivity
import mby.selfpush.R
import mby.selfpush.core.data.ThemeMode
import mby.selfpush.core.data.ThemeRepository
import mby.selfpush.core.model.OutgoingPush
import mby.selfpush.core.model.PushLimits
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.tooLong
import mby.selfpush.inbox.displayTitle
import mby.selfpush.inbox.fileSummary
import mby.selfpush.inbox.preview
import mby.selfpush.inbox.targetLabel
import mby.selfpush.inbox.typeLabel
import mby.selfpush.ui.theme.SelfpushTheme

/**
 * The "Selfpush" entry in Android's share sheet. Sending only queues the push:
 * the outbox uploads it, so this screen closes at once and works offline.
 */
@AndroidEntryPoint
class ShareActivity : ComponentActivity() {
    @Inject
    lateinit var themes: ThemeRepository

    private val viewModel: ShareViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) {
            finish()
            return
        }
        viewModel.open(
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
            intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString(),
            sharedStreams(intent),
            intent.type,
            intent.getStringExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID),
        )
        setContent {
            val theme by themes.theme.collectAsStateWithLifecycle(ThemeMode.SYSTEM)
            SelfpushTheme(theme) {
                ShareSheet(viewModel, onClose = ::finish, onOpenApp = ::openApp)
            }
        }
    }

    /** One file for ACTION_SEND, any number for ACTION_SEND_MULTIPLE. */
    private fun sharedStreams(intent: Intent): List<Uri> = when {
        intent.action == Intent.ACTION_SEND_MULTIPLE ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }.orEmpty().filterNotNull()
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        else -> {
            @Suppress("DEPRECATION")
            listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM))
        }
    }

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShareSheet(viewModel: ShareViewModel, onClose: () -> Unit, onOpenApp: () -> Unit) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val resources = LocalResources.current
    val context = LocalContext.current
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )

    val haptics = LocalHapticFeedback.current
    LaunchedEffect(ui.queued) {
        if (ui.queued) {
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            val target = resources.targetLabel(ui.target)
            val message = if (ui.pushes.size > 1) {
                resources.getQuantityString(R.plurals.share_queued_files, ui.pushes.size, ui.pushes.size, target)
            } else {
                resources.getString(R.string.share_queued, target)
            }
            Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
            onClose()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.share_title), style = MaterialTheme.typography.titleLarge)
            val push = ui.push
            when {
                !ui.loaded -> LoadingIndicator(Modifier.align(Alignment.CenterHorizontally))
                !ui.signedIn -> Problem(stringResource(R.string.share_signed_out), stringResource(R.string.share_open_app), onOpenApp)
                ui.accountDisabled && push == null ->
                    Problem(stringResource(R.string.home_account_disabled), stringResource(R.string.share_close), onClose)
                ui.directTargetFailed -> {
                    if (push != null) Preview(ui.pushes, ui.skipped)
                    Problem(stringResource(R.string.share_target_unavailable), stringResource(R.string.share_close), onClose)
                }
                ui.preparing -> Row(
                    Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LoadingIndicator(Modifier.size(32.dp))
                    Text(stringResource(R.string.share_preparing), Modifier.padding(start = 16.dp), style = MaterialTheme.typography.bodyMedium)
                }
                ui.unreadable -> Problem(stringResource(R.string.share_unreadable), stringResource(R.string.share_close), onClose)
                push == null -> Problem(stringResource(R.string.share_nothing), stringResource(R.string.share_close), onClose)
                push.tooLong -> {
                    Preview(ui.pushes, ui.skipped)
                    val limit = NumberFormat.getIntegerInstance().format(PushLimits.MAX_BODY)
                    Problem(stringResource(R.string.share_too_long, limit), stringResource(R.string.share_close), onClose)
                }
                ui.accountDisabled -> Problem(stringResource(R.string.home_account_disabled), stringResource(R.string.share_close), onClose)
                ui.directShare -> {
                    Preview(ui.pushes, ui.skipped)
                    Text(stringResource(R.string.share_sending))
                }
                else -> {
                    Preview(ui.pushes, ui.skipped)
                    Targets(ui, onChoose = viewModel::choose)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        TextButton(onClick = onClose) { Text(stringResource(R.string.share_cancel)) }
                        Button(
                            onClick = viewModel::send,
                            enabled = ui.canSend,
                            shape = CircleShape,
                            modifier = Modifier.heightIn(min = 52.dp),
                        ) { Text(stringResource(R.string.share_send)) }
                    }
                }
            }
        }
    }
}

/** One push as it will arrive, or the list of several shared files. */
@Composable
private fun Preview(pushes: List<OutgoingPush>, skipped: Int) {
    if (pushes.size == 1) Preview(pushes.single()) else FilesPreview(pushes)
    if (skipped > 0) {
        Text(
            pluralStringResource(R.plurals.share_skipped, skipped, skipped),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FilesPreview(pushes: List<OutgoingPush>) {
    val context = LocalContext.current
    val files = pushes.mapNotNull { it.file }
    Card(
        Modifier.fillMaxWidth(),
        colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                pluralStringResource(R.plurals.share_files, files.size, files.size, Formatter.formatShortFileSize(context, files.sumOf { it.size })),
                style = MaterialTheme.typography.titleMedium,
            )
            files.take(MAX_LISTED).forEach { file ->
                Text(
                    context.fileSummary(file.name, file.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (files.size > MAX_LISTED) {
                Text(
                    pluralStringResource(R.plurals.share_more_files, files.size - MAX_LISTED, files.size - MAX_LISTED),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            pushes.first().body.trim().takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Files named in the preview before "and N more". */
private const val MAX_LISTED = 5

@Composable
private fun Preview(push: OutgoingPush) {
    val resources = LocalResources.current
    val context = LocalContext.current
    val file = push.file
    val preview = if (file != null) push.body.trim() else push.preview()
    Card(
        Modifier.fillMaxWidth(),
        colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(resources.typeLabel(push.type), style = MaterialTheme.typography.labelMedium)
            Text(push.displayTitle(), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (file != null) {
                Text(
                    context.fileSummary(file.name, file.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (preview.isNotBlank()) {
                Text(preview, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun Targets(ui: ShareUiState, onChoose: (SendTarget) -> Unit) {
    Column(Modifier.selectableGroup()) {
        Text(stringResource(R.string.share_to), style = MaterialTheme.typography.titleSmall)
        TargetRow(
            stringResource(R.string.share_all_devices),
            stringResource(R.string.share_all_devices_hint),
            selected = ui.target == SendTarget.AllDevices,
            onClick = { onChoose(SendTarget.AllDevices) },
        )
        ui.devices?.forEach { device ->
            val target = SendTarget.Device(device.id, device.name)
            TargetRow(device.name, null, selected = ui.target == target, onClick = { onChoose(target) })
        }
        val note = when {
            ui.devicesFailed -> stringResource(R.string.share_devices_failed)
            ui.devices == null -> null
            ui.devices.isEmpty() -> stringResource(R.string.share_no_devices)
            else -> null
        }
        if (ui.devices == null && !ui.devicesFailed) {
            Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                LoadingIndicator(Modifier.size(24.dp))
                Text(
                    stringResource(R.string.share_devices_loading),
                    Modifier.padding(start = 12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        if (note != null) {
            Text(
                note,
                Modifier.padding(vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TargetRow(name: String, hint: String?, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surface,
            )
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.padding(start = 16.dp)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (hint != null) {
                Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Problem(message: String, action: String, onAction: () -> Unit) {
    Text(message, style = MaterialTheme.typography.bodyMedium)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Button(onClick = onAction) { Text(action) }
    }
}
