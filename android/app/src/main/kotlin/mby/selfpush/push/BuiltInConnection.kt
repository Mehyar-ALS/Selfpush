package mby.selfpush.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import mby.selfpush.core.data.LockedBoot
import mby.selfpush.core.data.PushRepository
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.model.SessionState

/**
 * Decides when Selfpush's own connection runs: while signed in and no
 * UnifiedPush distributor delivers to this phone (none is installed, none is
 * chosen yet, or it failed). Once a distributor's push address reaches the
 * server, the connection stops.
 */
class BuiltInConnection @Inject constructor(
    sessions: SessionRepository,
    push: PushRepository,
) {
    /** Null while the session loads. */
    val needed: Flow<Boolean?> = combine(sessions.state, push.status) { session, status ->
        when (session) {
            SessionState.Loading -> null
            is SessionState.SignedIn -> !status.registeredWithServer
            else -> false
        }
    }.distinctUntilChanged()

    suspend fun neededNow(): Boolean = needed.filterNot { it == null }.first() == true
}

/**
 * Starts the connection after a reboot or an app update, which Android allows
 * from the background. Before the first unlock only [LockedBoot] knows whether
 * the connection delivers to this phone.
 */
@AndroidEntryPoint
class ConnectionStartReceiver : BroadcastReceiver() {
    // Lazy: before the first unlock the app's normal storage can't be opened.
    @Inject
    lateinit var connection: dagger.Lazy<BuiltInConnection>

    @Inject
    lateinit var lockedBoot: LockedBoot

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_LOCKED_BOOT_COMPLETED && action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val start = if (app.getSystemService(UserManager::class.java).isUserUnlocked) {
                    connection.get().neededNow()
                } else {
                    lockedBoot.kept()
                }
                if (start) ConnectionService.start(app)
            } finally {
                pending.finish()
            }
        }
    }
}
