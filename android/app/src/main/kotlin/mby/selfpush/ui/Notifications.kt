package mby.selfpush.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect

/** Whether Selfpush may show notifications, and how to ask. */
@Stable
class NotificationAccess internal constructor(enabled: Boolean) {
    var enabled by mutableStateOf(enabled)
        internal set
    internal var onRequest: () -> Unit = {}
    internal var onPrompt: () -> Unit = {}

    /** Shows the system prompt, or the app's notification settings once Android stops showing it. */
    fun request() = onRequest()

    /** Shows the system prompt if notifications are off; does nothing where Android has no prompt. */
    fun prompt() = onPrompt()
}

@Composable
fun rememberNotificationAccess(): NotificationAccess {
    val context = LocalContext.current
    val manager = remember(context) { NotificationManagerCompat.from(context) }
    val access = remember(manager) { NotificationAccess(manager.areNotificationsEnabled()) }
    var denied by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        access.enabled = granted
        denied = !granted
    }
    access.onRequest = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !denied) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            // After a denial Android stops showing the prompt, so send the user to settings.
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
        }
    }
    access.onPrompt = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !manager.areNotificationsEnabled()) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    LifecycleResumeEffect(access) {
        access.enabled = manager.areNotificationsEnabled()
        onPauseOrDispose { }
    }
    return access
}
