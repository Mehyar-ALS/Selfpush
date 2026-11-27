package io.selfpush.deliveryspike

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONException
import org.json.JSONObject
import org.unifiedpush.android.connector.UnifiedPush
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var enrollmentView: TextView
    private lateinit var enrollmentMessage: TextView
    private lateinit var serverUrl: EditText
    private lateinit var enrollmentKey: EditText
    private lateinit var deviceName: EditText
    private lateinit var enrollButton: Button
    private lateinit var checkButton: Button
    private lateinit var forgetButton: Button
    private lateinit var relayUrl: EditText
    private lateinit var relayToken: EditText
    private lateinit var endpointView: TextView
    private lateinit var statusView: TextView
    private lateinit var itemView: TextView
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        createNotificationChannel()
        requestNotificationPermission()

        val padding = (20 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        val scroll = ScrollView(this).apply { addView(content) }

        content.addView(text("Test-only UnifiedPush delivery and fetch"))
        content.addView(text("Use synthetic data only. The debug build permits cleartext HTTP for a private test relay."))

        content.addView(heading("Device enrollment"))
        enrollmentView = text("")
        content.addView(enrollmentView)
        serverUrl = input("Selfpush server (for example https://selfpush.example.com)")
        serverUrl.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        content.addView(serverUrl)
        enrollmentKey = input("Enrollment key from the website")
        enrollmentKey.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        content.addView(enrollmentKey)
        deviceName = input("Device name")
        deviceName.setText(defaultDeviceName())
        content.addView(deviceName)
        enrollButton = button("Enroll this device") { enroll() }
        content.addView(enrollButton)
        checkButton = button("Check connection") { checkConnection() }
        content.addView(checkButton)
        forgetButton = button("Forget enrollment") { forgetEnrollment() }
        content.addView(forgetButton)
        enrollmentMessage = text("")
        content.addView(enrollmentMessage)

        content.addView(heading("Push delivery"))
        content.addView(text("When enrolled, registering sends the push endpoint to the server, and notes sent from the website arrive as notifications. Otherwise fetches use the test relay below."))
        relayUrl = input("Relay URL (for example http://192.168.1.10:8787)")
        relayUrl.setText(SpikeStore.relayUrl(this))
        content.addView(relayUrl)

        relayToken = input("Temporary relay token")
        relayToken.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        relayToken.setText(SpikeStore.relayToken(this))
        content.addView(relayToken)

        content.addView(button("Save relay settings") { saveRelay() })
        content.addView(button("Select distributor and register") { register() })

        endpointView = text("")
        content.addView(endpointView)
        content.addView(button("Copy push endpoint") { copyEndpoint() })

        statusView = text("")
        content.addView(statusView)
        itemView = text("")
        content.addView(itemView)

        setContentView(scroll)
        serverUrl.setText(SpikeStore.enrollment(this)?.server ?: normalizedRelayUrl(SpikeStore.relayUrl(this)).orEmpty())
        if (savedInstanceState == null) handleEnrollmentLink(intent)
        refreshState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleEnrollmentLink(intent)
    }

    override fun onResume() {
        super.onResume()
        if (::statusView.isInitialized) refreshState()
    }

    // A link only fills in the form; enrolling needs a tap after checking the server,
    // because any app can register the selfpush scheme or craft a link.
    private fun handleEnrollmentLink(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val link = intent.dataString?.let(::parseEnrollmentLink)
        if (link == null) {
            enrollmentMessage.text = getString(R.string.enrollment_link_invalid)
            return
        }
        serverUrl.setText(link.server)
        enrollmentKey.setText(groupedEnrollmentKey(link.key))
        enrollmentMessage.text = getString(R.string.enrollment_link_received, link.server)
    }

    private fun enroll() {
        if (SpikeStore.enrollment(this) != null) {
            enrollmentMessage.text = getString(R.string.enrollment_already)
            return
        }
        val server = normalizedRelayUrl(serverUrl.text.toString())
        if (server == null) {
            serverUrl.error = "Use the website's HTTPS address"
            return
        }
        val key = normalizedEnrollmentKey(enrollmentKey.text.toString())
        if (key == null) {
            enrollmentKey.error = "Enter the 32-character key shown on the website"
            return
        }
        val name = deviceName.text.toString().trim().ifEmpty { defaultDeviceName() }.take(64)
        serverUrl.setText(server)
        runInBackground(getString(R.string.enrollment_working)) {
            try {
                val body = JSONObject().put("key", key).put("name", name)
                val response = SelfpushApi.call(server, "POST", "/api/v1/enrollments/exchange", json = body)
                val device = if (response.status == 201) parseExchange(response.body) else null
                when {
                    device != null -> {
                        SpikeStore.saveEnrollment(this, server, device)
                        SpikeStore.status(this, "Enrolled as ${device.name}")
                        if (SpikeStore.endpoint(this).isNotBlank()) RegisterEndpointWorker.enqueue(this)
                        getString(R.string.enrollment_done, device.name, device.username)
                    }
                    response.status == 201 -> getString(R.string.enrollment_unclear)
                    else -> response.error?.message ?: "Enrollment failed: HTTP ${response.status}"
                }
            } catch (_: IOException) {
                getString(R.string.enrollment_unclear)
            } catch (_: GeneralSecurityException) {
                getString(R.string.enrollment_not_stored)
            } catch (_: ProviderException) {
                getString(R.string.enrollment_not_stored)
            }
        }
    }

    private fun checkConnection() {
        val enrollment = SpikeStore.enrollment(this)
        if (enrollment == null) {
            enrollmentMessage.text = getString(R.string.enrollment_missing)
            return
        }
        runInBackground(getString(R.string.enrollment_checking)) {
            val token = SpikeStore.deviceToken(this) ?: return@runInBackground SpikeStore.statusText(this)
            try {
                val response = SelfpushApi.call(enrollment.server, "GET", "/api/v1/me", token)
                when {
                    response.status == 200 -> {
                        val username = JSONObject(response.body).getString("username")
                        getString(R.string.enrollment_connected, username)
                    }
                    response.status == 401 && response.error?.code == "DEVICE_REVOKED" -> {
                        SpikeStore.clearEnrollment(this)
                        SpikeStore.status(this, "Device credential revoked")
                        getString(R.string.enrollment_revoked)
                    }
                    else -> response.error?.message ?: "Check failed: HTTP ${response.status}"
                }
            } catch (_: IOException) {
                getString(R.string.enrollment_unreachable)
            } catch (_: JSONException) {
                "Check failed: the server sent an unexpected response"
            }
        }
    }

    private fun forgetEnrollment() {
        val enrollment = SpikeStore.enrollment(this)
        if (enrollment == null) {
            enrollmentMessage.text = getString(R.string.enrollment_missing)
            return
        }
        runInBackground(getString(R.string.enrollment_forgetting)) {
            val token = SpikeStore.deviceToken(this)
            val revoked = token != null && try {
                val status = SelfpushApi.call(enrollment.server, "DELETE", "/api/v1/devices/${enrollment.deviceId}", token).status
                status == 204 || status == 401 || status == 404
            } catch (_: IOException) {
                false
            }
            SpikeStore.clearEnrollment(this)
            SpikeStore.status(this, "Enrollment removed from this phone")
            getString(if (revoked) R.string.enrollment_forgotten else R.string.enrollment_forgotten_locally)
        }
    }

    /** Runs a blocking network task, then shows its message and refreshes the screen. */
    private fun runInBackground(working: String, task: () -> String) {
        if (busy) return
        setBusy(true)
        enrollmentMessage.text = working
        background.execute {
            val message = task()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                setBusy(false)
                enrollmentMessage.text = message
                if (SpikeStore.enrollment(this) != null) enrollmentKey.text.clear()
                refreshState()
            }
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        enrollButton.isEnabled = !value
        checkButton.isEnabled = !value
        forgetButton.isEnabled = !value
    }

    private fun saveRelay(): Boolean {
        val normalized = normalizedRelayUrl(relayUrl.text.toString())
        val token = relayToken.text.toString().trim()
        if (normalized == null) {
            relayUrl.error = "Use HTTPS or a private LAN HTTP address"
            return false
        }
        if (token.length < 32) {
            relayToken.error = "Use a temporary token of at least 32 characters"
            return false
        }

        SpikeStore.saveRelay(this, normalized, token)
        relayUrl.setText(normalized)
        Toast.makeText(this, "Relay settings saved", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun register() {
        if (SpikeStore.enrollment(this) == null && !saveRelay()) return

        SpikeStore.status(this, "Waiting for UnifiedPush distributor")
        refreshState()
        UnifiedPush.tryUseCurrentOrDefaultDistributor(this) { success ->
            runOnUiThread {
                if (success) {
                    UnifiedPush.register(
                        applicationContext,
                        messageForDistributor = "Selfpush delivery spike"
                    )
                    SpikeStore.status(this, "Registration requested")
                } else {
                    SpikeStore.status(this, "No UnifiedPush distributor selected")
                }
                refreshState()
            }
        }
    }

    private fun copyEndpoint() {
        val endpoint = SpikeStore.endpoint(this)
        if (endpoint.isBlank()) {
            Toast.makeText(this, "Register with a distributor first", Toast.LENGTH_SHORT).show()
            return
        }

        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("UnifiedPush endpoint", endpoint))
        Toast.makeText(this, "Endpoint copied; treat it as a secret", Toast.LENGTH_SHORT).show()
    }

    private fun refreshState() {
        val enrollment = SpikeStore.enrollment(this)
        enrollmentView.text = if (enrollment == null) {
            getString(R.string.enrollment_none)
        } else {
            getString(R.string.enrollment_state, enrollment.deviceName, enrollment.username, enrollment.server)
        }
        enrollmentKey.isEnabled = enrollment == null
        endpointView.text = SpikeStore.endpoint(this).ifBlank {
            getString(R.string.push_endpoint_missing)
        }.let { getString(R.string.push_endpoint_secret, it) }
        statusView.text = getString(R.string.last_event, SpikeStore.statusText(this))
        itemView.text = getString(R.string.last_fetched_item, SpikeStore.lastItemText(this))
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Delivery spike",
            NotificationManager.IMPORTANCE_DEFAULT
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun defaultDeviceName() = Build.MODEL.orEmpty().trim().ifEmpty { "Android device" }.take(64)

    private fun heading(value: String) = text(value).apply {
        textSize = 20f
        setPadding(0, 24, 0, 8)
    }

    private fun text(value: String) = TextView(this).apply {
        text = value
        textSize = 16f
        setPadding(0, 0, 0, 16)
    }

    private fun input(hintText: String) = EditText(this).apply {
        hint = hintText
        setSingleLine(true)
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun button(label: String, action: () -> Unit) =
        Button(this).apply {
            text = label
            setOnClickListener { action() }
        }

    companion object {
        const val CHANNEL_ID = "delivery-spike"
        private const val NOTIFICATION_PERMISSION = 1001
        private val background = Executors.newSingleThreadExecutor()
    }
}
