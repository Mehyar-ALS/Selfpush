package mby.selfpush.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import mby.selfpush.core.data.SmsRepository

/** Receives an inline reply to a shared text and queues it for the phone the text came from. Not exported. */
class SmsReplyReceiver : BroadcastReceiver() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun sms(): SmsRepository
    }

    override fun onReceive(context: Context, intent: Intent) {
        val sms = EntryPointAccessors.fromApplication(context, Dependencies::class.java).sms()
        val source = intent.getStringExtra(EXTRA_SOURCE) ?: return
        val sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME) ?: source
        val address = intent.getStringExtra(EXTRA_ADDRESS) ?: return
        val sim = intent.getIntExtra(EXTRA_SIM, SmsNotifications.NO_SIM).takeIf { it != SmsNotifications.NO_SIM }
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_TEXT)?.toString()?.takeIf { it.isNotBlank() } ?: return
        val result = goAsync()
        scope.launch {
            try {
                sms.reply(source, sourceName, address, text, sim)
            } finally {
                result.finish()
            }
        }
    }

    companion object {
        const val KEY_TEXT = "mby.selfpush.sms.TEXT"
        const val EXTRA_SOURCE = "mby.selfpush.sms.SOURCE"
        const val EXTRA_SOURCE_NAME = "mby.selfpush.sms.SOURCE_NAME"
        const val EXTRA_ADDRESS = "mby.selfpush.sms.ADDRESS"
        const val EXTRA_SIM = "mby.selfpush.sms.SIM"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
