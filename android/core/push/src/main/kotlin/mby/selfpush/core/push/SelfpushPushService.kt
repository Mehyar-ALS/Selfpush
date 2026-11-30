package mby.selfpush.core.push

import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.runBlocking
import mby.selfpush.core.data.InboxScheduler
import mby.selfpush.core.data.PushRepository
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * Receives UnifiedPush events. Each callback only records the event (a short
 * DataStore write, kept blocking so it finishes before the system can drop
 * the service) and leaves network calls to WorkManager.
 */
@AndroidEntryPoint
class SelfpushPushService : PushService() {
    @Inject
    lateinit var push: PushRepository

    @Inject
    lateinit var inbox: InboxScheduler

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        runBlocking { push.onNewEndpoint(endpoint.url) }
    }

    override fun onMessage(message: PushMessage, instance: String) {
        // The payload is only a hint; content is fetched with the device credential.
        val signedIn = runBlocking {
            push.isSignedIn().also { if (it) push.onHint(System.currentTimeMillis()) }
        }
        if (signedIn) inbox.sync() else UnifiedPush.unregister(this, instance)
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        runBlocking { push.onRegistrationFailed(reason.name) }
    }

    override fun onUnregistered(instance: String) {
        runBlocking { push.onEndpointRemoved() }
    }
}
