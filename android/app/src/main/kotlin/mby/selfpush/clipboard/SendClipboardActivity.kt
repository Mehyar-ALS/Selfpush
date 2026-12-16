package mby.selfpush.clipboard

import android.content.ClipboardManager
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import mby.selfpush.R
import mby.selfpush.core.data.OutboxRepository
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.model.SendTarget
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.model.parseSharedText
import mby.selfpush.core.model.tooLong

/**
 * Sends the text on the clipboard to every other device, then closes. It is
 * an invisible activity because Android lets only the app in front read the
 * clipboard, and it reads it once its window has focus.
 */
@AndroidEntryPoint
class SendClipboardActivity : ComponentActivity() {
    @Inject
    lateinit var sessions: SessionRepository

    @Inject
    lateinit var outbox: OutboxRepository

    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A recreated activity has already sent, or given up.
        if (savedInstanceState != null) finish()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || started || isFinishing) return
        started = true
        val text = getSystemService(ClipboardManager::class.java)
            ?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(this)
            ?.toString()
        lifecycleScope.launch {
            val session = sessions.state.first { it != SessionState.Loading } as? SessionState.SignedIn
            val push = parseSharedText(text, null)
            val message = when {
                session == null -> R.string.clipboard_signed_out
                session.accountDisabled -> R.string.home_account_disabled
                push == null -> R.string.clipboard_empty
                push.tooLong -> R.string.clipboard_too_long
                outbox.send(push, SendTarget.AllDevices) -> {
                    window.decorView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    R.string.clipboard_sending
                }
                else -> R.string.clipboard_signed_out
            }
            done(message)
        }
    }

    private fun done(@StringRes message: Int) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        finish()
    }
}
