@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package mby.selfpush.sms

import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.first
import mby.selfpush.R
import mby.selfpush.core.data.SharingPhone
import mby.selfpush.core.data.SmsConversation
import mby.selfpush.core.data.samePhoneNumber
import mby.selfpush.navigation.OpenSms
import mby.selfpush.core.data.SmsMessage
import mby.selfpush.core.data.SmsMessageState
import mby.selfpush.core.data.SmsOutcome

/**
 * The SMS tab's list: conversations of the chosen sharing phone, asked of it when the tab opens.
 * Until a paired phone shares its texts, it says how to set that up.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmsListScreen(
    open: OpenSms?,
    onOpenHandled: () -> Unit,
    selectedThread: Long?,
    detailOpen: Boolean,
    onOpen: (phoneId: String, conversation: SmsConversation) -> Unit,
    onNewMessage: (phoneId: String) -> Unit,
    onOpenSharing: () -> Unit,
    viewModel: SmsListViewModel = hiltViewModel(),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val phoneName = ui.phone?.name.orEmpty()

    // A tapped text notification: ask its phone afresh and open the sender's conversation.
    // Without an answer, the texts this phone was shown still open.
    LaunchedEffect(open) {
        val want = open ?: return@LaunchedEffect
        val phones = viewModel.ui.first { it.loaded }.phones
        if (phones.none { it.id == want.phoneId }) return@LaunchedEffect onOpenHandled()
        val asked = viewModel.show(want.phoneId)
        fun match(list: List<SmsConversation>) = list.firstOrNull { samePhoneNumber(it.address, want.address) }
        val now = viewModel.ui.first { it.round >= asked && (match(it.conversations) != null || it.answer != PhoneAnswer.Asking) }
        (match(now.conversations) ?: match(now.recent))?.let { onOpen(want.phoneId, it) }
        onOpenHandled()
    }

    // Back from a conversation or a new message: what was sent there shows in the list.
    var wasOpen by rememberSaveable { mutableStateOf(detailOpen) }
    LaunchedEffect(detailOpen) {
        if (wasOpen && !detailOpen) viewModel.refresh()
        wasOpen = detailOpen
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { TopAppBar(title = { Text(stringResource(R.string.sms_title)) }) },
        floatingActionButton = {
            val phone = ui.phone
            if (phone != null && ui.answer != PhoneAnswer.NotAllowed) {
                ExtendedFloatingActionButton(
                    containerColor = MaterialTheme.colorScheme.primary,
                    onClick = { onNewMessage(phone.id) },
                    icon = { Icon(painterResource(R.drawable.ic_edit), contentDescription = null) },
                    text = { Text(stringResource(R.string.sms_new_message)) },
                )
            }
        },
    ) { innerPadding ->
        if (!ui.loaded) return@Scaffold
        if (ui.phones.isEmpty()) {
            NoSharingPhone(onOpenSharing, Modifier.padding(innerPadding))
            return@Scaffold
        }
        Column(Modifier.fillMaxSize().padding(innerPadding)) {
            ui.phone?.let { PhoneChooser(ui.phones, it, viewModel::choose) }
            val pull = rememberPullToRefreshState()
            val refreshing = ui.answer == PhoneAnswer.Asking && ui.conversations.isNotEmpty()
            PullToRefreshBox(
                isRefreshing = refreshing,
                state = pull,
                indicator = { PullToRefreshDefaults.LoadingIndicator(pull, refreshing, Modifier.align(Alignment.TopCenter)) },
                onRefresh = viewModel::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                when {
                    // Before the phone answers, its texts from the last day.
                    ui.conversations.isEmpty() && ui.recent.isNotEmpty() && ui.answer != PhoneAnswer.Answered && ui.answer != PhoneAnswer.NotAllowed ->
                        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 8.dp, bottom = 88.dp)) {
                            item(key = "status") {
                                if (ui.answer == PhoneAnswer.Asking) AskingRow(phoneName) else ProblemBanner(ui.answer, phoneName, viewModel::refresh)
                            }
                            item(key = "recent") {
                                Text(
                                    stringResource(R.string.sms_recent),
                                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            items(ui.recent, key = { "recent-${it.address}" }) { conversation ->
                                ConversationRow(
                                    conversation,
                                    selected = false,
                                    onClick = { ui.phone?.let { onOpen(it.id, conversation) } },
                                )
                            }
                        }
                    ui.conversations.isEmpty() -> WaitingOrEmpty(
                        answer = ui.answer,
                        phoneName = phoneName,
                        empty = stringResource(R.string.sms_no_conversations, phoneName),
                        onRetry = viewModel::refresh,
                    )
                    else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 8.dp, bottom = 88.dp)) {
                        if (ui.answer == PhoneAnswer.NoAnswer || ui.answer == PhoneAnswer.NotAllowed) {
                            item(key = "problem") { ProblemBanner(ui.answer, phoneName, viewModel::refresh) }
                        }
                        items(ui.conversations, key = { it.thread }) { conversation ->
                            ConversationRow(
                                conversation,
                                selected = conversation.thread == selectedThread,
                                onClick = { ui.phone?.let { onOpen(it.id, conversation) } },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** No paired phone shares its texts: how to turn that on, and a way to this phone's own switch when it has SMS. */
