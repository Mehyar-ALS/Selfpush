package mby.selfpush.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.net.toUri
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import mby.selfpush.core.data.SmsContact
import mby.selfpush.core.data.SmsConversation
import mby.selfpush.core.data.SmsMessage
import mby.selfpush.core.data.SmsMessageState
import mby.selfpush.core.data.SmsSim
import mby.selfpush.core.data.SmsStore

/**
 * Reads this phone's SMS store for another device's SMS tab. Texts only:
 * an MMS shows its text part, if it has one, marked as MMS. Nothing is logged.
 */
class AndroidSmsStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : SmsStore {
    private val resolver get() = context.contentResolver

    override fun conversations(limit: Int): List<SmsConversation>? {
        if (!granted(Manifest.permission.READ_SMS)) return null
        val found = LinkedHashMap<Long, SmsConversation>()
        val names = HashMap<String, String?>()
        var rows = 0
        resolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(
                Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE,
                Telephony.Sms.TYPE, Telephony.Sms.READ, Telephony.Sms.SUBSCRIPTION_ID,
            ),
            Telephony.Sms.TYPE + " != ?", arrayOf(Telephony.Sms.MESSAGE_TYPE_DRAFT.toString()),
            Telephony.Sms.DATE + " DESC",
        )?.use { c ->
            // Newest first: the first row of a thread is its last message. Older rows only add unread.
            while (c.moveToNext() && rows++ < MAX_ROWS) {
                val thread = c.getLong(0)
                val type = c.getInt(4)
                val unread = type == Telephony.Sms.MESSAGE_TYPE_INBOX && c.getInt(5) == 0
                val known = found[thread]
                if (known != null) {
                    if (unread && !known.unread) found[thread] = known.copy(unread = true)
                    continue
                }
                if (found.size >= limit) continue
                val address = c.getString(1) ?: continue
                found[thread] = SmsConversation(
                    thread = thread,
                    address = address,
                    name = names.getOrPut(address) { SmsLookup.contactName(context, address) },
                    snippet = c.getString(2).orEmpty(),
                    at = c.getLong(3),
                    mine = type != Telephony.Sms.MESSAGE_TYPE_INBOX,
                    unread = unread,
                    sim = c.getInt(6).takeIf { it >= 0 },
                )
            }
        } ?: return null
        return found.values.toList()
    }

    override fun threadOf(address: String): Long? {
        if (!granted(Manifest.permission.READ_SMS)) return null
        return try {
            Telephony.Threads.getOrCreateThreadId(context, address)
        } catch (_: RuntimeException) {
            null
        }
    }

    override fun nameOf(address: String): String? = SmsLookup.contactName(context, address)

    override fun messages(thread: Long, before: Long?, limit: Int): List<SmsMessage>? {
        if (!granted(Manifest.permission.READ_SMS)) return null
        val texts = mutableListOf<SmsMessage>()
        val selection = Telephony.Sms.THREAD_ID + " = ? AND " + Telephony.Sms.TYPE + " != ?" +
            if (before != null) " AND " + Telephony.Sms.DATE + " < ?" else ""
        val args = listOfNotNull(thread.toString(), Telephony.Sms.MESSAGE_TYPE_DRAFT.toString(), before?.toString()).toTypedArray()
        resolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.SUBSCRIPTION_ID),
            selection, args, Telephony.Sms.DATE + " DESC LIMIT " + limit,
        )?.use { c ->
            while (c.moveToNext()) {
                texts += SmsMessage(
                    id = c.getLong(0),
                    text = c.getString(1).orEmpty(),
                    at = c.getLong(2),
                    state = smsState(c.getInt(3)),
                    sim = c.getInt(4).takeIf { it >= 0 },
                )
            }
        } ?: return null
        return (texts + mms(thread, before, limit)).sortedByDescending { it.at }.take(limit)
    }

    /** MMS in [thread], with only their text part; their ids are negative to keep them apart from SMS ids. */
    private fun mms(thread: Long, before: Long?, limit: Int): List<SmsMessage> {
        val found = mutableListOf<SmsMessage>()
        // MMS dates are in seconds.
        val selection = Telephony.Mms.THREAD_ID + " = ?" + if (before != null) " AND " + Telephony.Mms.DATE + " < ?" else ""
        val args = listOfNotNull(thread.toString(), before?.let { ((it + 999) / 1000).toString() }).toTypedArray()
        try {
            resolver.query(
                Telephony.Mms.CONTENT_URI,
                arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX, Telephony.Mms.SUBSCRIPTION_ID),
                selection, args, Telephony.Mms.DATE + " DESC LIMIT " + limit,
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    found += SmsMessage(
                        id = -id,
                        text = mmsText(id),
                        at = c.getLong(1) * 1000,
                        state = if (c.getInt(2) == Telephony.Mms.MESSAGE_BOX_INBOX) SmsMessageState.RECEIVED else SmsMessageState.SENT,
                        sim = c.getInt(3).takeIf { it >= 0 },
                        mms = true,
                    )
                }
            }
        } catch (_: RuntimeException) {
            // Some phones have no MMS store; texts still show.
        }
        return found
    }

    private fun mmsText(id: Long): String =
        resolver.query(
            "content://mms/part".toUri(), arrayOf("text"), "mid = ? AND ct = ?", arrayOf(id.toString(), "text/plain"), null,
        )?.use { c -> buildString { while (c.moveToNext()) c.getString(0)?.let(::append) } }.orEmpty()

    override fun contacts(search: String, limit: Int): List<SmsContact> {
        if (!granted(Manifest.permission.READ_CONTACTS)) return emptyList()
        val found = LinkedHashMap<String, SmsContact>()
        context.contentResolver.query(
            Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(search)),
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.LABEL,
            ),
            null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC",
        )?.use { c ->
            while (c.moveToNext() && found.size < limit) {
                val number = c.getString(1) ?: continue
                val name = c.getString(0) ?: number
                val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(context.resources, c.getInt(2), c.getString(3)).toString()
                // The same number saved twice shows once.
                found.putIfAbsent(name + "\n" + number.filter { it.isDigit() || it == '+' }, SmsContact(name, number, label))
            }
        }
        return found.values.toList()
    }

    override fun sims(): List<SmsSim> {
        if (!granted(Manifest.permission.READ_PHONE_STATE)) return emptyList()
        return try {
            context.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty()
                .map { SmsSim(it.subscriptionId, it.displayName?.toString() ?: it.carrierName?.toString() ?: "SIM ${it.simSlotIndex + 1}") }
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    override fun defaultSim(): Int? = SmsManager.getDefaultSmsSubscriptionId().takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }

    private fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun smsState(type: Int) = when (type) {
        Telephony.Sms.MESSAGE_TYPE_INBOX -> SmsMessageState.RECEIVED
        Telephony.Sms.MESSAGE_TYPE_SENT -> SmsMessageState.SENT
        Telephony.Sms.MESSAGE_TYPE_FAILED -> SmsMessageState.FAILED
        else -> SmsMessageState.SENDING
    }

    private companion object {
        /** Stops scanning a huge history once enough conversations are found. */
        const val MAX_ROWS = 5000
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal interface SmsStoreModule {
    @Binds
    fun smsStore(impl: AndroidSmsStore): SmsStore
}
