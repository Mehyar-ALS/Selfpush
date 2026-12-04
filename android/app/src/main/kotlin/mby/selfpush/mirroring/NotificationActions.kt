package mby.selfpush.mirroring

import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import mby.selfpush.core.data.ActionExecutor
import mby.selfpush.core.data.ActionOutcome
import mby.selfpush.core.data.mirrorId

/**
 * Runs commands from other phones on this phone's notifications, through the
 * notification listener. It only uses a button that is still there with the
 * same title, and never one that opens a screen.
 */
@Singleton
class NotificationActions @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : ActionExecutor {
    override suspend fun dismiss(itemId: String): ActionOutcome {
        val listener = MirrorListenerService.connected ?: return ActionOutcome.FAILED
        val sbn = find(listener, itemId) ?: return ActionOutcome.GONE
        if (!sbn.isClearable) return ActionOutcome.UNSUPPORTED
        listener.cancelNotification(sbn.key)
        return ActionOutcome.DONE
    }

    override suspend fun invoke(itemId: String, index: Int, title: String, text: String?): ActionOutcome {
        val listener = MirrorListenerService.connected ?: return ActionOutcome.FAILED
        val sbn = find(listener, itemId) ?: return ActionOutcome.GONE
        val action = sbn.notification.actions?.getOrNull(index) ?: return ActionOutcome.GONE
        val intent = action.actionIntent ?: return ActionOutcome.GONE
        // The app changed its buttons since the copy was made.
        if (action.title?.toString()?.take(title.length) != title) return ActionOutcome.GONE
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || intent.isActivity) return ActionOutcome.UNSUPPORTED
        val fill = Intent()
        val inputs = action.remoteInputs.orEmpty().filter { it.allowFreeFormInput }
        if (inputs.isNotEmpty()) {
            if (text.isNullOrBlank()) return ActionOutcome.FAILED
            val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
            RemoteInput.addResultsToIntent(inputs.toTypedArray(), fill, results)
            RemoteInput.setResultsSource(fill, RemoteInput.SOURCE_FREE_FORM_INPUT)
        }
        return try {
            intent.send(context, 0, fill)
            ActionOutcome.DONE
        } catch (_: PendingIntent.CanceledException) {
            ActionOutcome.GONE
        }
    }

    private fun find(listener: MirrorListenerService, itemId: String): StatusBarNotification? = try {
        listener.activeNotifications.orEmpty().firstOrNull { mirrorId(it.key) == itemId }
    } catch (_: SecurityException) {
        // Notification access was withdrawn.
        null
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal interface NotificationActionsModule {
    @Binds
    fun actionExecutor(impl: NotificationActions): ActionExecutor
}
