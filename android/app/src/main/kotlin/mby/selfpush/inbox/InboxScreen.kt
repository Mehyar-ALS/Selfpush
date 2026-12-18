@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package mby.selfpush.inbox

import android.content.Context
import android.content.res.Resources
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mby.selfpush.R
import mby.selfpush.core.data.DownloadStatus
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.OutboxEntry
import mby.selfpush.core.model.OutboxState
import mby.selfpush.core.model.PushFile
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.Sender
import mby.selfpush.share.ShareTargetColor
import mby.selfpush.ui.listItemMotion
import mby.selfpush.ui.pushContainerKey
import mby.selfpush.ui.readableWidth
import mby.selfpush.ui.rememberNotificationAccess
import mby.selfpush.ui.sharedContainer

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InboxScreen(
    requestNotifications: Boolean,
    onNotificationsRequested: () -> Unit,
    onOpenPush: (String) -> Unit,
    onSend: () -> Unit,
    viewModel: InboxViewModel = hiltViewModel(),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    val context = LocalContext.current
    val notifications = rememberNotificationAccess()

    LifecycleResumeEffect(activity) {
        activity?.let(viewModel::onResume)
        onPauseOrDispose { }
    }

    // Asked in context, right after the first enrollment.
    LaunchedEffect(requestNotifications) {
        if (requestNotifications) {
            onNotificationsRequested()
            notifications.prompt()
        }
    }

    val now by rememberNow()
    val zone = remember(now) { ZoneId.systemDefault() }
    val today = remember(now, zone) { now.atZone(zone).toLocalDate() }
    val days = remember(ui.items, zone) { InboxFeed.days(ui.items, zone) }
    val avatars = Avatars(ui.colors, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary)
    val listState = rememberLazyListState()
    val swipeLabels = rememberSwipeLabels()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val removedHere = stringResource(R.string.inbox_removed_here)
    val deletedEverywhere = stringResource(R.string.inbox_deleted_everywhere)
    val undoLabel = stringResource(R.string.inbox_undo)
    // A new removal replaces the last one's snackbar; that one can no longer be undone.
    val removed = { id: String, message: String ->
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val result = snackbar.showSnackbar(
                message,
                actionLabel = undoLabel,
                duration = SnackbarDuration.Long,
            )
            if (result == SnackbarResult.ActionPerformed) viewModel.undo(id)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            // Shrinks to its icon once the list scrolls, so it covers less of the pushes.
            val atTop by remember { derivedStateOf { listState.firstVisibleItemIndex == 0 } }
            ExtendedFloatingActionButton(
                onClick = onSend,
                expanded = atTop,
                containerColor = MaterialTheme.colorScheme.primary,
                icon = {
                    Icon(
                        painterResource(R.drawable.ic_send),
                        contentDescription = if (atTop) null else stringResource(R.string.inbox_send),
                    )
                },
                text = { Text(stringResource(R.string.inbox_send)) },
            )
        },
        topBar = {
            Column(Modifier.background(MaterialTheme.colorScheme.background)) {
                TopAppBar(
                    title = {
                        FilterMenu(ui.filters, ui.filter, avatars, onChoose = {
                            listState.requestScrollToItem(0)
                            viewModel.choose(it)
                        })
                    },
                    actions = {
                        // Bulk deletion always applies to the entire inbox.
                        if (ui.filter == InboxFilter.All && ui.type == null && ui.items.isNotEmpty()) {
                            InboxMenu(
                                onClearHere = viewModel::clearHere,
                                onClearEverywhere = viewModel::clearEverywhere,
                            )
                        }
                    },
                )
                if (ui.hasAny || ui.type != null) {
                    TypeFilters(ui.type) {
                        listState.requestScrollToItem(0)
                        viewModel.chooseType(it)
                    }
                }
            }
        },
    ) { innerPadding ->
        val pull = rememberPullToRefreshState()
        PullToRefreshBox(
            isRefreshing = ui.refreshing,
            state = pull,
            indicator = { PullToRefreshDefaults.LoadingIndicator(pull, ui.refreshing, Modifier.align(Alignment.TopCenter)) },
            onRefresh = {
                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                viewModel.refresh()
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .readableWidth(),
        ) {
            LazyColumn(
                Modifier.fillMaxSize(),
                state = listState,
                // Room under the last card for the Send button.
                contentPadding = PaddingValues(top = 4.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (ui.accountDisabled) {
                    item(key = "disabled", contentType = "banner") {
                        Banner(stringResource(R.string.home_account_disabled), error = true, modifier = listItemMotion())
                    }
                }
                if (ui.offline) {
                    item(key = "offline", contentType = "banner") { Banner(stringResource(R.string.inbox_offline), modifier = listItemMotion()) }
                }
                if (!notifications.enabled) {
                    item(key = "notifications", contentType = "banner") {
                        Banner(
                            stringResource(R.string.inbox_notifications_off),
                            action = stringResource(R.string.inbox_notifications_action),
                            onAction = notifications::request,
                            modifier = listItemMotion(),
                        )
                    }
                }
                if (!ui.loaded && ui.outbox.isEmpty()) {
                    item(key = "loading", contentType = "loading") {
                        Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                            LoadingIndicator()
                        }
                    }
                }
                if (ui.loaded && ui.items.isEmpty() && ui.outbox.isEmpty()) {
                    item(key = "empty", contentType = "empty") {
                        Box(listItemMotion()) {
                            if (ui.type != null || ui.filter != InboxFilter.All) {
                                FilteredEmpty(onShowAll = viewModel::resetFilters)
                            } else {
                                EmptyInbox()
                            }
                        }
                    }
                }
                items(ui.outbox, key = { "outbox-${it.key}" }, contentType = { "outbox" }) { entry ->
                    OutboxCard(
                        entry,
                        context = context,
                        avatars = avatars,
                        onRetry = { viewModel.retry(entry.key) },
                        onDiscard = { viewModel.discard(entry.key) },
                        modifier = listItemMotion(),
                    )
                }
                for (day in days) {
                    item(key = "day-${day.date}", contentType = "day") {
                        DayHeader(context.dayLabel(day.date, today, zone), listItemMotion())
                    }
                    items(day.items, key = { it.push.id }, contentType = { it.push.type }) { item ->
                        val id = item.push.id
                        SwipeablePush(
                            labels = swipeLabels,
                            onRemoveHere = {
                                viewModel.removeHere(id)
                                removed(id, removedHere)
                            },
                            onDeleteEverywhere = {
                                viewModel.deleteEverywhere(id)
                                removed(id, deletedEverywhere)
                            },
                            modifier = listItemMotion().padding(horizontal = 12.dp),
                        ) {
                            PushCard(
                                item,
                                now = now,
                                context = context,
                                avatars = avatars,
                                download = item.push.file?.let { ui.downloads[it.id] },
                                onClick = { onOpenPush(id) },
                                onOpenLink = { viewModel.opened(id) },
                                onDownload = viewModel::download,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** How each sender looks: share colors for other devices, the theme's primary color for this phone. */
private class Avatars(val colors: Map<String, String>, val mine: Color, val onMine: Color)

private data class AvatarLook(val icon: Int, val background: Color, val content: Color)

@Composable
private fun Avatars.look(filter: InboxFilter): AvatarLook = when (filter) {
    InboxFilter.All -> AvatarLook(R.drawable.ic_devices, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
    InboxFilter.ThisPhone -> AvatarLook(R.drawable.ic_smartphone, mine, onMine)
    is InboxFilter.Device -> device(filter.id)
    InboxFilter.Website -> AvatarLook(R.drawable.ic_desktop, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
    InboxFilter.Automations -> AvatarLook(R.drawable.ic_bolt, MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
}

@Composable
private fun Avatars.look(item: InboxItem): AvatarLook {
    val sender = item.push.sender
    return when {
        item.sentByMe -> look(InboxFilter.ThisPhone)
        sender.kind == Sender.Kind.WEB -> look(InboxFilter.Website)
        sender.kind == Sender.Kind.AUTOMATION -> look(InboxFilter.Automations)
        sender.deviceId != null -> device(sender.deviceId!!)
        else -> AvatarLook(R.drawable.ic_smartphone, MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun Avatars.device(id: String) =
    AvatarLook(R.drawable.ic_smartphone, Color(ShareTargetColor.fromId(colors[id]).background), Color.White)

@Composable
private fun Avatar(look: AvatarLook, size: Dp = 36.dp) {
    Box(
        Modifier
            .size(size)
            .background(look.background, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(look.icon), contentDescription = null, tint = look.content, modifier = Modifier.size(size * 0.55f))
    }
}

@Composable
private fun TypeFilters(selected: PushType?, onChoose: (PushType?) -> Unit) {
    val types = listOf(null, PushType.NOTE, PushType.LINK, PushType.FILE)
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.readableWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        // Keep every choice in view in split screen and at large font scales.
        val columns = if (maxWidth < 248.dp * LocalDensity.current.fontScale) 2 else 4
        FlowRow(
            maxItemsInEachRow = columns,
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .background(colors.surfaceContainer, MaterialTheme.shapes.medium)
                .padding(4.dp),
        ) {
            for (type in types) {
                val active = type == selected
                val label = when (type) {
                    null -> R.string.inbox_all_types
                    PushType.NOTE -> R.string.inbox_notes
                    PushType.LINK -> R.string.inbox_links
                    PushType.FILE -> R.string.inbox_files
                }
                Box(
                    Modifier
                        .weight(1f)
                        .clip(MaterialTheme.shapes.small)
                        .background(if (active) colors.primary else Color.Transparent)
                        .selectable(active, role = Role.Tab, onClick = { onChoose(type) })
                        .heightIn(min = 48.dp)
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(label),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (active) colors.onPrimary else colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Chooses whose pushes the inbox shows; shown even with one other device, so it is clear what the list holds. */
@Composable
private fun FilterMenu(
    filters: List<InboxFilter>,
    chosen: InboxFilter,
    avatars: Avatars,
    onChoose: (InboxFilter) -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val resources = LocalResources.current
    val label = resources.filterLabel(chosen)
    val description = stringResource(R.string.inbox_filter_description, label)
    Box {
        Row(
            Modifier.clip(MaterialTheme.shapes.medium)
                .clickable { open = true }
                .heightIn(min = 48.dp)
                .semantics { contentDescription = description },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Avatar(avatars.look(chosen), size = 36.dp)
            Text(
                label, modifier = Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Icon(painterResource(R.drawable.ic_arrow_drop_down), contentDescription = null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (filter in filters) {
                DropdownMenuItem(
                    text = { Text(resources.filterLabel(filter)) },
                    leadingIcon = { Avatar(avatars.look(filter), size = 28.dp) },
                    trailingIcon = if (filter == chosen) {
                        { Icon(painterResource(R.drawable.ic_check), contentDescription = null) }
                    } else {
                        null
                    },
                    onClick = {
                        open = false
                        onChoose(filter)
                    },
                )
            }
        }
    }
}

@Composable
private fun DayHeader(label: String, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { heading() },
        )
        HorizontalDivider(Modifier.weight(1f))
    }
}

/** One push as a card: who sent it and when, then a preview of what it holds. */
@Composable
private fun PushCard(
    item: InboxItem,
    now: Instant,
    context: Context,
    avatars: Avatars,
    download: DownloadStatus?,
    onClick: () -> Unit,
    onOpenLink: () -> Unit,
    onDownload: (PushFile) -> Unit,
) {
    val resources = context.resources
    val push = item.push
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .sharedContainer(pushContainerKey(push.id), MaterialTheme.shapes.large),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader(
                look = avatars.look(item),
                name = resources.senderName(item),
                destination = resources.destination(item),
                time = resources.cardTime(push.createdAt, now, context),
            )
            when (push.type) {
                PushType.NOTE -> NoteContent(push)
                PushType.LINK -> LinkContent(push, context, onOpenLink)
                PushType.FILE -> FileContent(push, context, now, download, onDownload)
            }
        }
    }
}

@Composable
private fun CardHeader(look: AvatarLook, name: String, destination: String?, time: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Avatar(look)
        Column(
            Modifier
                .weight(1f)
                .padding(horizontal = 12.dp),
        ) {
            Text(
                name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (destination != null) {
                Text(
                    destination,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            time,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun NoteContent(push: InboxPush) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (push.title.isNotBlank()) {
            Text(push.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        val body = push.body.trim()
        if (body.isNotEmpty()) Text(body, style = MaterialTheme.typography.bodyLarge, maxLines = 8, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun LinkContent(push: InboxPush, context: Context, onOpened: () -> Unit) {
    val link = push.webLink()
    val host = push.url?.let { runCatching { URI(it).host }.getOrNull() } ?: push.url.orEmpty()
    val note = push.body.trim().takeIf { it.isNotEmpty() && it != push.url }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (note != null) Text(note, style = MaterialTheme.typography.bodyLarge, maxLines = 4, overflow = TextOverflow.Ellipsis)
        val openLabel = stringResource(R.string.inbox_open_link, host)
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (link == null) {
                        Modifier
                    } else {
                        Modifier.clickable(onClickLabel = openLabel) {
                            context.openWebLink(link)
                            onOpened()
                        }
                    },
                ),
        ) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(40.dp)
                        .background(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.shapes.small),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(R.drawable.ic_link), contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
                Column(
                    Modifier
                        .weight(1f)
                        .padding(start = 12.dp),
                ) {
                    Text(
                        push.title.ifBlank { push.url.orEmpty() },
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        host,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (link != null) {
                    Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable
private fun FileContent(push: InboxPush, context: Context, now: Instant, download: DownloadStatus?, onDownload: (PushFile) -> Unit) {
    val file = push.file ?: return
    val note = push.body.trim().takeIf { it.isNotEmpty() }
    val title = push.title.takeIf { it.isNotBlank() && it != file.name }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (note != null) Text(note, style = MaterialTheme.typography.bodyLarge, maxLines = 4, overflow = TextOverflow.Ellipsis)
        val saved = download as? DownloadStatus.Saved
        if (saved != null && saved.mediaType.startsWith("image/")) {
            Picture(saved, file.name, context)
        } else {
            FileRow(file, context, now, download, onDownload)
        }
    }
}

/** A downloaded picture, at its own shape within sensible bounds; tapping opens it in a viewer. */
@Composable
private fun Picture(saved: DownloadStatus.Saved, name: String, context: Context) {
    val bitmap by rememberThumbnail(context.contentResolver, saved.uri)
    val description = stringResource(R.string.inbox_picture, name)
    val shape = MaterialTheme.shapes.medium
    val image = bitmap
    if (image == null) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(200.dp)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        )
    } else {
        val ratio = (image.width.toFloat() / image.height).coerceIn(0.75f, 2f)
        Image(
            bitmap = image,
            contentDescription = description,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(ratio)
                .clip(shape)
                .clickable { context.openFile(saved.uri, saved.mediaType) },
        )
    }
}

/** A file not shown as a picture: its name, size and kind, and what can be done with it. */
@Composable
private fun FileRow(file: PushFile, context: Context, now: Instant, download: DownloadStatus?, onDownload: (PushFile) -> Unit) {
    val picture = file.mediaType.startsWith("image/")
    // The extension reads better than a media type such as application/pdf.
    val kind = if (picture) {
        stringResource(R.string.inbox_file_picture)
    } else {
        file.name.substringAfterLast('.', "").takeIf { it.length in 1..5 }?.uppercase() ?: file.mediaType
    }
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
                    when (download) {
                        is DownloadStatus.Failed -> stringResource(R.string.inbox_file_failed)
                        else -> stringResource(R.string.inbox_file_details, Formatter.formatShortFileSize(context, file.size), kind)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (download is DownloadStatus.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            when {
                download is DownloadStatus.Saved ->
                    TextButton(onClick = { context.openFile(download.uri, download.mediaType) }) { Text(stringResource(R.string.file_open)) }
                download == DownloadStatus.Running ->
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        LoadingIndicator(Modifier.size(32.dp))
                    }
                download == DownloadStatus.Expired || !file.availableAt(now) ->
                    Text(
                        stringResource(R.string.inbox_file_expired),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                else ->
                    IconButton(onClick = { onDownload(file) }) {
                        Icon(painterResource(R.drawable.ic_download), contentDescription = stringResource(R.string.file_download))
                    }
            }
        }
    }
}

/** A push this phone has not handed to the server yet, or that the server refused. */
@Composable
private fun OutboxCard(
    entry: OutboxEntry,
    context: Context,
    avatars: Avatars,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val resources = context.resources
    val push = entry.push
    val preview = push.preview().replace(Regex("\\s*\\n\\s*"), " ")
    val failed = entry.state == OutboxState.FAILED
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
    ) {
        // Retry and Discard open up smoothly when a send fails.
        Column(
            Modifier
                .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CardHeader(
                look = avatars.look(InboxFilter.ThisPhone),
                name = resources.getString(R.string.inbox_filter_this_phone),
                destination = resources.getString(R.string.inbox_to, resources.targetLabel(entry.target)),
                time = resources.typeLabel(push.type),
            )
            Text(push.displayTitle(), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (preview.isNotBlank()) Text(preview, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    entry.expired -> stringResource(R.string.outbox_expired)
                    failed -> stringResource(R.string.outbox_failed, entry.error.orEmpty())
                    else -> stringResource(R.string.outbox_sending)
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (failed) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDiscard) { Text(stringResource(R.string.outbox_discard)) }
                    if (!entry.expired) {
                        TextButton(onClick = onRetry) { Text(stringResource(R.string.outbox_retry)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyInbox() {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Image(painterResource(R.drawable.flight), contentDescription = null)
        Text(stringResource(R.string.inbox_empty_title), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text(
            stringResource(R.string.inbox_empty_body),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FilteredEmpty(onShowAll: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.inbox_filter_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = onShowAll) { Text(stringResource(R.string.inbox_filter_show_all)) }
    }
}

@Composable
private fun Banner(text: String, modifier: Modifier = Modifier, error: Boolean = false, action: String? = null, onAction: () -> Unit = {}) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, modifier = Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
            if (action != null) TextButton(onClick = onAction) { Text(action) }
        }
    }
}

private fun Resources.filterLabel(filter: InboxFilter): String = when (filter) {
    InboxFilter.All -> getString(R.string.inbox_filter_all)
    InboxFilter.ThisPhone -> getString(R.string.inbox_filter_this_phone)
    is InboxFilter.Device -> filter.name
    InboxFilter.Website -> getString(R.string.inbox_filter_website)
    InboxFilter.Automations -> getString(R.string.inbox_filter_automations)
}

/** Who sent the push, as the card's headline. */
private fun Resources.senderName(item: InboxItem): String {
    val sender = item.push.sender
    return when {
        item.sentByMe -> getString(R.string.inbox_filter_this_phone)
        sender.kind == Sender.Kind.WEB -> getString(R.string.inbox_filter_website)
        sender.kind == Sender.Kind.AUTOMATION -> getString(R.string.inbox_from_automation, sender.deviceName.orEmpty())
        else -> sender.deviceName ?: getString(R.string.inbox_removed_device)
    }
}

/** Where the push went, unless it came to this phone: then the headline says enough. */
private fun Resources.destination(item: InboxItem): String? {
    if (item.receivedByMe && !item.sentByMe) return null
    val names = item.push.recipients.joinToString { it.deviceName }
    return if (names.isEmpty()) null else getString(R.string.inbox_to, names)
}

private fun Context.dayLabel(date: LocalDate, today: LocalDate, zone: ZoneId): String = when (date) {
    today -> getString(R.string.inbox_today)
    today.minusDays(1) -> getString(R.string.inbox_yesterday)
    else -> DateUtils.formatDateTime(
        this,
        date.atStartOfDay(zone).toInstant().toEpochMilli(),
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_ALL,
    )
}

/** Minutes ago within the hour, then the time of day: the day header gives the date. */
private fun Resources.cardTime(time: Instant, now: Instant, context: Context): String =
    if (Duration.between(time, now) < Duration.ofHours(1)) {
        relativeTime(time, now)
    } else {
        DateUtils.formatDateTime(context, time.toEpochMilli(), DateUtils.FORMAT_SHOW_TIME)
    }

/** The current time, updated every minute so relative times stay right. */
@Composable
internal fun rememberNow() = produceState(Instant.now()) {
    while (true) {
        delay(60_000)
        value = Instant.now()
    }
}

internal fun Resources.relativeTime(time: Instant, now: Instant): String =
    if (Duration.between(time, now) < Duration.ofMinutes(1)) {
        getString(R.string.time_just_now)
    } else {
        DateUtils.getRelativeTimeSpanString(
            time.toEpochMilli(),
            now.toEpochMilli(),
            DateUtils.MINUTE_IN_MILLIS,
            DateUtils.FORMAT_ABBREV_RELATIVE,
        ).toString()
    }
