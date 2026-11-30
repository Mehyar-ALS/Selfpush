package mby.selfpush.push

import android.app.Activity
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import mby.selfpush.core.data.PushRepository
import mby.selfpush.core.push.DistributorState
import mby.selfpush.core.push.PushRegistrar

/** Connects to the UnifiedPush distributor without asking, whenever that needs no choice from the user. */
class PushSetup @Inject constructor(
    private val push: PushRepository,
    private val registrar: PushRegistrar,
) {
    /**
     * Returns the distributor state. When a distributor is ready but this
     * phone has no working push address (the user just installed or chose
     * one, or the last attempt failed), it registers again and calls
     * [onDone] once the distributor answers.
     */
    suspend fun connectIfNeeded(activity: Activity, onDone: () -> Unit = {}): DistributorState {
        val state = registrar.distributorState()
        if (state is DistributorState.Ready) {
            val status = push.status.first()
            if (status.endpoint == null || status.problem != null) registrar.registerWithDefault(activity) { onDone() }
        }
        return state
    }
}
