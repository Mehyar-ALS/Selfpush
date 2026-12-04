package mby.selfpush.mirroring

import android.Manifest
import android.content.pm.PackageManager

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import mby.selfpush.core.data.MirrorRepository
import androidx.work.ExistingWorkPolicy
import mby.selfpush.core.data.SmsRepository
import mby.selfpush.sms.SmsStoreWatcher
import mby.selfpush.core.data.MirrorSettings

/** Why mirroring from this phone isn't working, or null when it is. */
enum class MirrorProblem { UNSUPPORTED, NOT_PAIRED, NO_ACCESS, NO_APPS }

enum class TestResult { POSTED, MIRRORING_OFF, NOTIFICATIONS_OFF }

data class MirroringUiState(
    val loaded: Boolean = false,
    val settings: MirrorSettings = MirrorSettings(),
    val pairedCount: Int = 0,
    val accessGranted: Boolean = false,
    val problem: MirrorProblem? = null,
    /** Android lets Selfpush read, receive and send SMS. */
    val smsGranted: Boolean = false,
)

@HiltViewModel
class MirroringViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val mirror: MirrorRepository,
    private val sms: SmsRepository,
    private val notifications: MirroredNotifications,
) : ViewModel() {
    private val access = MutableStateFlow(accessGranted())
    private val smsAccess = MutableStateFlow(smsGranted())

    /** Only a phone with SMS can share it. */
    val smsCapable = context.packageManager.hasSystemFeature(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) PackageManager.FEATURE_TELEPHONY_MESSAGING else PackageManager.FEATURE_TELEPHONY,
    )

    // Android 10 doesn't run notification listeners on low-RAM phones.
    val unsupported = Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q &&
        context.getSystemService(ActivityManager::class.java).isLowRamDevice

    val ui: StateFlow<MirroringUiState> = combine(mirror.settings, mirror.pairedCount, access, smsAccess) { settings, paired, granted, smsGranted ->
        val problem = when {
            unsupported -> MirrorProblem.UNSUPPORTED
            paired == 0 -> MirrorProblem.NOT_PAIRED
            settings.sendEnabled && !granted -> MirrorProblem.NO_ACCESS
            settings.sendEnabled && settings.allowedPackages.isEmpty() -> MirrorProblem.NO_APPS
            else -> null
        }
        MirroringUiState(true, settings, paired, granted, problem, smsGranted)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MirroringUiState())

    /** Notification access is granted in Android's settings, so check again on every return. */
    fun refreshAccess() {
        access.value = accessGranted()
        smsAccess.value = smsGranted()
    }

    /** Sharing turns on only once Android allows the SMS permissions. */
    fun setShareSms(on: Boolean) = viewModelScope.launch {
        smsAccess.value = smsGranted()
        val share = on && smsAccess.value
        sms.setShareEnabled(share, if (share) SmsStoreWatcher.newestId(context) else 0)
        if (share) SmsStoreWatcher.watch(context, ExistingWorkPolicy.REPLACE) else SmsStoreWatcher.stop(context)
    }

    private fun smsGranted() = SMS_PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun setSend(on: Boolean) = viewModelScope.launch { mirror.setSendEnabled(on) }

    fun setSkipSilent(on: Boolean) = viewModelScope.launch { mirror.setSkipSilent(on) }

    fun setAllowActions(on: Boolean) = viewModelScope.launch { mirror.setAllowActions(on) }

    fun setShow(on: Boolean) = viewModelScope.launch { mirror.setShowFromOthers(on) }

    suspend fun sendTest(): TestResult {
        if (!mirror.settings.first().sendEnabled || !access.value) return TestResult.MIRRORING_OFF
        return if (notifications.postTest()) TestResult.POSTED else TestResult.NOTIFICATIONS_OFF
    }

    val listener: ComponentName get() = ComponentName(context, MirrorListenerService::class.java)

    private fun accessGranted() =
        context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(listener)
}

/** Reading, receiving and sending texts; names and SIMs are asked for alongside and are optional. */
val SMS_PERMISSIONS = listOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS)
val SMS_OPTIONAL_PERMISSIONS = listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_PHONE_STATE)
