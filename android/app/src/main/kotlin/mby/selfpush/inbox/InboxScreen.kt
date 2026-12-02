package mby.selfpush.inbox

import android.content.res.Resources
import android.text.format.DateUtils
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.delay
import mby.selfpush.R
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.OutboxEntry
import mby.selfpush.core.model.OutboxState
import mby.selfpush.ui.rememberNotificationAccess

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InboxScreen(
    requestNotifications: Boolean,
    onNotificationsRequested: () -> Unit,
    onOpenPush: (String) -> Unit,
    onOpenDevice: () -> Unit,
    viewModel: InboxViewModel = hiltViewModel(),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    val notifications = rememberNotificationAccess()

    LifecycleResumeEffect(activity) {
        activity?.let(viewModel::onResume)
        onPauseOrDispose { }
    }

    // Asked in context, right after the first enrollment (android-plan.md section 7).
    LaunchedEffect(requestNotifications) {
        if (requestNotifications) {
            onNotificationsRequested()
            notifications.prompt()
        }
    }

    val now by rememberNow()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    TextButton(onClick = onOpenDevice) { Text(stringResource(R.string.device_title)) }
                },
            )
        },
    ) { innerPadding ->
        PullToRefreshBox(
            isRefreshing = ui.refreshing,
            onRefresh = viewModel::refresh,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (ui.accountDisabled) {
                    item(key = "disabled") { Banner(stringResource(R.string.home_account_disabled), error = true) }
                }
                if (ui.offline) {
                    item(key = "offline") { Banner(stringResource(R.string.inbox_offline)) }
                }
                if (!notifications.enabled) {
                    item(key = "notifications") {
                        Banner(
                            stringResource(R.string.inbox_notifications_off),
                            action = stringResource(R.string.inbox_notifications_action),
                            onAction = notifications::request,
                        )
                    }
                }
                if (ui.pushNotReady) {
                    item(key = "push") {
                        Banner(
                            stringResource(R.string.inbox_push_not_ready),
                            action = stringResource(R.string.inbox_push_not_ready_action),
                            onAction = onOpenDevice,
                        )
                    }
                }
                if (ui.loaded && ui.items.isEmpty() && ui.outbox.isEmpty()) {
                    item(key = "empty") { EmptyInbox() }
                }
                items(ui.outbox, key = { "outbox-${it.key}" }) { entry ->
                    OutboxRow(entry, onRetry = { viewModel.retry(entry.key) }, onDiscard = { viewModel.discard(entry.key) })
                }
                items(ui.items, key = { it.push.id }) { item ->
                    InboxRow(item, now, onClick = { onOpenPush(item.push.id) })
                }
            }
        }
    }
}

@Composable
private fun InboxRow(item: InboxItem, now: Instant, onClick: () -> Unit) {
    val resources = LocalResources.current
    val push = item.push
    val preview = push.preview().replace(Regex("\\s*\\n\\s*"), " ")
    val unreadLabel = stringResource(R.string.inbox_unread)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        ListItem(
            onClick = onClick,
            overlineContent = {
                Text(
                    stringResource(R.string.inbox_overline, resources.typeLabel(push), resources.originLabel(item)),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            supportingContent = if (preview.isBlank()) {
                null
            } else {
                { Text(preview, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            },
            trailingContent = {
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(resources.relativeTime(push.createdAt, now), style = MaterialTheme.typography.labelSmall)
                    if (item.unread) {
                        Box(
                            Modifier
                                .size(10.dp)
                                .background(MaterialTheme.colorScheme.primary, CircleShape)
                                .semantics { contentDescription = unreadLabel },
                        )
                    }
                }
            },
        ) {
            Text(
                push.displayTitle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (item.unread) FontWeight.Bold else null,
            )
        }
    }
}

/** A push this phone has not handed to the server yet, or that the server refused. */
@Composable
private fun OutboxRow(entry: OutboxEntry, onRetry: () -> Unit, onDiscard: () -> Unit) {
    val resources = LocalResources.current
    val push = entry.push
    val preview = push.preview().replace(Regex("\\s*\\n\\s*"), " ")
    val failed = entry.state == OutboxState.FAILED
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        ListItem(
            overlineContent = {
                Text(
                    stringResource(
                        R.string.inbox_overline,
                        resources.typeLabel(push.type),
                        stringResource(R.string.inbox_to, resources.targetLabel(entry.target)),
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            supportingContent = {
                Column {
                    if (preview.isNotBlank()) Text(preview, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        when {
                            entry.expired -> stringResource(R.string.outbox_expired)
                            failed -> stringResource(R.string.outbox_failed, entry.error.orEmpty())
                            else -> stringResource(R.string.outbox_sending)
                        },
                        modifier = Modifier.padding(top = 4.dp),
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
            },
        ) {
            Text(push.displayTitle(), maxLines = 1, overflow = TextOverflow.Ellipsis)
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
        Text(stringResource(R.string.inbox_empty_title), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(R.string.inbox_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Banner(text: String, error: Boolean = false, action: String? = null, onAction: () -> Unit = {}) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        colors = if (error) {
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            )
        } else {
            CardDefaults.cardColors()
        },
    ) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, modifier = Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
            if (action != null) TextButton(onClick = onAction) { Text(action) }
        }
    }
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
