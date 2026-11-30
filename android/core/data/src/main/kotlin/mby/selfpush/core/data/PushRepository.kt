package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import mby.selfpush.core.model.PushProblem
import mby.selfpush.core.model.PushStatus
import mby.selfpush.core.network.ApiResult
import mby.selfpush.core.network.SelfpushApi

enum class SyncOutcome { DONE, RETRY, FAILED }

/**
 * Tracks the UnifiedPush endpoint and keeps the server's copy in step with it.
 * The distributor callbacks only record what happened; [syncEndpoint], run by
 * a worker, does the network call.
 */
@Singleton
class PushRepository @Inject internal constructor(
    private val store: DataStore<LocalState>,
    private val sessions: SessionRepository,
    private val api: SelfpushApi,
    private val scheduler: PushEndpointScheduler,
) {
    val status: Flow<PushStatus> = store.data.map { it.push.toStatus() }.distinctUntilChanged()

    suspend fun isSignedIn(): Boolean = store.data.first().session != null

    suspend fun onNewEndpoint(url: String) {
        store.updateData { it.copy(push = it.push.copy(endpoint = url, distributorFailure = null)) }
        scheduler.schedule()
    }

    suspend fun onEndpointRemoved() {
        store.updateData { it.copy(push = it.push.copy(endpoint = null)) }
        scheduler.schedule()
    }

    suspend fun onRegistrationFailed(reason: String) {
        store.updateData { it.copy(push = it.push.copy(distributorFailure = reason)) }
    }

    suspend fun onHint(atMillis: Long) {
        store.updateData { it.copy(push = it.push.copy(lastHintAtMillis = atMillis)) }
    }

    /** Sends the current endpoint to the server, or removes the server's copy when there is none. */
    suspend fun syncEndpoint(): SyncOutcome {
        val target = store.data.first().push.endpoint
        val result = sessions.authenticated { credential ->
            if (target != null) api.putPushEndpoint(credential, target) else api.deletePushEndpoint(credential)
        } ?: return SyncOutcome.DONE

        return when (result) {
            is ApiResult.Success -> {
                store.updateData { current ->
                    if (current.push.endpoint != target) current
                    else current.copy(push = current.push.copy(serverEndpoint = target, endpointRejected = null))
                }
                SyncOutcome.DONE
            }
            is ApiResult.HttpError -> when {
                result.credentialRejected -> SyncOutcome.DONE
                result.code == "INVALID_PUSH_ENDPOINT" -> {
                    val message = result.message ?: "The server refused the push endpoint"
                    store.updateData { it.copy(push = it.push.copy(endpointRejected = message)) }
                    SyncOutcome.FAILED
                }
                result.retryable || result.accountDisabled -> SyncOutcome.RETRY
                else -> SyncOutcome.FAILED
            }
            is ApiResult.NetworkError -> SyncOutcome.RETRY
            is ApiResult.InvalidResponse -> SyncOutcome.FAILED
        }
    }
}

private fun StoredPush.toStatus() = PushStatus(
    endpoint = endpoint,
    registeredWithServer = endpoint != null && serverEndpoint == endpoint,
    lastHintAtMillis = lastHintAtMillis,
    problem = when {
        endpointRejected != null -> PushProblem.EndpointRejected(endpointRejected)
        distributorFailure != null -> PushProblem.DistributorFailed(distributorFailure)
        else -> null
    },
)
