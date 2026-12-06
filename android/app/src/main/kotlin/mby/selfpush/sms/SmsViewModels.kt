package mby.selfpush.sms

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import mby.selfpush.core.data.SharingPhone
import mby.selfpush.core.data.SmsAnswerOutcome
import mby.selfpush.core.data.SmsConversation
import mby.selfpush.core.data.SmsMessage
import mby.selfpush.core.data.SmsOutcome
import mby.selfpush.core.data.SmsReply
import mby.selfpush.core.data.SmsRepository
import mby.selfpush.core.data.SmsText

/**
 * A conversation of recent texts only, before the phone answers: it has no
 * thread yet, so opening it finds the thread by [SmsConversation.address].
 */
internal const val UNKNOWN_THREAD = 0L

/** The recent texts as one row per sender, newest first. */
internal fun recentConversations(texts: List<SmsText>): List<SmsConversation> =
    texts.groupBy { it.address }.values
        .map { byAddress -> byAddress.maxBy { it.at } }
        .sortedByDescending { it.at }
        .map { SmsConversation(UNKNOWN_THREAD, it.address, it.name, it.text, it.at, sim = it.sim) }

/** Texts from [address] as messages, newest first. Their IDs are negative, apart from the phone's own. */
internal fun recentMessages(texts: List<SmsText>, address: String): List<SmsMessage> =
    texts.filter { it.address == address }.sortedByDescending { it.at }
        .mapIndexed { index, text -> SmsMessage(-(index + 1L), text.text, text.at, sim = text.sim) }

/** Where an answer from the sharing phone stands. */
sealed interface PhoneAnswer {
    /** Asked; after a while without an answer it becomes [NoAnswer], which can still turn into [Answered]. */
    data object Asking : PhoneAnswer

    data object NoAnswer : PhoneAnswer

    /** The phone stopped sharing or can't read its SMS. */
    data object NotAllowed : PhoneAnswer

    data object Answered : PhoneAnswer
}

/** How long the screen waits before saying the phone didn't answer. */
private const val PATIENCE_MILLIS = 20_000L

/** How long a late answer is still taken, as long as the question lives on the server. */
private const val LATE_MILLIS = 100_000L

/**
 * Asks [phoneId] and waits for its answer: [onNoAnswer] runs after 20
 * seconds, and an answer that comes later is still returned. Null when there
 * was none at all or the app is signed out.
 */
internal suspend fun SmsRepository.request(
    phoneId: String,
    thread: Long?,
    before: Long?,
    search: String? = null,
    onNoAnswer: () -> Unit,
): SmsReply? = coroutineScope {
    val id = CompletableDeferred<String>()
    // Listen before asking, so even an instant answer is caught.
    val reply = async(start = CoroutineStart.UNDISPATCHED) { replies.first { it.from == phoneId && it.queryId == id.await() } }
    val asked = ask(phoneId, thread, before, search)
    if (asked == null) {
        reply.cancel()
        return@coroutineScope null
    }
    id.complete(asked)
    withTimeoutOrNull(PATIENCE_MILLIS) { reply.await() } ?: run {
        onNoAnswer()
        withTimeoutOrNull(LATE_MILLIS) { reply.await() }.also { if (it == null) reply.cancel() }
    }
}

data class SmsListUi(
    /** False until the sharing phones are read, so the screen doesn't flash its no-phone state. */
    val loaded: Boolean = false,
    val phones: List<SharingPhone> = emptyList(),
    val phone: SharingPhone? = null,
    val answer: PhoneAnswer = PhoneAnswer.Asking,
    val conversations: List<SmsConversation> = emptyList(),
    /** The chosen phone's texts from the last day, one row per sender; shown until it answers. */
    val recent: List<SmsConversation> = emptyList(),
    /** Counts the times the phone was asked, so a caller can wait for the answer to its own question. */
    val round: Int = 0,
)

