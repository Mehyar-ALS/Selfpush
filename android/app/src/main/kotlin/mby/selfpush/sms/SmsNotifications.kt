package mby.selfpush.sms

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationChannelGroupCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import mby.selfpush.MainActivity
import mby.selfpush.R
import mby.selfpush.core.data.SmsCodes
import mby.selfpush.core.data.SmsDisplay
import mby.selfpush.core.data.SmsOutcome
import mby.selfpush.core.data.SmsText

/**
 * Shows texts that another phone shares: one conversation notification per
 * sender, with an inline reply and, when the text holds a one-time code, a
 * button that copies it. The notification is the only copy: nothing else is
 * kept here, and it times out after a day.
 */
@Singleton
class SmsNotifications @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : SmsDisplay {
    private val manager = NotificationManagerCompat.from(context)
    private val me by lazy { Person.Builder().setName(context.getString(R.string.sms_me)).build() }

    override fun show(sourceId: String, sourceName: String, text: SmsText) {
        val sender = Person.Builder().setName(text.name ?: text.address).setKey(text.address).build()
        val line = if (text.simName != null) context.getString(R.string.sms_line_sim, sourceName, text.simName) else sourceName
        post(sourceId, sourceName, text.address, text.sim, line, code = SmsCodes.find(text.text), alert = true) { style ->
            style.addMessage(text.text, text.at, sender)
        }
    }

    override fun sending(sourceId: String, sourceName: String, address: String, text: String) {
        val current = active(sourceId, address) ?: return
        val sim = current.notification.extras.getInt(EXTRA_SIM, NO_SIM).takeIf { it != NO_SIM }
        post(sourceId, sourceName, address, sim, context.getString(R.string.sms_status_sending, sourceName), code = null, alert = false) { style ->
            style.addMessage(text, System.currentTimeMillis(), me)
        }
    }

    override fun status(sourceId: String, sourceName: String, address: String, outcome: SmsOutcome, code: Int?) {
        val current = active(sourceId, address) ?: return
        val sim = current.notification.extras.getInt(EXTRA_SIM, NO_SIM).takeIf { it != NO_SIM }
        val line = when (outcome) {
            SmsOutcome.SENT -> context.getString(R.string.sms_status_sent, sourceName)
            SmsOutcome.FAILED -> context.getString(R.string.sms_status_failed, sourceName, failure(code))
            SmsOutcome.NOT_ALLOWED -> context.getString(R.string.sms_status_not_allowed, sourceName)
            SmsOutcome.EXPIRED -> context.getString(R.string.sms_status_expired, sourceName)
            SmsOutcome.UNKNOWN -> context.getString(R.string.sms_status_unknown, sourceName)
        }
        post(sourceId, sourceName, address, sim, line, code = null, alert = false) { }
    }

    /** Removes every shared text; used on sign-out. */
    fun hideAll() {
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .filter { it.tag?.startsWith(TAG_PREFIX) == true }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    /** Re-posts the conversation with [change] applied to its messages, keeping the earlier ones. */
    private fun post(
        sourceId: String,
        sourceName: String,
        address: String,
        sim: Int?,
        line: String,
        code: String?,
        alert: Boolean,
        change: (NotificationCompat.MessagingStyle) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val previous = active(sourceId, address)?.notification
        val style = previous?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }
            ?: NotificationCompat.MessagingStyle(me)
        change(style)
        while (style.messages.size > MAX_MESSAGES) style.messages.removeAt(0)
        val channel = channel(sourceId, sourceName)
        val requestBase = "$sourceId/$address".hashCode()
        val open = PendingIntent.getActivity(
            context, requestBase, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val reply = Intent(context, SmsReplyReceiver::class.java)
            .putExtra(SmsReplyReceiver.EXTRA_SOURCE, sourceId)
            .putExtra(SmsReplyReceiver.EXTRA_SOURCE_NAME, sourceName)
            .putExtra(SmsReplyReceiver.EXTRA_ADDRESS, address)
            .putExtra(SmsReplyReceiver.EXTRA_SIM, sim ?: NO_SIM)
        // Android fills in the reply text, so the intent must be mutable; it is explicit.
        val replyIntent = PendingIntent.getBroadcast(
            context, requestBase, reply, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val replyAction = NotificationCompat.Action.Builder(null, context.getString(R.string.sms_reply), replyIntent)
            .addRemoteInput(RemoteInput.Builder(SmsReplyReceiver.KEY_TEXT).setLabel(context.getString(R.string.sms_reply)).build())
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setAllowGeneratedReplies(true)
            .setShowsUserInterface(false)
            .build()
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setSubText(line)
            // A new text alerts; a status change on the same conversation doesn't.
            .setOnlyAlertOnce(!alert)
            .setAutoCancel(true)
            .setTimeoutAfter(TIMEOUT_MILLIS)
            .setGroup(TAG_PREFIX + sourceId)
            .setContentIntent(open)
            .addAction(replyAction)
            .addExtras(Bundle().apply { putInt(EXTRA_SIM, sim ?: NO_SIM) })
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, channel)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(context.getString(R.string.sms_private, sourceName))
                    .build(),
            )
        if (code != null) {
            val copy = Intent(context, CopyCodeReceiver::class.java).putExtra(CopyCodeReceiver.EXTRA_CODE, code)
            val copyIntent = PendingIntent.getBroadcast(
                context, requestBase + 1, copy, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(NotificationCompat.Action.Builder(null, context.getString(R.string.sms_copy_code, code), copyIntent).build())
        }
        manager.notify(TAG_PREFIX + sourceId, address.hashCode(), builder.build())
    }

    private fun active(sourceId: String, address: String) =
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.tag == TAG_PREFIX + sourceId && it.id == address.hashCode() }

    private fun failure(code: Int?): String = context.getString(
        when (code) {
            SMS_NO_SERVICE -> R.string.sms_failure_no_service
            SMS_RADIO_OFF -> R.string.sms_failure_radio_off
            SMS_SYSTEM_ERROR -> R.string.sms_failure_rejected
            else -> R.string.sms_failure_other
        },
    )

    private fun channel(sourceId: String, sourceName: String): String {
        manager.createNotificationChannelGroup(
            NotificationChannelGroupCompat.Builder(GROUP).setName(context.getString(R.string.channel_group_sms)).build(),
        )
        val id = "sms.$sourceId"
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(id, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.channel_sms_from, sourceName))
                .setGroup(GROUP)
                .build(),
        )
        return id
    }

    companion object {
        const val NO_SIM = -1
        private const val TAG_PREFIX = "sms:"
        private const val GROUP = "sms"
        private const val EXTRA_SIM = "mby.selfpush.sms.SIM"
        private const val MAX_MESSAGES = 25
        private const val TIMEOUT_MILLIS = 24L * 60 * 60 * 1000

        // SmsManager result codes worth naming.
        private const val SMS_NO_SERVICE = 4
        private const val SMS_RADIO_OFF = 2
        private const val SMS_SYSTEM_ERROR = 108
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal interface SmsNotificationsModule {
    @Binds
    fun smsDisplay(impl: SmsNotifications): SmsDisplay
}
