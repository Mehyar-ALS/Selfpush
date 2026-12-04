package mby.selfpush.sms

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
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
                sms.incoming(address, contactName(app, address), text, at, sim, simName(app, sim))
            } finally {
                result.finish()
            }
        }
    }

    private fun contactName(context: Context, address: String): String? {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
        return context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }

    /** The SIM's name, only when the phone has more than one. */
    private fun simName(context: Context, sim: Int?): String? {
        if (sim == null) return null
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return null
        val subscriptions = context.getSystemService(SubscriptionManager::class.java)
        return try {
            val active = subscriptions.activeSubscriptionInfoList.orEmpty()
            if (active.size < 2) null else active.firstOrNull { it.subscriptionId == sim }?.displayName?.toString()
        } catch (_: SecurityException) {
            null
        }
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