/** The SMS tab's conversation list, asked of the chosen sharing phone each time the tab opens. */
@HiltViewModel
class SmsListViewModel @Inject constructor(
    private val sms: SmsRepository,
    private val saved: SavedStateHandle,
) : ViewModel() {
    private val chosen = saved.getStateFlow<String?>(KEY_PHONE, null)
    private val answer = MutableStateFlow<PhoneAnswer>(PhoneAnswer.Asking)
    private val round = MutableStateFlow(0)
    private val conversations = MutableStateFlow<List<SmsConversation>>(emptyList())
    private var job: Job? = null

    init {
        refresh()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val recent: Flow<List<SmsConversation>> = combine(sms.sharingPhones, chosen) { phones, id ->
        (phones.firstOrNull { it.id == id } ?: phones.firstOrNull())?.id
    }.distinctUntilChanged().flatMapLatest { id ->
        if (id == null) flowOf(emptyList()) else sms.recentTexts(id).map(::recentConversations)
    }

    val ui: StateFlow<SmsListUi> = combine(sms.sharingPhones, chosen, answer.combine(round, ::Pair), conversations, recent) {
            phones, id, (answer, round), list, recent ->
        SmsListUi(true, phones, phones.firstOrNull { it.id == id } ?: phones.firstOrNull(), answer, list, recent, round)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SmsListUi())

    fun choose(phoneId: String) {
        if (phoneId == chosen.value) return
        saved[KEY_PHONE] = phoneId
        conversations.value = emptyList()
        refresh()
    }

    /** Shows [phoneId]'s texts freshly asked for; returns the [SmsListUi.round] whose answer to wait for. */
    fun show(phoneId: String): Int {
        if (phoneId == chosen.value) refresh() else choose(phoneId)
        return round.value
    }

    /** Asks the phone again; the list stays shown meanwhile. */
    fun refresh() {
        job?.cancel()
        answer.value = PhoneAnswer.Asking
        round.value++
        job = viewModelScope.launch {
            val phones = sms.sharingPhones.first { it.isNotEmpty() }
            val phone = phones.firstOrNull { it.id == chosen.value } ?: phones.first()
            val reply = sms.request(phone.id, null, null) { answer.value = PhoneAnswer.NoAnswer }
            when (reply?.outcome) {
                null, SmsAnswerOutcome.EXPIRED -> answer.value = PhoneAnswer.NoAnswer
                SmsAnswerOutcome.NOT_ALLOWED -> answer.value = PhoneAnswer.NotAllowed
                SmsAnswerOutcome.OK -> {
                    conversations.value = reply.conversations
                    answer.value = PhoneAnswer.Answered
                }
            }
        }
    }

    private companion object {
        const val KEY_PHONE = "phone"
    }
}

/** A text written here: its send result arrives later. [outcome] is null while sending. */
data class SentHere(val commandId: String, val text: String, val at: Long, val outcome: SmsOutcome? = null, val code: Int? = null)

data class SmsThreadUi(
    val phone: SharingPhone? = null,
    val answer: PhoneAnswer = PhoneAnswer.Asking,
    /** Newest first. */
    val messages: List<SmsMessage> = emptyList(),
    /** Texts from this conversation shared here in the last day, newest first; shown until the phone answers. */
    val recent: List<SmsMessage> = emptyList(),
    val more: Boolean = false,
    val loadingOlder: Boolean = false,
    val olderFailed: Boolean = false,
    /** Newest first. */
    val sent: List<SentHere> = emptyList(),
    val sim: Int? = null,
)

/** One conversation of a sharing phone: its latest messages, Load older, and a reply box. */
@HiltViewModel(assistedFactory = SmsThreadViewModel.Factory::class)
class SmsThreadViewModel @AssistedInject constructor(
    private val sms: SmsRepository,
    @Assisted private val key: Key,
) : ViewModel() {
    data class Key(val phoneId: String, val thread: Long, val address: String, val sim: Int?)

    @AssistedFactory
    interface Factory {
        fun create(key: Key): SmsThreadViewModel
    }

    private val state = MutableStateFlow(SmsThreadUi(sim = key.sim))
    private var job: Job? = null
    /** The conversation's thread on the phone; found by address when it was opened from recent texts. */
    private var thread: Long? = key.thread.takeIf { it != UNKNOWN_THREAD }

    val ui: StateFlow<SmsThreadUi> = combine(sms.sharingPhones, state, sms.recentTexts(key.phoneId)) { phones, s, recent ->
        val phone = phones.firstOrNull { it.id == key.phoneId }
        // Without a SIM from the conversation, the phone's default one.
        s.copy(phone = phone, sim = s.sim ?: phone?.defaultSim, recent = recentMessages(recent, key.address))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), state.value)

    init {
        viewModelScope.launch {
            sms.sendResults.collect { result ->
                state.update { s ->
                    s.copy(sent = s.sent.map { if (it.commandId == result.commandId) it.copy(outcome = result.outcome, code = result.code) else it })
                }
            }
        }
        refresh()
    }

    fun refresh() {
        job?.cancel()
        job = viewModelScope.launch {
            state.update { it.copy(answer = PhoneAnswer.Asking) }
            val onNoAnswer = { state.update { it.copy(answer = PhoneAnswer.NoAnswer) } }
            if (thread == null) {
                // Opened from recent texts: find the conversation among the phone's.
                val list = sms.request(key.phoneId, null, null, onNoAnswer = onNoAnswer)
                if (list?.outcome == SmsAnswerOutcome.OK) {
                    thread = list.conversations.firstOrNull { it.address == key.address }?.thread
                    if (thread == null) {
                        state.update { it.copy(answer = PhoneAnswer.Answered) }
                        return@launch
                    }
                } else {
                    state.update { it.copy(answer = if (list?.outcome == SmsAnswerOutcome.NOT_ALLOWED) PhoneAnswer.NotAllowed else PhoneAnswer.NoAnswer) }
                    return@launch
                }
            }
            val reply = sms.request(key.phoneId, thread, null, onNoAnswer = onNoAnswer)
            state.update { s ->
                when (reply?.outcome) {
                    null, SmsAnswerOutcome.EXPIRED -> s.copy(answer = PhoneAnswer.NoAnswer)
                    SmsAnswerOutcome.NOT_ALLOWED -> s.copy(answer = PhoneAnswer.NotAllowed)
                    // Texts sent from here that went now show as the phone stored them.
                    SmsAnswerOutcome.OK -> s.copy(
                        answer = PhoneAnswer.Answered,
                        messages = reply.messages,
                        more = reply.more,
                        sent = s.sent.filter { it.outcome != SmsOutcome.SENT },
                    )
                }
            }
        }
    }

    fun loadOlder() {
        val oldest = state.value.messages.lastOrNull() ?: return
        val thread = thread ?: return
        if (state.value.loadingOlder) return
        viewModelScope.launch {
            state.update { it.copy(loadingOlder = true, olderFailed = false) }
            val reply = sms.request(key.phoneId, thread, oldest.at) { }
            state.update { s ->
                if (reply?.outcome == SmsAnswerOutcome.OK) {
                    val known = s.messages.mapTo(HashSet()) { it.id }
                    s.copy(messages = s.messages + reply.messages.filter { it.id !in known }, more = reply.more, loadingOlder = false)
                } else {
                    s.copy(loadingOlder = false, olderFailed = true)
                }
            }
        }
    }

    fun chooseSim(sim: Int) = state.update { it.copy(sim = sim) }

    fun send(text: String) {
        val phone = ui.value.phone ?: return
        val sim = ui.value.sim
        viewModelScope.launch {
            val id = sms.reply(phone.id, phone.name, key.address, text, sim) ?: return@launch
            state.update { it.copy(sent = listOf(SentHere(id, text, System.currentTimeMillis())) + it.sent) }
        }
    }
}
