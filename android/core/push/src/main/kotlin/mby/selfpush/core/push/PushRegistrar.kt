package mby.selfpush.core.push

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.ResolvedDistributor

/** Which UnifiedPush distributor the app can use, following android-plan.md section 6. */
sealed interface DistributorState {
    /** The user already chose a distributor, or exactly one is installed. */
    data class Ready(val packageName: String, val label: String) : DistributorState

    /** Several distributors are installed and none is the default: explain, then show the picker. */
    data object NeedsChoice : DistributorState

    /** No distributor app such as ntfy is installed. */
    data object NoneInstalled : DistributorState
}

@Singleton
class PushRegistrar @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    fun distributorState(): DistributorState {
        UnifiedPush.getAckDistributor(context)?.let { return ready(it) }
        return when (val resolved = UnifiedPush.resolveDefaultDistributor(context)) {
            is ResolvedDistributor.Found -> ready(resolved.packageName)
            ResolvedDistributor.ToSelect -> DistributorState.NeedsChoice
            ResolvedDistributor.NoneAvailable -> DistributorState.NoneInstalled
        }
    }

    private fun ready(packageName: String): DistributorState.Ready {
        val label = try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        }
        return DistributorState.Ready(packageName, label)
    }

    /**
     * Registers again with the distributor the user already chose, as the connector
     * recommends on every start. Returns false when no distributor has been chosen yet.
     */
    fun refreshRegistration(): Boolean {
        if (UnifiedPush.getAckDistributor(context) == null) return false
        register()
        return true
    }

    /** Uses the current or default distributor; [onDone] runs on the main thread. */
    fun registerWithDefault(activity: Activity, onDone: (Boolean) -> Unit) {
        UnifiedPush.tryUseCurrentOrDefaultDistributor(activity) { ok -> finish(activity, ok, onDone) }
    }

    /** Shows the system picker; call it only after explaining why. [onDone] runs on the main thread. */
    fun pickDistributor(activity: Activity, onDone: (Boolean) -> Unit) {
        UnifiedPush.tryPickDistributor(activity) { ok -> finish(activity, ok, onDone) }
    }

    fun unregister() {
        if (UnifiedPush.getAckDistributor(context) != null) UnifiedPush.unregister(context)
    }

    private fun finish(activity: Activity, ok: Boolean, onDone: (Boolean) -> Unit) {
        activity.runOnUiThread {
            if (ok) register()
            onDone(ok)
        }
    }

    private fun register() {
        UnifiedPush.register(context, messageForDistributor = "Selfpush")
    }
}
