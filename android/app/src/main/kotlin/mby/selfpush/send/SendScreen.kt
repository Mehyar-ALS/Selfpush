@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package mby.selfpush.send

import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat
import mby.selfpush.R
import mby.selfpush.core.model.OutgoingFile
import mby.selfpush.core.model.PushLimits
import mby.selfpush.core.model.SendTarget
import mby.selfpush.inbox.targetLabel
import mby.selfpush.ui.readableWidth

/**
 * Writing a push in the app: a note or a link, files, or both, to every
 * device or one of them. Sending queues it and goes back to the inbox, where
 * it shows until the server has it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SendScreen(onBack: () -> Unit, viewModel: SendViewModel = hiltViewModel()) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resources = LocalResources.current
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }

    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(), viewModel::attach)
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), viewModel::attach)

    val haptics = LocalHapticFeedback.current
    LaunchedEffect(ui.queued) {
        if (ui.queued) {
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            Toast.makeText(context.applicationContext, resources.getString(R.string.share_queued, resources.targetLabel(ui.target)), Toast.LENGTH_SHORT).show()
            onBack()
        }
    }

    val leave = { if (viewModel.hasDraft) confirmDiscard = true else onBack() }
    BackHandler(enabled = viewModel.hasDraft && !ui.queued) { confirmDiscard = true }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.send_discard_title)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    onBack()
                }) { Text(stringResource(R.string.send_discard)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.send_keep_editing)) }
            },
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        // The bottom bar keeps itself above the keyboard and the navigation bar.
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.send_title)) },
                navigationIcon = {
                    IconButton(onClick = leave) {
                        Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.send_close))
                    }
                },
            )
        },
        bottomBar = {
            SendBar(
                canSend = viewModel.canSend,
                sending = ui.sending,
                onPhotos = { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                onFiles = { pickFiles.launch(arrayOf("*/*")) },
                onSend = viewModel::send,
            )
        },
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .readableWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (ui.accountDisabled) {
                Text(stringResource(R.string.home_account_disabled), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            TargetMenu(ui, onChoose = viewModel::choose)
            PushEditor(
                title = if (ui.titles) viewModel.title else null,
                body = viewModel.body,
                tooLong = viewModel.tooLong,
                onTitleChange = { viewModel.title = it },
                onBodyChange = { viewModel.body = it },
            )
            ui.files.forEach { file -> Attachment(file, onRemove = { viewModel.remove(file) }) }
            if (ui.attaching > 0) {
                Row(
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LoadingIndicator(Modifier.size(28.dp))
                    Text(stringResource(R.string.share_preparing), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
            val problem = when {
                ui.lostFiles -> stringResource(R.string.send_lost_files)
                ui.unreadable > 0 -> pluralStringResource(R.plurals.send_unreadable, ui.unreadable, ui.unreadable)
                else -> null
            }
            if (problem != null) {
                Text(
                    problem,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            if (ui.files.size > 1) {
                Text(
                    stringResource(if (ui.titles) R.string.send_files_hint else R.string.send_files_hint_no_title),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                stringResource(R.string.send_server_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The two fields share a writing surface. The label and underline show focus. */
@Composable
private fun PushEditor(
    title: String?,
    body: String,
    tooLong: Boolean,
    onTitleChange: (String) -> Unit,
    onBodyChange: (String) -> Unit,
) {
    val paper = MaterialTheme.colorScheme.surfaceContainerLow
    val colors = TextFieldDefaults.colors(
        focusedContainerColor = paper,
        unfocusedContainerColor = paper,
        errorContainerColor = paper,
        unfocusedIndicatorColor = Color.Transparent,
    )
    Surface(color = paper, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(vertical = 4.dp)) {
            if (title != null) {
                TextField(
                    value = title,
                    onValueChange = onTitleChange,
                    label = { Text(stringResource(R.string.send_title_label)) },
                    textStyle = MaterialTheme.typography.titleMedium,
                    singleLine = true,
                    colors = colors,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            }
            TextField(
                value = body,
                onValueChange = onBodyChange,
                label = { Text(stringResource(R.string.send_body_label)) },
                minLines = 5,
                isError = tooLong,
                colors = colors,
                supportingText = if (tooLong) {
                    { Text(stringResource(R.string.share_too_long, NumberFormat.getIntegerInstance().format(PushLimits.MAX_BODY))) }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** Where the push goes: every other device (and the website), or one of them. */
@Composable
private fun TargetMenu(ui: SendUiState, onChoose: (SendTarget) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val resources = LocalResources.current
    val label = stringResource(R.string.send_to, resources.targetLabel(ui.target))
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box {
            Surface(
                onClick = { open = true },
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .semantics { contentDescription = resources.getString(R.string.send_to_description, resources.targetLabel(ui.target)) },
            ) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painterResource(if (ui.target == SendTarget.AllDevices) R.drawable.ic_devices else R.drawable.ic_smartphone),
                        contentDescription = null,
                    )
                    Text(label, Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.titleMedium)
                    Icon(painterResource(R.drawable.ic_arrow_drop_down), contentDescription = null)
                }
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                val targets = listOf<SendTarget>(SendTarget.AllDevices) +
                    ui.devices.orEmpty().map { SendTarget.Device(it.id, it.name) }
                for (target in targets) {
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(resources.targetLabel(target))
                                if (target == SendTarget.AllDevices) {
                                    Text(
                                        stringResource(R.string.share_all_devices_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                        trailingIcon = if (target == ui.target) {
                            { Icon(painterResource(R.drawable.ic_check), contentDescription = null) }
                        } else {
                            null
                        },
                        onClick = {
                            open = false
                            onChoose(target)
                        },
                    )
                }
            }
        }
        val note = when {
            ui.devicesFailed -> stringResource(R.string.share_devices_failed)
            ui.devices?.isEmpty() == true -> stringResource(R.string.share_no_devices)
            else -> null
        }
        if (note != null) {
            Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** One attached file, with a button to take it off. */
@Composable
private fun Attachment(file: OutgoingFile, onRemove: () -> Unit) {
    val context = LocalContext.current
    val picture = file.mediaType.startsWith("image/") || file.mediaType.startsWith("video/")
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(40.dp)
                    .background(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.shapes.small),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(if (picture) R.drawable.ic_image else R.drawable.ic_draft),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Column(
                Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp),
            ) {
                Text(file.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    Formatter.formatShortFileSize(context, file.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onRemove) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.send_remove_file, file.name))
            }
        }
    }
}

/** Attach and Send, kept above the keyboard. */
@Composable
private fun SendBar(canSend: Boolean, sending: Boolean, onPhotos: () -> Unit, onFiles: () -> Unit, onSend: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .readableWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilledTonalIconButton(onClick = onPhotos, modifier = Modifier.size(48.dp)) {
                Icon(painterResource(R.drawable.ic_image), contentDescription = stringResource(R.string.send_attach_photos))
            }
            FilledTonalIconButton(onClick = onFiles, modifier = Modifier.size(48.dp)) {
                Icon(painterResource(R.drawable.ic_draft), contentDescription = stringResource(R.string.send_attach_files))
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = onSend,
                enabled = canSend,
                shape = MaterialTheme.shapes.medium,
                contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                if (sending) {
                    LoadingIndicator(Modifier.size(ButtonDefaults.IconSize), color = LocalContentColor.current)
                } else {
                    Icon(painterResource(R.drawable.ic_send), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                }
                Text(stringResource(R.string.share_send), Modifier.padding(start = ButtonDefaults.IconSpacing))
            }
        }
    }
}
