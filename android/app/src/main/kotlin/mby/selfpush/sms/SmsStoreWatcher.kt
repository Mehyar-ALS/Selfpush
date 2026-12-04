package mby.selfpush.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.time.Duration
import kotlinx.coroutines.flow.first
import mby.selfpush.core.data.SmsRepository

/**
 * Watches the phone's SMS store, so a text is shared even when Android
 * doesn't announce it to Selfpush. Some phones announce new texts only to
 * apps in the foreground, but every app that can read SMS may be woken when
 * the store changes. Texts announced and found both are shared once.
 */
object SmsStoreWatcher {
    private const val WORK = "sms-store"

    /**
     * Waits for the next change to the SMS store. From inside a run the next
     * wait is appended and starts once the run ends; [policy] KEEP leaves a
     * wait that is already set up, and REPLACE starts over.
     */
    fun watch(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.APPEND_OR_REPLACE) {
        val request = OneTimeWorkRequest.Builder(SmsStoreWorker::class.java)
            .setConstraints(
                Constraints.Builder()
                    .addContentUriTrigger(Telephony.Sms.CONTENT_URI, true)
                    .setTriggerContentUpdateDelay(Duration.ofMillis(500))
                    .setTriggerContentMaxDelay(Duration.ofSeconds(2))
                    .build(),
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, policy, request)
    }

    fun stop(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK)
    }

    /** The newest message already in the SMS store; sharing starts after it. */
    fun newestId(context: Context): Long {
        if (context.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return 0
        return context.contentResolver.query(
            Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID), null, null, Telephony.Sms._ID + " DESC LIMIT 1",
        )?.use { if (it.moveToFirst()) it.getLong(0) else 0 } ?: 0
    }
}

@HiltWorker
class SmsStoreWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val sms: SmsRepository,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val position = sms.storePosition() ?: return Result.success()
        if (context.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return Result.success()
        if (position == 0L) {
            // Sharing was turned on before the store was watched: start after the newest text, never with the history.
            sms.storeRead(SmsStoreWatcher.newestId(context))
            if (sms.shareEnabled.first()) SmsStoreWatcher.watch(context)
            return Result.success()
        }
        var last = position
        var rows = -1
        context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE_SENT, Telephony.Sms.DATE, Telephony.Sms.SUBSCRIPTION_ID),
            Telephony.Sms._ID + " > ?", arrayOf(position.toString()), Telephony.Sms._ID + " ASC LIMIT " + MAX_PER_RUN,
        )?.use { c ->
            rows = c.count
            while (c.moveToNext()) {
                val id = c.getLong(0)
                last = id
                val address = c.getString(1) ?: continue
                val text = c.getString(2).orEmpty()
                // The sender's timestamp, as Android announces it; the phone's own one if it is missing.
                val sentAt = c.getLong(3).takeIf { it > 0 } ?: c.getLong(4)
                val sim = c.getInt(5).takeIf { it >= 0 }
                sms.incoming(address, SmsLookup.contactName(context, address), text, sentAt, sim, SmsLookup.simName(context, sim), storeId = id)
            }
        }
        // Counts only: never a number or a text.
        Log.i(TAG, "SMS store after $position: ${if (rows < 0) "no cursor" else "$rows new"}, now at $last")
        if (last > position) sms.storeRead(last)
        // Each wait ends with one change; wait for the next one while sharing is on.
        if (sms.shareEnabled.first()) SmsStoreWatcher.watch(context)
        return Result.success()
    }

    private companion object {
        const val MAX_PER_RUN = 50
        const val TAG = "SelfpushSms"
    }
}
