package mby.selfpush.smsspike

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.telephony.SmsManager

/** Logs whether a sent SMS left the phone and was delivered, and whether Android stored it as sent. */
class SendResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val stage = intent.getStringExtra(EXTRA_STAGE)
        val code = when (resultCode) {
            Activity.RESULT_OK -> "OK"
            SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "generic failure"
            SmsManager.RESULT_ERROR_NO_SERVICE -> "no service"
            SmsManager.RESULT_ERROR_RADIO_OFF -> "radio off"
            SmsManager.RESULT_ERROR_NULL_PDU -> "null PDU"
            else -> "code $resultCode"
        }
        EventLog.add("$stage: $code")
        if (stage == STAGE_SENT) {
            val app = context.applicationContext
            Handler(Looper.getMainLooper()).postDelayed({
                EventLog.add("newest sent message after 3 s: ${SmsFacts.newest(app, Telephony.Sms.MESSAGE_TYPE_SENT)}")
            }, 3_000)
        }
    }

    companion object {
        const val EXTRA_STAGE = "stage"
        const val STAGE_SENT = "sent"
        const val STAGE_DELIVERED = "delivered"
    }
}
