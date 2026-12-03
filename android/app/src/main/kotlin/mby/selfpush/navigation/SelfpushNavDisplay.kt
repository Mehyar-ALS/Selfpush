package mby.selfpush.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import kotlinx.serialization.Serializable
import mby.selfpush.RootViewModel
import mby.selfpush.core.model.EnrollmentLink
import mby.selfpush.core.model.SessionState
import mby.selfpush.home.HomeScreen
import mby.selfpush.inbox.InboxScreen
import mby.selfpush.inbox.PushDetailScreen
import mby.selfpush.onboarding.OnboardingScreen
import mby.selfpush.pairing.PairingScreen

/** A sign-in link the activity received; [link] is null when it could not be parsed. */
@Immutable
class IncomingLink(val link: EnrollmentLink?)

// Navigation keys are serializable so the back stack survives process death.
@Serializable
data object Inbox : NavKey

@Serializable
data class PushDetail(val id: String) : NavKey

@Serializable
data object Device : NavKey

@Serializable
data object Pairing : NavKey

/** Shows onboarding while signed out and the signed-in app otherwise. */
@Composable
fun SelfpushApp(
    incomingLink: IncomingLink?,
    onLinkConsumed: () -> Unit,
    openPush: String?,
    onPushOpened: () -> Unit,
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
        )
    }
}

@Composable
fun SelfpushNavDisplay(
    requestNotifications: Boolean,
    onNotificationsRequested: () -> Unit,
    openPush: String?,
    onPushOpened: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val backStack = rememberNavBackStack(Inbox)

    LaunchedEffect(openPush) {
        if (openPush != null) {
            val key = PushDetail(openPush)
            if (backStack.lastOrNull() != key) backStack.add(key)
            onPushOpened()
        }
    }

    NavDisplay(
        backStack = backStack,
        modifier = modifier,
        onBack = { backStack.removeLastOrNull() },
        // Each screen gets its own ViewModels, cleared when it leaves the back stack.
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        entryProvider = entryProvider {
            entry<Inbox> {
                InboxScreen(
                    requestNotifications = requestNotifications,
                    onNotificationsRequested = onNotificationsRequested,
                    onOpenPush = { backStack.add(PushDetail(it)) },
                    onOpenDevice = { backStack.add(Device) },
                )
            }
            entry<PushDetail> { key -> PushDetailScreen(key.id, onBack = { backStack.removeLastOrNull() }) }
            entry<Device> {
                HomeScreen(
                    onBack = { backStack.removeLastOrNull() },
                    onOpenPairing = { backStack.add(Pairing) },
                )
            }
            entry<Pairing> { PairingScreen(onBack = { backStack.removeLastOrNull() }) }
        },
    )
}