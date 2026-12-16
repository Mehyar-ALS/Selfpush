@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package mby.selfpush.sms

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.clickable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mby.selfpush.R
import mby.selfpush.core.data.SharingPhone
import mby.selfpush.core.data.SmsAnswerOutcome
import mby.selfpush.core.data.SmsContact
import mby.selfpush.core.data.SmsRepository

data class NewMessageUi(
    val phone: SharingPhone? = null,
    val to: String = "",
    val recipient: SmsContact? = null,
    /** Contacts on the phone matching [to]; null before a search has answered. */
    val matches: List<SmsContact>? = null,
    val searching: Boolean = false,
    val searchUnanswered: Boolean = false,
    /** Newest first. */
    val sent: List<SentHere> = emptyList(),
    val sim: Int? = null,
) {
    /** The number to text: the chosen contact's, or what was typed if it looks like a number. */
    val address: String?
        get() = recipient?.number ?: to.trim().takeIf { typed ->
            typed.count(Char::isDigit) >= 3 && typed.all { it.isDigit() || it in "+ -()" }
        }
}

/** Writes a text to any number or contact of a sharing phone; contacts are searched on that phone. */
@HiltViewModel(assistedFactory = NewMessageViewModel.Factory::class)
class NewMessageViewModel @AssistedInject constructor(
    private val sms: SmsRepository,
    @Assisted private val phoneId: String,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(phoneId: String): NewMessageViewModel
    }

    private val state = MutableStateFlow(NewMessageUi())

    val ui: StateFlow<NewMessageUi> = combine(sms.sharingPhones, state) { phones, s ->
        val phone = phones.firstOrNull { it.id == phoneId }
        s.copy(phone = phone, sim = s.sim ?: phone?.defaultSim)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), state.value)

    private val search = MutableStateFlow("")

    init {
        viewModelScope.launch {
            sms.sendResults.collect { result ->
                state.update { s ->
                    s.copy(sent = s.sent.map { if (it.commandId == result.commandId) it.copy(outcome = result.outcome, code = result.code) else it })
                }
            }
        }
        viewModelScope.launch { searchAsTyped() }
    }

    @OptIn(FlowPreview::class)
    private suspend fun searchAsTyped() {
        search.debounce(SEARCH_DELAY_MILLIS).collectLatest { text ->
            if (text.trim().length < MIN_SEARCH) {
                state.update { it.copy(matches = null, searching = false, searchUnanswered = false) }
                return@collectLatest
            }
            state.update { it.copy(searching = true, searchUnanswered = false) }
            val reply = sms.request(phoneId, null, null, search = text.trim()) { state.update { it.copy(searchUnanswered = true) } }
            state.update {
                if (reply?.outcome == SmsAnswerOutcome.OK) {
                    it.copy(matches = reply.contacts, searching = false, searchUnanswered = false)
                } else {
                    it.copy(searching = false, searchUnanswered = true)
                }
            }
        }
    }

    fun type(to: String) {
        state.update { it.copy(to = to) }
        search.value = to
    }

    fun choose(contact: SmsContact) {
        state.update { it.copy(recipient = contact, matches = null) }
        search.value = ""
    }

    /** Only before anything was sent: the conversation stays with one recipient. */
    fun clearRecipient() {
        if (state.value.sent.isNotEmpty()) return
        state.update { it.copy(recipient = null, to = "") }
    }

    fun chooseSim(sim: Int) = state.update { it.copy(sim = sim) }

    fun send(text: String) {
        val current = ui.value
        val phone = current.phone ?: return
        val address = current.address ?: return
        viewModelScope.launch {
            val id = sms.reply(phone.id, phone.name, address, text, current.sim) ?: return@launch
            state.update {
                // Once sent, the recipient is fixed.
                val recipient = it.recipient ?: SmsContact(address, address)
                it.copy(recipient = recipient, matches = null, sent = listOf(SentHere(id, text, System.currentTimeMillis())) + it.sent)
            }
        }
    }

    private companion object {
        const val SEARCH_DELAY_MILLIS = 400L
        const val MIN_SEARCH = 2
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewMessageScreen(phoneId: String, showBack: Boolean, onBack: () -> Unit) {
    val viewModel = hiltViewModel<NewMessageViewModel, NewMessageViewModel.Factory>(key = "new-$phoneId") { it.create(phoneId) }
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    var draft by rememberSaveable { mutableStateOf("") }
    val phoneName = ui.phone?.name.orEmpty()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.sms_new_message))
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
                canSend = ui.address != null,
            )
        },
    ) { innerPadding ->
        Column(Modifier.fillMaxSize().padding(innerPadding)) {
            val recipient = ui.recipient
            if (recipient != null) {
                InputChip(
                    selected = false,
                    onClick = viewModel::clearRecipient,
                    enabled = ui.sent.isEmpty(),
                    label = { Text(stringResource(R.string.sms_to_recipient, recipientLabel(recipient))) },
                    trailingIcon = if (ui.sent.isEmpty()) {
                        {
                            Icon(
                                painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.sms_remove_recipient),
                                modifier = Modifier.size(InputChipDefaults.IconSize),
                            )
                        }
                    } else {
                        null
                    },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            } else {
                OutlinedTextField(
                    value = ui.to,
                    onValueChange = viewModel::type,
                    label = { Text(stringResource(R.string.sms_to_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    recipient == null -> Matches(ui, phoneName, viewModel::choose)
                    else -> LazyColumn(
                        reverseLayout = true,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(ui.sent, key = { it.commandId }) { sent ->
                            Bubble(sent.text, mine = true, mms = false, footer = sentFooter(sent))
                        }
                    }
                }
            }
        }
    }
}

private fun recipientLabel(contact: SmsContact) =
    if (contact.name == contact.number) contact.number else "${contact.name} · ${contact.number}"

@Composable
private fun Matches(ui: NewMessageUi, phoneName: String, onChoose: (SmsContact) -> Unit) {
    LazyColumn(Modifier.fillMaxSize()) {
        when {
            ui.searching && ui.matches == null -> item {
                ListItem(
                    leadingContent = { LoadingIndicator(Modifier.size(32.dp)) },
                    headlineContent = {
                        Text(if (ui.searchUnanswered) stringResource(R.string.sms_no_answer, phoneName) else stringResource(R.string.sms_searching, phoneName))
                    },
                )
            }
            ui.searchUnanswered && ui.matches == null -> item {
                ListItem(headlineContent = { Text(stringResource(R.string.sms_no_answer, phoneName)) })
            }
        }
        items(ui.matches.orEmpty(), key = { it.name + "\n" + it.number }) { contact ->
            ListItem(
                modifier = Modifier.clickable { onChoose(contact) },
                leadingContent = { Avatar(contact.name) },
                headlineContent = { Text(contact.name) },
                supportingContent = { Text(listOfNotNull(contact.number, contact.label).joinToString(" · ")) },
            )
        }
        if (ui.matches?.isEmpty() == true && ui.address == null) {
            item { ListItem(headlineContent = { Text(stringResource(R.string.sms_no_contacts, phoneName)) }) }
        }
        if (ui.address != null) {
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.sms_write_to_number, ui.to.trim())) },
                    supportingContent = { Text(stringResource(R.string.sms_write_to_number_help)) },
                )
            }
        }
    }
}