@Composable
private fun NoSharingPhone(onOpenSharing: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val smsCapable = remember {
        context.packageManager.hasSystemFeature(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) PackageManager.FEATURE_TELEPHONY_MESSAGING else PackageManager.FEATURE_TELEPHONY,
        )
    }
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        Icon(
            painterResource(R.drawable.ic_sms),
            contentDescription = null,
            modifier = Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            stringResource(R.string.sms_no_phone_title),
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
        )
        Text(
            stringResource(R.string.sms_no_phone_body),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 480.dp),
        )
        if (smsCapable) {
            OutlinedButton(onClick = onOpenSharing) { Text(stringResource(R.string.sms_no_phone_share_here)) }
        }
    }
}

/**
 * Which phone's texts the tab shows, always visible once a phone shares,
 * even when it is the only one; the menu lists every sharing phone.
 */
@Composable
private fun PhoneChooser(phones: List<SharingPhone>, chosen: SharingPhone, onChoose: (String) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val label = stringResource(R.string.sms_choose_phone, chosen.name)
    Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Surface(
            onClick = { open = true },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.heightIn(min = 48.dp).semantics {
                contentDescription = label
                role = Role.DropdownList
            },
        ) {
            Row(
                Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_smartphone), contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    chosen.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(painterResource(R.drawable.ic_arrow_drop_down), contentDescription = null)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            phones.forEach { phone ->
                val selected = phone.id == chosen.id
                DropdownMenuItem(
                    text = { Text(phone.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_smartphone), contentDescription = null) },
                    trailingIcon = if (selected) {
                        { Icon(painterResource(R.drawable.ic_check), contentDescription = stringResource(R.string.sms_phone_chosen)) }
                    } else {
                        null
                    },
                    onClick = {
                        onChoose(phone.id)
                        open = false
                    },
                    modifier = Modifier.semantics { this.selected = selected },
                )
            }
        }
    }
}

@Composable
private fun ConversationRow(conversation: SmsConversation, selected: Boolean, onClick: () -> Unit) {
    val title = conversation.name ?: conversation.address
    val weight = if (conversation.unread) FontWeight.Bold else FontWeight.Normal
    val unread = stringResource(R.string.sms_unread)
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .background(
                if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                RoundedCornerShape(16.dp),
            )
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) { if (conversation.unread) contentDescription = "$unread, $title" },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = { Avatar(title) },
        headlineContent = { Text(title, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            val snippet = if (conversation.mine) stringResource(R.string.sms_you_prefix, conversation.snippet) else conversation.snippet
            Text(snippet, fontWeight = weight, maxLines = 2, overflow = TextOverflow.Ellipsis)
        },
        trailingContent = {
            Text(
                DateUtils.getRelativeTimeSpanString(conversation.at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_ALL).toString(),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = weight,
            )
        },
    )
}

