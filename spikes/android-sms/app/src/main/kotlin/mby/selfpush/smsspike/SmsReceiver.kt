package mby.selfpush.smsspike

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Telephony

/**
 * Logs each incoming SMS as it arrives, without its text or number, and
 * whether the default SMS app has stored it a few seconds later.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent).orEmpty()
        val length = parts.sumOf { it.messageBody?.length ?: 0 }
        val sub = intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1)
        EventLog.add("received SMS: ${parts.size} part(s), $length chars, from #${SmsFacts.tag(parts.firstOrNull()?.originatingAddress)}, SIM id $sub")
        val app = context.applicationContext
        Handler(Looper.getMainLooper()).postDelayed({
            EventLog.add("newest inbox message after 5 s: ${SmsFacts.newest(app, Telephony.Sms.MESSAGE_TYPE_INBOX)}")
        }, 5_000)
    }
}
