package mby.selfpush

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.push.PushRegistrar

@HiltAndroidApp
class SelfpushApplication : Application(), Configuration.Provider {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var sessions: SessionRepository

    @Inject
    lateinit var pushRegistrar: PushRegistrar

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        // Register with the chosen distributor on every start while signed in
        // (the connector recommends it), and drop the registration once signed out.
        MainScope().launch {
            sessions.state
                .filterNot { it is SessionState.Loading }
                .map { it is SessionState.SignedIn }
                .distinctUntilChanged()
                .collect { signedIn ->
                    if (signedIn) pushRegistrar.refreshRegistration() else pushRegistrar.unregister()
                }
        }
    }
}