@Composable
internal fun Avatar(title: String) {
    Box(
        Modifier.size(40.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        val initial = title.firstOrNull { it.isLetter() }?.uppercaseChar()
        if (initial != null) {
            Text(initial.toString(), color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.titleMedium)
        } else {
            Icon(painterResource(R.drawable.ic_sms), contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
    }
}

/** Shown instead of a list: asking, no answer, not allowed, or nothing there. */
@Composable
internal fun WaitingOrEmpty(answer: PhoneAnswer, phoneName: String, empty: String, onRetry: () -> Unit) {
    // Scrollable, so pull to refresh works on it too.
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        item {
            Column(
                Modifier.fillMaxWidth().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                when (answer) {
                    PhoneAnswer.Asking -> {
                        LoadingIndicator()
                        Text(stringResource(R.string.sms_asking, phoneName), textAlign = TextAlign.Center)
                    }
                    PhoneAnswer.NoAnswer -> {
                        Text(stringResource(R.string.sms_no_answer, phoneName), textAlign = TextAlign.Center)
                        Button(onClick = onRetry) { Text(stringResource(R.string.sms_try_again)) }
                    }
                    PhoneAnswer.NotAllowed -> Text(stringResource(R.string.sms_not_allowed, phoneName), textAlign = TextAlign.Center)
                    PhoneAnswer.Answered -> Text(empty, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun ProblemBanner(answer: PhoneAnswer, phoneName: String, onRetry: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val text = if (answer == PhoneAnswer.NotAllowed) R.string.sms_not_allowed else R.string.sms_no_answer
            // The banner's own content color, so the text and the action stay readable on it.
            val content = MaterialTheme.colorScheme.onTertiaryContainer
            Text(stringResource(text, phoneName), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = content)
            if (answer == PhoneAnswer.NoAnswer) {
                TextButton(onClick = onRetry, colors = ButtonDefaults.textButtonColors(contentColor = content)) {
                    Text(stringResource(R.string.sms_try_again))
                }
            }
        }
    }
}

/** The phone is being asked, above the recent texts shown meanwhile. */
@Composable
private fun AskingRow(phoneName: String) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LoadingIndicator(Modifier.size(28.dp))
        Text(stringResource(R.string.sms_asking, phoneName), style = MaterialTheme.typography.bodyMedium)
    }
}

/** Shown beside the list on large screens until a conversation is chosen. */
@Composable
fun SmsPlaceholder() {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow), contentAlignment = Alignment.Center) {
        Text(stringResource(R.string.sms_choose_conversation), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** One conversation: bubbles, newest at the bottom, Load older on top, and the reply box. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmsThreadScreen(
    key: SmsThreadViewModel.Key,
    title: String,
    showBack: Boolean,
    onBack: () -> Unit,
) {
    val viewModel = hiltViewModel<SmsThreadViewModel, SmsThreadViewModel.Factory>(key = key.toString()) { it.create(key) }
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val phoneName = ui.phone?.name.orEmpty()
    var draft by rememberSaveable(key.toString()) { mutableStateOf("") }
    val list = rememberLazyListState()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        // The reply bar takes the bottom insets, including the keyboard.
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (phoneName.isNotEmpty()) {
                            Text(
                                stringResource(R.string.sms_from_phone, phoneName),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    if (showBack) {
                        IconButton(onClick = onBack) {
                            Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.sms_back))
                        }
                    }
                },
            )
        },
        bottomBar = {
            ReplyBar(
                draft = draft,
                onDraft = { draft = it },
                phone = ui.phone,
                sim = ui.sim,
                onSim = viewModel::chooseSim,
                onSend = {
                    viewModel.send(draft.trim())
                    draft = ""
                },
            )
        },
    ) { innerPadding ->
        // Until the phone answers, the texts it shared here in the last day.
        val messages = ui.messages.ifEmpty { if (ui.answer == PhoneAnswer.Answered) emptyList() else ui.recent }
        Box(Modifier.fillMaxSize().padding(innerPadding)) {
            if (messages.isEmpty() && ui.sent.isEmpty()) {
                WaitingOrEmpty(ui.answer, phoneName, empty = "", onRetry = viewModel::refresh)
            } else {
                LazyColumn(
                    state = list,
                    reverseLayout = true,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(ui.sent, key = { "sent-${it.commandId}" }) { sent ->
                        Bubble(sent.text, mine = true, mms = false, footer = sentFooter(sent))
                    }
                    if (ui.answer == PhoneAnswer.NoAnswer || ui.answer == PhoneAnswer.NotAllowed) {
                        item(key = "problem") { ProblemBanner(ui.answer, phoneName, viewModel::refresh) }
                    }
                    items(messages, key = { "m-${it.id}" }) { message ->
                        Bubble(
                            message.text,
                            mine = message.state != SmsMessageState.RECEIVED,
                            mms = message.mms,
                            footer = messageFooter(message),
                        )
                    }
                    if (ui.more) {
                        item(key = "older") {
                            Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                                when {
                                    ui.loadingOlder -> LoadingIndicator(Modifier.size(32.dp))
                                    else -> TextButton(onClick = viewModel::loadOlder) {
                                        Text(stringResource(if (ui.olderFailed) R.string.sms_load_older_failed else R.string.sms_load_older))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun messageFooter(message: SmsMessage): String {
    val time = DateUtils.formatDateTime(
        LocalContext.current, message.at,
        DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL,
    )
    return when (message.state) {
        SmsMessageState.FAILED -> "$time · ${stringResource(R.string.sms_state_failed)}"
        SmsMessageState.SENDING -> "$time · ${stringResource(R.string.sms_state_sending)}"
        else -> time
    }
}

@Composable
internal fun sentFooter(sent: SentHere): String = when (sent.outcome) {
    null -> stringResource(R.string.sms_state_sending)
    SmsOutcome.SENT -> stringResource(R.string.sms_state_sent)
    SmsOutcome.FAILED -> stringResource(R.string.sms_state_failed_reason, stringResource(failureReason(sent.code)))
    SmsOutcome.NOT_ALLOWED -> stringResource(R.string.sms_state_not_allowed)
    SmsOutcome.EXPIRED -> stringResource(R.string.sms_state_expired)
    SmsOutcome.UNKNOWN -> stringResource(R.string.sms_state_unknown)
}

/** Names the reason for SmsManager's result [code], for the conversation and the shared-text notifications. */
internal fun failureReason(code: Int?) = when (code) {
    SmsManager.RESULT_ERROR_NO_SERVICE -> R.string.sms_failure_no_service
    SmsManager.RESULT_ERROR_RADIO_OFF -> R.string.sms_failure_radio_off
    SmsManager.RESULT_SYSTEM_ERROR -> R.string.sms_failure_rejected
    else -> R.string.sms_failure_other
}

@Composable
internal fun Bubble(text: String, mine: Boolean, mms: Boolean, footer: String) {
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
    ) {
        Surface(
            color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = if (mine) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(
                topStart = 20.dp, topEnd = 20.dp,
                bottomStart = if (mine) 20.dp else 4.dp,
                bottomEnd = if (mine) 4.dp else 20.dp,
            ),
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                if (mms) {
                    Text(
                        stringResource(if (text.isEmpty()) R.string.sms_mms else R.string.sms_mms_label),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                    )
                }
                if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodyLarge)
            }
        }
        Text(
            footer,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

@Composable
internal fun ReplyBar(
    draft: String,
    onDraft: (String) -> Unit,
    phone: SharingPhone?,
    sim: Int?,
    onSim: (Int) -> Unit,
    onSend: () -> Unit,
    canSend: Boolean = true,
) {
    val simName = phone?.sims?.firstOrNull { it.id == sim }?.name
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val sims = phone?.sims.orEmpty()
            if (sims.size > 1) {
                var open by rememberSaveable { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { open = true }) {
                        Icon(
                            painterResource(R.drawable.ic_sim_card),
                            contentDescription = stringResource(R.string.sms_choose_sim, simName ?: stringResource(R.string.sms_sim_unknown)),
                        )
                    }
                    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        sims.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.name, fontWeight = if (option.id == sim) FontWeight.Bold else FontWeight.Normal) },
                                onClick = {
                                    onSim(option.id)
                                    open = false
                                },
                            )
                        }
                    }
                }
            }
            OutlinedTextField(
                value = draft,
                onValueChange = onDraft,
                modifier = Modifier.weight(1f),
                placeholder = {
                    Text(
                        if (sims.size > 1 && simName != null) stringResource(R.string.sms_message_hint_sim, simName)
                        else stringResource(R.string.sms_message_hint),
                    )
                },
                shape = RoundedCornerShape(28.dp),
                maxLines = 5,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )
            Spacer(Modifier.size(4.dp))
            FilledIconButton(onClick = onSend, enabled = canSend && draft.isNotBlank() && phone != null) {
                Icon(painterResource(R.drawable.ic_send), contentDescription = stringResource(R.string.sms_send))
            }
        }
    }
}
