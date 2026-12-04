package mby.selfpush.sms

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import dagger.Binds
import dagger.Module
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import mby.selfpush.core.data.SmsRepository
import mby.selfpush.core.data.SmsSender

/**
 * Sends texts asked for by another device, through Android's SMS service.
 * Android stores each sent text, so it also shows in the phone's own SMS app.
 * Only the "sent" result is followed: delivery reports can't be trusted.
 */
@Singleton
class AndroidSmsSender @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : SmsSender {
    override fun send(commandId: String, to: String, text: String, sim: Int?): Boolean {
        if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return false
        val manager = manager(sim) ?: return false
        return try {
            val parts = manager.divideMessage(text)
            // Android reports each part; the last one stands for the text.
            val sent = PendingIntent.getBroadcast(
                context, commandId.hashCode(),
                Intent(context, SmsSentReceiver::class.java).putExtra(SmsSentReceiver.EXTRA_COMMAND, commandId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
            )
            val intents = ArrayList<PendingIntent?>(parts.size).apply {
                repeat(parts.size - 1) { add(null) }
                add(sent)
            }
            manager.sendMultipartTextMessage(to, null, parts, intents, null)
            true
        } catch (_: RuntimeException) {
            // An invalid number or SIM, or no SMS service on this device.
            false
        }
    }

    private fun manager(sim: Int?): SmsManager? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = context.getSystemService(SmsManager::class.java) ?: return null
            return if (sim != null) base.createForSubscriptionId(sim) else base
        }
        @Suppress("DEPRECATION")
        return if (sim != null) SmsManager.getSmsManagerForSubscriptionId(sim) else SmsManager.getDefault()
    }
}

/** Android's report on a text sent for another device. Not exported. */
class SmsSentReceiver : BroadcastReceiver() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun sms(): SmsRepository
    }

    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.getStringExtra(EXTRA_COMMAND) ?: return
        val code = resultCode.takeIf { it != Activity.RESULT_OK }
        val sms = EntryPointAccessors.fromApplication(context, Dependencies::class.java).sms()
        val result = goAsync()
        scope.launch {
            try {
                sms.sent(command, code)
            } finally {
                result.finish()
            }
        }
    }

    companion object {
        const val EXTRA_COMMAND = "mby.selfpush.sms.COMMAND"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal interface SmsSenderModule {
    @Binds
    fun smsSender(impl: AndroidSmsSender): SmsSender
}
