package mby.selfpush.notificationspike

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var content: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        setContentView(ScrollView(this).apply { addView(content) })
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onResume() {
        super.onResume()
        EventLog.onChange = ::render
        render()
    }

    override fun onPause() {
        EventLog.onChange = null
        super.onPause()
    }

    private val component get() = ComponentName(this, SpikeListener::class.java)

    private fun render() {
        content.removeAllViews()
        val granted = getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component)
        val lowRam = getSystemService(ActivityManager::class.java).isLowRamDevice
        val listener = SpikeListener.instance
        text(
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MODEL}\n" +
                "Low-RAM device: $lowRam\n" +
                "Listener access: ${if (granted) "granted" else "not granted"}; " +
                "listener ${if (listener != null) "connected" else "not connected"}",
        )
        button("Open notification access settings") {
            val intent = if (Build.VERSION.SDK_INT >= 30) {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
            } else {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            }
            startActivity(intent)
        }
        button("Ask Android to reconnect the listener") {
            android.service.notification.NotificationListenerService.requestRebind(component)
            EventLog.add("requested rebind")
        }

        heading("Controlled notifications")
        button("Post or update test chat") { TestNotifications.postChat(this) }
        button("Remove test chat (app cancels)") { TestNotifications.removeChat(this) }
        button("Post one-time-code notification") { TestNotifications.postCode(this) }
        button("Reply through a cancelled action") { replyThroughCancelledAction() }
        button("Clear log") { recreate() }

        heading("Active notifications")
        if (listener == null) {
            text("The listener isn't connected, so active notifications can't be read.")
        } else {
            val active = listener.active()
            if (active.isEmpty()) text("None.")
            active.forEach { row(listener, it) }
        }

        heading("Events (newest first)")
        text(EventLog.snapshot().joinToString("\n").ifEmpty { "None yet." })
    }

    private fun row(listener: SpikeListener, sbn: StatusBarNotification) {
        text(listener.describe(sbn))
        val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        line.addView(Button(this).apply {
            text = "Dismiss"
            setOnClickListener { EventLog.add("dismiss key#${Facts.keyTag(sbn.key)}: ${listener.dismiss(sbn.key)}") }
        })
        if (SpikeListener.replyAction(sbn.notification) != null) {
            line.addView(Button(this).apply {
                text = "Reply"
                setOnClickListener { askReply(listener, sbn) }
            })
        }
        content.addView(line)
    }

    private fun askReply(listener: SpikeListener, sbn: StatusBarNotification) {
        val synthetic = Facts.isSynthetic(sbn.packageName, packageName)
        val field = EditText(this).apply { setText("Selfpush spike reply") }
        AlertDialog.Builder(this)
            .setTitle(if (synthetic) "Reply to the test notification" else "Send a real reply")
            .setMessage(
                if (synthetic) null
                else "This sends the text to the real conversation in ${sbn.packageName}. Use a chat with yourself.",
            )
            .setView(field)
            .setPositiveButton("Send") { _, _ ->
                val result = listener.reply(sbn.key, field.text.toString())
                EventLog.add("reply key#${Facts.keyTag(sbn.key)}: $result")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Captures the test chat's reply action, cancels it as the app would, then uses it. */
    private fun replyThroughCancelledAction() {
        val listener = SpikeListener.instance ?: return EventLog.add("cancelled action: listener not connected")
        val chat = listener.active().firstOrNull { it.packageName == packageName && it.id == TestNotifications.CHAT_ID }
            ?: return EventLog.add("cancelled action: post the test chat first")
        val action = SpikeListener.replyAction(chat.notification)
            ?: return EventLog.add("cancelled action: the test chat has no reply action")
        TestNotifications.cancelReplyIntent(this)
        EventLog.add("cancelled action: ${SpikeListener.send(action, "late reply")}")
    }

    private fun heading(value: String) = text(value).apply {
        textSize = 18f
        setPadding(0, 32, 0, 8)
    }

    private fun text(value: String) = TextView(this).apply {
        text = value
        setTextIsSelectable(true)
        content.addView(this)
    }

    private fun button(label: String, onClick: () -> Unit) = content.addView(
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        },
    )
}
