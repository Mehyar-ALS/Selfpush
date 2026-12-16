package mby.selfpush

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.UserManager
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mby.selfpush.core.data.DeviceSettingsReporter
import mby.selfpush.core.data.LiveUpdates
import mby.selfpush.core.data.LockedBoot
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.data.SmsRepository
import mby.selfpush.core.model.SessionState
import mby.selfpush.core.push.PushRegistrar
import mby.selfpush.inbox.SystemIncomingNotifier
import mby.selfpush.mirroring.MirroredNotifications
import mby.selfpush.pairing.JoinedDeviceNotifications
import mby.selfpush.push.BuiltInConnection
import mby.selfpush.push.ConnectionService
import mby.selfpush.share.DirectShareTargets
import mby.selfpush.sms.SmsNotifications
import mby.selfpush.sms.SmsStoreWatcher
import mby.selfpush.widget.RecentPushesWidget

@HiltAndroidApp
class SelfpushApplication : Application(), Configuration.Provider {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var sessions: SessionRepository

    @Inject
    lateinit var pushRegistrar: PushRegistrar

    @Inject
    lateinit var liveUpdates: LiveUpdates

    @Inject
    lateinit var connection: BuiltInConnection

    @Inject
    lateinit var notifier: SystemIncomingNotifier

    @Inject
    lateinit var shareTargets: DirectShareTargets

    @Inject
    lateinit var joinedDevices: JoinedDeviceNotifications

    @Inject
    lateinit var mirrored: MirroredNotifications

    @Inject
    lateinit var sharedTexts: SmsNotifications

    @Inject
    lateinit var sms: SmsRepository

    @Inject
    lateinit var settingsReporter: DeviceSettingsReporter

    @Inject
    lateinit var lockedBoot: LockedBoot

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        notifier.createChannel()
        joinedDevices.createChannel()
        // Before the first unlock after a reboot only the connection runs (LockedBoot); the rest waits.
        if (getSystemService(UserManager::class.java).isUserUnlocked) {
            startUnlocked()
        } else {
            registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        unregisterReceiver(this)
                        startUnlocked()
                    }
                },
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
            )
        }
    }

    private fun startUnlocked() {
        // Keeps the credential copy the connection uses before the first unlock in step.
        MainScope().launch { lockedBoot.follow(connection.needed) }
        // Keeps watching the SMS store across restarts while this phone shares its texts.
        MainScope().launch {
            sms.shareEnabled.distinctUntilChanged().collect { on ->
                if (on) {
                    // Sharing from before the store was watched: start after the newest text.
                    if (sms.storePosition() == 0L) sms.storeRead(SmsStoreWatcher.newestId(this@SelfpushApplication))
                    SmsStoreWatcher.watch(this@SelfpushApplication, ExistingWorkPolicy.KEEP)
                    // Devices paired since sharing was turned on learn that this phone shares.
                    sms.announce()
                } else {
                    SmsStoreWatcher.stop(this@SelfpushApplication)
                }
            }
        }
        MainScope().launch {
            sessions.state.filterNot { it is SessionState.Loading }
                .collect { shareTargets.refresh() }
        }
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
        // Mirrored notifications belong to the session; signing out removes them.
        MainScope().launch {
            sessions.state
                .filter { it is SessionState.SignedOut }
                .collect {
                    mirrored.hideAll()
                    sharedTexts.hideAll()
                }
        }
        // The website's Devices tab shows this phone's mirroring and SMS choices; a failed report goes again at the next sync.
        MainScope().launch {
            settingsReporter.reportChanges()
        }
        // Placed home-screen widgets show new pushes as they arrive.
        MainScope().launch { RecentPushesWidget.follow(this@SelfpushApplication) }
        MainScope().launch { RecentPushesWidget.publishPreview(this@SelfpushApplication) }
        // Without a distributor, Selfpush's own connection delivers pushes in the background.
        MainScope().launch {
            connection.needed.collect { needed ->
                when (needed) {
                    true -> ConnectionService.start(this@SelfpushApplication)
                    false -> ConnectionService.stop(this@SelfpushApplication)
                    null -> Unit
                }
            }
        }
        // While any screen is visible, the live stream brings changes in at once. The
        // connection already holds it open, and may start now if the background refused it.
        val process = ProcessLifecycleOwner.get()
        process.lifecycleScope.launch {
            process.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(sessions.state.map { it is SessionState.SignedIn }, connection.needed) { signedIn, needed -> signedIn to needed }
                    .distinctUntilChanged()
                    .collectLatest { (signedIn, needed) ->
                        when {
                            needed == true -> ConnectionService.start(this@SelfpushApplication)
                            signedIn -> liveUpdates.run()
                        }
                    }
            }
        }
    }
}
