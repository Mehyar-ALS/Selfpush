package mby.selfpush.inbox

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import mby.selfpush.core.data.InboxRepository

/**
 * Runs the Copy and Open link notification buttons. It is an invisible
 * activity, not a receiver, because Android lets only an activity started
 * from a notification open another app.
 */
@AndroidEntryPoint
class NotificationActionActivity : ComponentActivity() {
    @Inject
    lateinit var inbox: InboxRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(SystemIncomingNotifier.EXTRA_PUSH_ID)
        if (id == null || savedInstanceState != null) {
            finish()
            return
        }
        lifecycleScope.launch {
            val push = inbox.item(id).first()?.push
            if (push != null) {
                when (intent.action) {
                    SystemIncomingNotifier.ACTION_COPY -> copyText(push.copyText)
                    SystemIncomingNotifier.ACTION_OPEN_LINK -> push.webLink()?.let(::openWebLink)
                }
            }
            inbox.markOpened(id)
            finish()
        }
    }
}
