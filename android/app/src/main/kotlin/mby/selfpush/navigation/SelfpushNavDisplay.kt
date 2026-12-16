package mby.selfpush.navigation

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.compose.material3.adaptive.navigation3.rememberListDetailSceneStrategy
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.rememberNavigationSuiteScaffoldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.Scene
import androidx.navigation3.ui.NavDisplay
import kotlinx.serialization.Serializable
import mby.selfpush.R
import mby.selfpush.RootViewModel
import mby.selfpush.core.model.EnrollmentLink
import mby.selfpush.core.model.SessionState
import mby.selfpush.home.HomeScreen
import mby.selfpush.inbox.InboxScreen
import mby.selfpush.inbox.PushDetailScreen
import mby.selfpush.mirroring.MirroringAppsScreen
import mby.selfpush.mirroring.MirroringScreen
import mby.selfpush.onboarding.OnboardingScreen
import mby.selfpush.pairing.PairingScreen
import mby.selfpush.send.SendScreen
import mby.selfpush.sms.NewMessageScreen
import mby.selfpush.sms.SmsListScreen
import mby.selfpush.sms.SmsPlaceholder
import mby.selfpush.sms.SmsThreadScreen
import mby.selfpush.sms.SmsThreadViewModel
import mby.selfpush.ui.LocalSharedTransitionScope
import mby.selfpush.ui.ScreenTransitions

/** A sign-in link the activity received; [link] is null when it could not be parsed. */
@Immutable
class IncomingLink(val link: EnrollmentLink?)

/** A shared text's notification was tapped: open its conversation from sharing phone [phoneId]. */
@Immutable
data class OpenSms(val phoneId: String, val address: String)

// Navigation keys are serializable so the back stack survives process death.
@Serializable
data object Inbox : NavKey

@Serializable
data class PushDetail(val id: String) : NavKey

/** Writing a push in the app. */
@Serializable
data object NewPush : NavKey

@Serializable
data object Device : NavKey

@Serializable
data object Pairing : NavKey

@Serializable
data object Mirroring : NavKey

@Serializable
data object MirroringApps : NavKey

@Serializable
data object SmsList : NavKey

/** A conversation of sharing phone [phoneId]; [title] is its contact name or number. */
@Serializable
data class SmsThread(val phoneId: String, val thread: Long, val address: String, val title: String, val sim: Int?) : NavKey

/** A text to any number or contact, sent from sharing phone [phoneId]. */
@Serializable
data class NewSms(val phoneId: String) : NavKey

/** Shows onboarding while signed out and the signed-in app otherwise. */
@Composable
fun SelfpushApp(
    incomingLink: IncomingLink?,
    onLinkConsumed: () -> Unit,
    openPush: String?,
    onPushOpened: () -> Unit,
    openSms: OpenSms?,
    onSmsOpened: () -> Unit,
    openNewPush: Boolean,
    onNewPushOpened: () -> Unit,
    viewModel: RootViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var wasSignedOut by rememberSaveable { mutableStateOf(false) }
    var justEnrolled by rememberSaveable { mutableStateOf(false) }

    // Signing in from onboarding is the moment to ask for notifications.
    val signedIn = state is SessionState.SignedIn
    val signedOut = state is SessionState.SignedOut
    LaunchedEffect(signedIn, signedOut) {
        if (signedOut) wasSignedOut = true
        if (signedIn && wasSignedOut) {
            wasSignedOut = false
            justEnrolled = true
        }
    }
    // A notification from before a sign-out has nothing to open.
    LaunchedEffect(signedOut, openPush) {
        if (signedOut && openPush != null) onPushOpened()
    }
    LaunchedEffect(signedOut, openSms) {
        if (signedOut && openSms != null) onSmsOpened()
    }
    LaunchedEffect(signedOut, openNewPush) {
        if (signedOut && openNewPush) onNewPushOpened()
    }

    when (val current = state) {
        SessionState.Loading -> Unit
        is SessionState.SignedOut -> OnboardingScreen(
            signOutReason = current.reason,
            incomingLink = incomingLink,
            onLinkConsumed = onLinkConsumed,
        )
        is SessionState.SignedIn -> SelfpushNavDisplay(
            requestNotifications = justEnrolled,
            onNotificationsRequested = { justEnrolled = false },
            openPush = openPush,
            onPushOpened = onPushOpened,
            openSms = openSms,
            onSmsOpened = onSmsOpened,
            openNewPush = openNewPush,
            onNewPushOpened = onNewPushOpened,
        )
    }
}

