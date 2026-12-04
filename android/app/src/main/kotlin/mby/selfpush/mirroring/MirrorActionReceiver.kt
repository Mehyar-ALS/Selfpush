package mby.selfpush.mirroring

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import mby.selfpush.core.data.MirrorRepository

/**
 * Receives a tap on a button of a mirrored copy and queues the command for
 * the phone the notification came from. Only Selfpush's own notifications
 * can reach it: it is not exported.
 */
class MirrorActionReceiver : BroadcastReceiver() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun mirror(): MirrorRepository
    }

    override fun onReceive(context: Context, intent: Intent) {
        val mirror = EntryPointAccessors.fromApplication(context, Dependencies::class.java).mirror()
        val source = intent.getStringExtra(EXTRA_SOURCE) ?: return
        val sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME) ?: source
        val item = intent.getStringExtra(EXTRA_ITEM) ?: return
        val index = intent.getIntExtra(EXTRA_INDEX, DISMISS)
        val title = intent.getStringExtra(EXTRA_TITLE)
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_TEXT)?.toString()
        val result = goAsync()
        scope.launch {
            try {
                mirror.act(source, sourceName, item, action = index.takeIf { it != DISMISS }, title = title, text = text)
            } finally {
                result.finish()
            }
        }
    }

    companion object {
        const val DISMISS = -1
        const val KEY_TEXT = "mby.selfpush.mirror.TEXT"
        const val EXTRA_SOURCE = "mby.selfpush.mirror.SOURCE"
        const val EXTRA_SOURCE_NAME = "mby.selfpush.mirror.SOURCE_NAME"
        const val EXTRA_ITEM = "mby.selfpush.mirror.ITEM"
        const val EXTRA_INDEX = "mby.selfpush.mirror.INDEX"
        const val EXTRA_TITLE = "mby.selfpush.mirror.TITLE"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
