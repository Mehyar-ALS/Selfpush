package mby.selfpush.onboarding

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mby.selfpush.BuildConfig
import mby.selfpush.core.data.EnrollFailure
import mby.selfpush.core.data.EnrollResult
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.model.EnrollmentLink
import mby.selfpush.core.model.groupedEnrollmentKey
import mby.selfpush.core.model.normalizedEnrollmentKey
import mby.selfpush.core.model.normalizedServerUrl

/** Matches the server's limit, counted in code points after trimming. */
internal const val MAX_DEVICE_NAME = 64

data class OnboardingUiState(
    val server: String = "",
    val key: String = "",
    val deviceName: String = defaultDeviceName(),
    val busy: Boolean = false,
    val failure: EnrollFailure? = null,
    val linkRejected: Boolean = false,
) {
    /** `scheme://host[:port]`, or null while the address is not usable. */
    val serverUrl: String? = normalizedServerUrl(server, allowPrivateHttp = BuildConfig.DEBUG)
    val normalizedKey: String? = normalizedEnrollmentKey(key)
    val trimmedName: String = deviceName.trim()
    val nameValid: Boolean = trimmedName.codePointCount(0, trimmedName.length) in 1..MAX_DEVICE_NAME
    val canSubmit: Boolean = !busy && serverUrl != null && normalizedKey != null && nameValid
}

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val sessions: SessionRepository,
) : ViewModel() {
    private val _ui = MutableStateFlow(OnboardingUiState())
    val ui: StateFlow<OnboardingUiState> = _ui.asStateFlow()

    /** Fills in the form from a website link. A null link was malformed. */
    fun prefill(link: EnrollmentLink?) {
        if (link == null) {
            _ui.update { it.copy(linkRejected = true) }
            return
        }
        viewModelScope.launch {
            val spent = normalizedEnrollmentKey(link.key)?.let { sessions.wasKeyUsed(it) } == true
            _ui.update {
                it.copy(
                    server = link.server,
                    key = if (spent) "" else groupedEnrollmentKey(link.key),
                    failure = null,
                    linkRejected = false,
                )
            }
        }
    }

    fun onServerChange(value: String) = _ui.update { it.copy(server = value, failure = null) }

    fun onKeyChange(value: String) = _ui.update { it.copy(key = value, failure = null, linkRejected = false) }

    fun onNameChange(value: String) = _ui.update { it.copy(deviceName = value, failure = null) }

    fun dismissSignOutReason() {
        viewModelScope.launch { sessions.dismissSignOutReason() }
    }

    fun enroll() {
        val current = _ui.value
        if (!current.canSubmit) return
        val server = current.serverUrl ?: return
        val key = current.normalizedKey ?: return
        _ui.update { it.copy(busy = true, failure = null, linkRejected = false) }
        viewModelScope.launch {
            when (val result = sessions.enroll(server, key, current.trimmedName)) {
                // The app switches to the home screen; clear the used key for a later sign-in.
                EnrollResult.Success -> _ui.value = OnboardingUiState(server = server, deviceName = current.deviceName)
                is EnrollResult.Failed -> _ui.update { it.copy(busy = false, failure = result.reason) }
            }
        }
    }
}

private fun defaultDeviceName(): String =
    Build.MODEL.orEmpty().trim().ifEmpty { "Android device" }.take(MAX_DEVICE_NAME)
