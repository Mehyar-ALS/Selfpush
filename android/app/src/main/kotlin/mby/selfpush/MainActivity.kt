package mby.selfpush

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import mby.selfpush.core.data.ThemeMode
import mby.selfpush.core.data.ThemeRepository
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.model.parseEnrollmentLink
import mby.selfpush.inbox.SystemIncomingNotifier
import mby.selfpush.navigation.IncomingLink
import mby.selfpush.navigation.OpenSms
import mby.selfpush.navigation.SelfpushApp
import mby.selfpush.sms.SmsNotifications
import mby.selfpush.ui.theme.SelfpushTheme

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject
    lateinit var themes: ThemeRepository

    // The same instance SelfpushApp gets from hiltViewModel(): both use this activity's store.
    private val root: RootViewModel by viewModels()

    private var pendingLink by mutableStateOf<IncomingLink?>(null)
    private var pendingPush by mutableStateOf<String?>(null)
    private var pendingSms by mutableStateOf<OpenSms?>(null)
    private var pendingNewPush by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        // The launch screen stays until the session is read, instead of a blank frame.
        installSplashScreen().setKeepOnScreenCondition { root.state.value == SessionState.Loading }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // The tab bar draws its own color behind the gesture and button bar.
        window.isNavigationBarContrastEnforced = false
        // A recreated activity still carries the original intent, which was already used.
        if (savedInstanceState == null) takeIntent(intent)
        setContent {
            val theme by themes.theme.collectAsStateWithLifecycle(ThemeMode.SYSTEM)
            SelfpushTheme(theme) {
                SelfpushApp(
                    incomingLink = pendingLink,
                    onLinkConsumed = { pendingLink = null },
                    openPush = pendingPush,
                    onPushOpened = { pendingPush = null },
                    openSms = pendingSms,
                    onSmsOpened = { pendingSms = null },
                    openNewPush = pendingNewPush,
                    onNewPushOpened = { pendingNewPush = false },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeIntent(intent)
    }

    private fun takeIntent(intent: Intent) {
        // Reopening from recents replays the intent that first started the app.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val data = intent.dataString ?: return
                pendingLink = IncomingLink(parseEnrollmentLink(data, allowPrivateHttp = BuildConfig.DEBUG))
            }
            ACTION_NEW_PUSH -> pendingNewPush = true
            SystemIncomingNotifier.ACTION_OPEN_PUSH ->
                pendingPush = intent.getStringExtra(SystemIncomingNotifier.EXTRA_PUSH_ID)
            SmsNotifications.ACTION_OPEN -> {
                val phone = intent.getStringExtra(SmsNotifications.EXTRA_PHONE) ?: return
                val address = intent.getStringExtra(SmsNotifications.EXTRA_ADDRESS) ?: return
                pendingSms = OpenSms(phone, address)
            }
        }
    }

    companion object {
        /** Opens the app on a new push, as the widget's Send button does. */
        const val ACTION_NEW_PUSH = "mby.selfpush.action.NEW_PUSH"
    }
}
