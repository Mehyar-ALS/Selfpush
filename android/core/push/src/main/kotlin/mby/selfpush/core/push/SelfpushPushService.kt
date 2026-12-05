package mby.selfpush.core.push

import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import mby.selfpush.core.data.InboxScheduler
import mby.selfpush.core.data.PushRepository
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * Receives UnifiedPush events. Each callback only records the event (a short
 * DataStore write) and leaves network calls to WorkManager.
 *
 * The connector calls these on the main thread, so they must not wait for
 * DataStore there: DataStore runs a screen's pending update on the main
 * thread while it holds its write lock, and a main thread blocked on a later
 * update never lets it run (the app froze). The events go to one background
 * consumer instead, which handles them in the order they came.
 */
@AndroidEntryPoint
class SelfpushPushService : PushService() {
    @Inject
    lateinit var push: PushRepository

    @Inject
    lateinit var inbox: InboxScheduler

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        val url = endpoint.url
        record { push.onNewEndpoint(url) }
    }

    override fun onMessage(message: PushMessage, instance: String) {
        // The payload is only a hint; content is fetched with the device credential.
        val app = applicationContext
        val at = System.currentTimeMillis()
        record {
            if (push.isSignedIn()) {
                push.onHint(at)
                inbox.sync()
            } else {
                UnifiedPush.unregister(app, instance)
            }
        }
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        val name = reason.name
        record { push.onRegistrationFailed(name) }
    }

    override fun onUnregistered(instance: String) {
        record { push.onEndpointRemoved() }
    }

    private fun record(event: suspend () -> Unit) {
        events.trySend(event)
    }

    private companion object {
        // Process-wide, so events queued just before the service is destroyed still run.
        val events = Channel<suspend () -> Unit>(Channel.UNLIMITED)

        init {
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                for (event in events) event()
            }
        }
    }
}
