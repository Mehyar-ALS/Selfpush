package io.selfpush.deliveryspike

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.unifiedpush.android.connector.UnifiedPush

class MainActivity : Activity() {
    private lateinit var relayUrl: EditText
    private lateinit var relayToken: EditText
    private lateinit var endpointView: TextView
    private lateinit var statusView: TextView
    private lateinit var itemView: TextView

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
        content.addView(text("Use a trusted LAN and synthetic data only. This spike permits cleartext HTTP for a private test relay."))

        relayUrl = input("Private relay URL (for example http://192.168.1.10:8787)")
        relayUrl.setText(SpikeStore.relayUrl(this))
        content.addView(relayUrl)

        relayToken = input("Temporary relay token")
        relayToken.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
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
        refreshState()
    }

    override fun onResume() {
        super.onResume()
        if (::statusView.isInitialized) refreshState()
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
        if (!saveRelay()) return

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
    }
}
