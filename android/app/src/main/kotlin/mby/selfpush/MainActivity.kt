package mby.selfpush

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dagger.hilt.android.AndroidEntryPoint
import mby.selfpush.core.model.parseEnrollmentLink
import mby.selfpush.navigation.IncomingLink
import mby.selfpush.navigation.SelfpushApp
import mby.selfpush.ui.theme.SelfpushTheme

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private var pendingLink by mutableStateOf<IncomingLink?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // A recreated activity still carries the original intent, which was already used.
        if (savedInstanceState == null) takeLink(intent)
        setContent {
            SelfpushTheme {
                SelfpushApp(incomingLink = pendingLink, onLinkConsumed = { pendingLink = null })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeLink(intent)
    }

    private fun takeLink(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) return
        val data = intent.dataString ?: return
        pendingLink = IncomingLink(parseEnrollmentLink(data, allowPrivateHttp = BuildConfig.DEBUG))
    }
}