/** The app's top-level destinations, one tab each. */
enum class Tab(val key: NavKey, @StringRes val label: Int, @DrawableRes val icon: Int) {
    INBOX(Inbox, R.string.tab_inbox, R.drawable.ic_inbox),
    MIRRORING(Mirroring, R.string.tab_mirroring, R.drawable.ic_notifications),
    SMS(SmsList, R.string.tab_sms, R.drawable.ic_sms),
    DEVICES(Device, R.string.tab_devices, R.drawable.ic_smartphone),
}

/** Entry metadata: the tab a screen belongs to, to fade between tabs and slide within one. */
private const val TAB = "selfpush.tab"

/** Entry metadata: the screen grows out of the card that opened it. */
private const val GROWS = "selfpush.grows"

private fun Tab.meta(): Map<String, Any> = mapOf(TAB to this)

private fun Scene<*>.tab(): Any? = entries.lastOrNull()?.metadata?.get(TAB)

private fun Scene<*>.grows(): Boolean = entries.lastOrNull()?.metadata?.get(GROWS) == true

/**
 * The signed-in app: a tab bar (a rail on large screens) over one back stack
 * per tab. Back leaves a tab's own screens first, then returns to the inbox,
 * the way out of the app. The SMS tab opens the texts of a paired phone that
 * shares them; its list and conversation sit side by side on large screens.
 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun SelfpushNavDisplay(
    requestNotifications: Boolean,
    onNotificationsRequested: () -> Unit,
    openPush: String?,
    onPushOpened: () -> Unit,
    openSms: OpenSms?,
    onSmsOpened: () -> Unit,
    openNewPush: Boolean,
    onNewPushOpened: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var tab by rememberSaveable { mutableStateOf(Tab.INBOX) }
    val stacks = Tab.entries.associateWith { rememberNavBackStack(it.key) }
    val stack = stacks.getValue(tab)

    val directive = calculatePaneScaffoldDirective(currentWindowAdaptiveInfo())
    val twoPane = directive.maxHorizontalPartitions > 1
    val listDetail = rememberListDetailSceneStrategy<NavKey>(directive = directive)
    // A conversation on a phone takes the whole screen, like a messaging app; the keyboard sits under the reply box.
    val navigation = rememberNavigationSuiteScaffoldState()
    // So does writing a push: the Send button sits on the keyboard.
    val hideNavigation = !twoPane && (stack.lastOrNull() is SmsThread || stack.lastOrNull() is NewSms || stack.lastOrNull() is NewPush)
    LaunchedEffect(hideNavigation) {
        if (hideNavigation) navigation.hide() else navigation.show()
    }

    fun goBack() {
        if (stack.size > 1) stack.removeLastOrNull() else tab = Tab.INBOX
    }

    LaunchedEffect(openPush) {
        if (openPush != null) {
            tab = Tab.INBOX
            val inbox = stacks.getValue(Tab.INBOX)
            val key = PushDetail(openPush)
            if (inbox.lastOrNull() != key) inbox.add(key)
            onPushOpened()
        }
    }

    LaunchedEffect(openNewPush) {
        if (openNewPush) {
            tab = Tab.INBOX
            val inbox = stacks.getValue(Tab.INBOX)
            if (inbox.lastOrNull() != NewPush) inbox.add(NewPush)
            onNewPushOpened()
        }
    }

    // The conversation a tapped text notification asks for, until the list finds it.
    var smsToOpen by remember { mutableStateOf<OpenSms?>(null) }
    LaunchedEffect(openSms) {
        if (openSms != null) {
            tab = Tab.SMS
            val sms = stacks.getValue(Tab.SMS)
            while (sms.size > 1) sms.removeLastOrNull()
            smsToOpen = openSms
            onSmsOpened()
        }
    }

    // Each tab keeps its own saved state and ViewModels while another tab is shown.
    val entries = stacks.mapValues { (_, tabStack) ->
        rememberDecoratedNavEntries(
            backStack = tabStack,
            entryDecorators = listOf(
                rememberSaveableStateHolderNavEntryDecorator(),
                rememberViewModelStoreNavEntryDecorator(),
            ),
            entryProvider = entryProvider {
                entry<Inbox>(metadata = Tab.INBOX.meta()) {
                    InboxScreen(
                        requestNotifications = requestNotifications,
                        onNotificationsRequested = onNotificationsRequested,
                        onOpenPush = { stacks.getValue(Tab.INBOX).add(PushDetail(it)) },
                        onSend = { stacks.getValue(Tab.INBOX).let { inbox -> if (inbox.lastOrNull() != NewPush) inbox.add(NewPush) } },
                    )
                }
                entry<NewPush>(metadata = Tab.INBOX.meta()) { SendScreen(onBack = ::goBack) }
                entry<PushDetail>(metadata = Tab.INBOX.meta() + (GROWS to true)) { key -> PushDetailScreen(key.id, onBack = ::goBack) }
                entry<Mirroring>(metadata = Tab.MIRRORING.meta()) {
                    MirroringScreen(onOpenApps = { stacks.getValue(Tab.MIRRORING).add(MirroringApps) })
                }
                entry<MirroringApps>(metadata = Tab.MIRRORING.meta()) { MirroringAppsScreen(onBack = ::goBack) }
                entry<SmsList>(metadata = ListDetailSceneStrategy.listPane(detailPlaceholder = { SmsPlaceholder() }) + Tab.SMS.meta()) {
                    val smsStack = stacks.getValue(Tab.SMS)
                    SmsListScreen(
                        open = smsToOpen,
                        onOpenHandled = { smsToOpen = null },
                        selectedThread = (smsStack.lastOrNull() as? SmsThread)?.thread,
                        detailOpen = smsStack.size > 1,
                        onOpenSharing = { tab = Tab.MIRRORING },
                        onNewMessage = { phoneId ->
                            while (smsStack.size > 1) smsStack.removeLastOrNull()
                            smsStack.add(NewSms(phoneId))
                        },
                        onOpen = { phoneId, conversation ->
                            val key = SmsThread(
                                phoneId, conversation.thread, conversation.address, conversation.name ?: conversation.address, conversation.sim,
                            )
                            // One conversation at a time: a new one replaces the open one.
                            while (smsStack.size > 1) smsStack.removeLastOrNull()
                            smsStack.add(key)
                        },
                    )
                }
                entry<NewSms>(metadata = ListDetailSceneStrategy.detailPane() + Tab.SMS.meta()) { key ->
                    NewMessageScreen(phoneId = key.phoneId, showBack = !twoPane, onBack = ::goBack)
                }
                entry<SmsThread>(metadata = ListDetailSceneStrategy.detailPane() + Tab.SMS.meta()) { key ->
                    SmsThreadScreen(
                        key = SmsThreadViewModel.Key(key.phoneId, key.thread, key.address, key.sim),
                        title = key.title,
                        // Beside the list there is nothing to go back to.
                        showBack = !twoPane,
                        onBack = ::goBack,
                    )
                }
                entry<Device>(metadata = Tab.DEVICES.meta()) { HomeScreen(onOpenPairing = { stacks.getValue(Tab.DEVICES).add(Pairing) }) }
                entry<Pairing>(metadata = Tab.DEVICES.meta()) { PairingScreen(onBack = ::goBack) }
            },
        )
    }
    val shown = if (tab == Tab.INBOX) entries.getValue(Tab.INBOX) else entries.getValue(Tab.INBOX) + entries.getValue(tab)

    NavigationSuiteScaffold(
        modifier = modifier,
        state = navigation,
        navigationSuiteItems = {
            Tab.entries.forEach { item ->
                item(
                    selected = item == tab,
                    onClick = {
                        // Selecting the open tab again goes back to its first screen.
                        if (item == tab) stacks.getValue(item).let { s -> while (s.size > 1) s.removeLastOrNull() }
                        tab = item
                    },
                    icon = { Icon(painterResource(item.icon), contentDescription = null) },
                    label = { Text(stringResource(item.label)) },
                )
            }
        },
    ) {
        val motion = MaterialTheme.motionScheme
        val transitions = remember(motion) { ScreenTransitions<NavKey>(motion, tabOf = { it.tab() }, grows = { it.grows() }) }
        SharedTransitionLayout {
            CompositionLocalProvider(LocalSharedTransitionScope provides this) {
                NavDisplay(
                    entries = shown,
                    sceneStrategies = listOf(listDetail),
                    sharedTransitionScope = this,
                    transitionSpec = transitions.forward,
                    popTransitionSpec = transitions.back,
                    predictivePopTransitionSpec = transitions.predictiveBack,
                    onBack = ::goBack,
                )
            }
        }
    }
}
