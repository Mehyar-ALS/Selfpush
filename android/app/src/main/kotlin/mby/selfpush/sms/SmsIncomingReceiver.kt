package mby.selfpush.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SubscriptionManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import mby.selfpush.core.data.SmsRepository

/**
 * Sees each text as it arrives on this phone and, while sharing is on, passes
 * it on. The phone's own SMS app still receives and stores it as usual. Only
 * the system can send this broadcast: it holds BROADCAST_SMS.
 */
class SmsIncomingReceiver : BroadcastReceiver() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun sms(): SmsRepository
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent).orEmpty()
        val address = parts.firstOrNull()?.originatingAddress ?: return
        val text = parts.joinToString("") { it.messageBody.orEmpty() }
        val at = parts.first().timestampMillis
        val sim = intent.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, SubscriptionManager.INVALID_SUBSCRIPTION_ID)
            .takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
        val sms = EntryPointAccessors.fromApplication(context, Dependencies::class.java).sms()
        val app = context.applicationContext
        val result = goAsync()
        scope.launch {
            try {
                sms.incoming(address, SmsLookup.contactName(app, address), text, at, sim, SmsLookup.simName(app, sim))
            } finally {
                result.finish()
            }
        }
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
