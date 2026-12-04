package mby.selfpush.sms

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import mby.selfpush.R

/** Copies a one-time code from a shared text's notification. Not exported. */
class CopyCodeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = intent.getStringExtra(EXTRA_CODE) ?: return
        val clip = ClipData.newPlainText(context.getString(R.string.sms_code_label), code)
        // Marked sensitive, so Android doesn't show the code in its clipboard preview.
        clip.description.extras = PersistableBundle().apply { putBoolean(EXTRA_IS_SENSITIVE, true) }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        // Android 13 and newer confirm a copy themselves.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, R.string.sms_code_copied, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val EXTRA_CODE = "mby.selfpush.sms.CODE"

        /** ClipDescription.EXTRA_IS_SENSITIVE, named from Android 13; older versions ignore it. */
        private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
    }
}
