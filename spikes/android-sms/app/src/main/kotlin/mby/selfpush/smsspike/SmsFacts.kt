package mby.selfpush.smsspike

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SubscriptionManager
import java.security.MessageDigest

/**
 * What the phone's SMS store looks like, as counts and dates only: the
 * spike never shows or logs a message body, a number or a name.
 */
object SmsFacts {
    val permissions = listOf(
        Manifest.permission.READ_SMS,
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.SEND_SMS,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.READ_PHONE_STATE,
    )

    fun granted(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun permissionSummary(context: Context): String = permissions.joinToString(", ") {
        it.removePrefix("android.permission.") + "=" + if (granted(context, it)) "yes" else "no"
    }

    fun defaultSmsApp(context: Context): String = Telephony.Sms.getDefaultSmsPackage(context) ?: "none"

    /** Counts the history: messages by type, conversations, dates, SIMs used, and MMS. */
    fun history(context: Context): String {
        if (!granted(context, Manifest.permission.READ_SMS)) return "history: no READ_SMS"
        val started = System.nanoTime()
        val byType = HashMap<Int, Int>()
        val threads = HashSet<Long>()
        val subs = HashSet<Int>()
        val addresses = HashSet<String>()
        var oldest = Long.MAX_VALUE
        var newest = 0L
        var total = 0
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.TYPE, Telephony.Sms.THREAD_ID, Telephony.Sms.DATE, Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.ADDRESS),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                total++
                byType.merge(c.getInt(0), 1, Int::plus)
                threads += c.getLong(1)
                val date = c.getLong(2)
                if (date < oldest) oldest = date
                if (date > newest) newest = date
                subs += c.getInt(3)
                c.getString(4)?.let { addresses += it }
            }
        } ?: return "history: query returned nothing (blocked?)"
        val millis = (System.nanoTime() - started) / 1_000_000
        val mms = context.contentResolver.query(Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms._ID), null, null, null)
            ?.use { it.count } ?: -1
        val types = byType.entries.sortedBy { it.key }.joinToString(" ") { "${typeName(it.key)}=${it.value}" }
        val days = if (total == 0) 0 else (newest - oldest) / 86_400_000
        return "history: $total SMS ($types) in ${threads.size} conversations, ${addresses.size} addresses, " +
            "spanning $days days, SIM ids ${subs.sorted()}, $mms MMS; read in $millis ms"
    }

    /** How many of the history's addresses have a contact name. */
    fun contacts(context: Context): String {
        if (!granted(context, Manifest.permission.READ_CONTACTS)) return "contacts: no READ_CONTACTS"
        if (!granted(context, Manifest.permission.READ_SMS)) return "contacts: no READ_SMS"
        val addresses = LinkedHashSet<String>()
        context.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS), null, null, Telephony.Sms.DATE + " DESC")
            ?.use { c -> while (c.moveToNext() && addresses.size < 100) c.getString(0)?.let { addresses += it } }
        val started = System.nanoTime()
        val named = addresses.count { address ->
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                ?.use { it.moveToFirst() } == true
        }
        val millis = (System.nanoTime() - started) / 1_000_000
        return "contacts: $named of ${addresses.size} recent addresses have a name; looked up in $millis ms"
    }

    @SuppressLint("MissingPermission")
    fun sims(context: Context): String {
        if (!granted(context, Manifest.permission.READ_PHONE_STATE)) return "SIMs: no READ_PHONE_STATE"
        val manager = context.getSystemService(SubscriptionManager::class.java)
        val active = manager.activeSubscriptionInfoList.orEmpty()
        return "SIMs: ${active.size} active (ids ${active.map { it.subscriptionId }}), default SMS SIM " +
            SubscriptionManager.getDefaultSmsSubscriptionId()
    }

    /** The newest message of [type], as its date and length, to check that a send or receive was stored. */
    fun newest(context: Context, type: Int): String {
        if (!granted(context, Manifest.permission.READ_SMS)) return "no READ_SMS"
        return context.contentResolver.query(
            Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.DATE, Telephony.Sms.BODY, Telephony.Sms.SUBSCRIPTION_ID),
            Telephony.Sms.TYPE + " = ?", arrayOf(type.toString()), Telephony.Sms.DATE + " DESC LIMIT 1",
        )?.use { c ->
            if (!c.moveToFirst()) {
                "none"
            } else {
                val age = (System.currentTimeMillis() - c.getLong(0)) / 1000
                "${age}s old, ${c.getString(1)?.length ?: 0} chars, SIM id ${c.getInt(2)}"
            }
        } ?: "query blocked"
    }

    /** Identifies a sender across log lines without showing the number. */
    fun tag(address: String?): String {
        if (address == null) return "none"
        val digest = MessageDigest.getInstance("SHA-256").digest(address.encodeToByteArray())
        return digest.take(3).joinToString("") { "%02x".format(it) }
    }

    private fun typeName(type: Int) = when (type) {
        Telephony.Sms.MESSAGE_TYPE_INBOX -> "inbox"
        Telephony.Sms.MESSAGE_TYPE_SENT -> "sent"
        Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "outbox"
        Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
        Telephony.Sms.MESSAGE_TYPE_QUEUED -> "queued"
        Telephony.Sms.MESSAGE_TYPE_DRAFT -> "draft"
        else -> "type$type"
    }
}
