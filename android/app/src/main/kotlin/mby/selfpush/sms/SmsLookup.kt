package mby.selfpush.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.SubscriptionManager

/** Looks up what a shared text's notification shows besides the text: the contact name and the SIM. */
internal object SmsLookup {
    fun contactName(context: Context, address: String): String? {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
        return context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }

    /** The SIM's name, only when the phone has more than one. */
    fun simName(context: Context, sim: Int?): String? {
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
}
