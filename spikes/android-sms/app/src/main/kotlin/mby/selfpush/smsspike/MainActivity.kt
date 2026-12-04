package mby.selfpush.smsspike

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.telephony.SmsManager
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** One screen: permissions, the history counts, a send test and the event log. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var log: TextView
    private lateinit var number: EditText
    private lateinit var sim: EditText
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            EventLog.add("SMS store changed: ${uri?.lastPathSegment ?: "?"}")
        }
    }
    private var observing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        status = TextView(this)
        column.addView(status)
        column.addView(button("Ask for SMS, contacts and phone permissions") { requestPermissions(SmsFacts.permissions.toTypedArray(), 1) })
        column.addView(button("Count the SMS history") { EventLog.add(SmsFacts.history(this)) })
        column.addView(button("Count contact names") { EventLog.add(SmsFacts.contacts(this)) })
        column.addView(button("List SIMs") { EventLog.add(SmsFacts.sims(this)) })
        number = EditText(this).apply {
            hint = "Number to text (one of your own)"
            inputType = InputType.TYPE_CLASS_PHONE
        }
        column.addView(number)
        sim = EditText(this).apply {
            hint = "SIM id to send from (empty: the default)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        column.addView(sim)
        column.addView(button("Send a test SMS") { confirmSend(report = true) })
        column.addView(button("Send without a delivery report") { confirmSend(report = false) })
        log = TextView(this).apply { setTextIsSelectable(true) }
        column.addView(log)
        setContentView(ScrollView(this).apply { addView(column, MATCH_PARENT, WRAP_CONTENT) })
    }

    override fun onResume() {
        super.onResume()
        EventLog.onChange = ::render
        startObserving()
        render()
    }

    override fun onPause() {
        EventLog.onChange = null
        super.onPause()
    }

    override fun onDestroy() {
        if (observing) contentResolver.unregisterContentObserver(observer)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        EventLog.add("permission result: " + permissions.indices.joinToString(", ") {
            permissions[it].removePrefix("android.permission.") + "=" + if (grantResults[it] == 0) "granted" else "denied"
        })
        startObserving()
        render()
    }

    /** Watches the SMS store, to see whether other apps' changes can be followed live. */
    private fun startObserving() {
        if (observing || !SmsFacts.granted(this, android.Manifest.permission.READ_SMS)) return
        contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
        observing = true
    }

    private fun confirmSend(report: Boolean) {
        val to = number.text.toString().trim()
        if (to.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Send a real SMS")
            .setMessage("This sends \"Selfpush SMS spike test\" to the number you typed. Use one of your own; your carrier may charge for it.")
            .setPositiveButton("Send") { _, _ -> send(to, report) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun send(to: String, report: Boolean) {
        if (!SmsFacts.granted(this, android.Manifest.permission.SEND_SMS)) {
            EventLog.add("send: no SEND_SMS")
            return
        }
        val chosen = sim.text.toString().toIntOrNull()
        val manager = getSystemService(SmsManager::class.java).let { if (chosen != null) it.createForSubscriptionId(chosen) else it }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
        fun result(stage: String, code: Int) = PendingIntent.getBroadcast(
            this, code,
            Intent(this, SendResultReceiver::class.java).putExtra(SendResultReceiver.EXTRA_STAGE, stage),
            flags,
        )
        try {
            manager.sendTextMessage(
                to, null, "Selfpush SMS spike test",
                result(SendResultReceiver.STAGE_SENT, 1), if (report) result(SendResultReceiver.STAGE_DELIVERED, 2) else null,
            )
            EventLog.add("send: handed to Android, to #${SmsFacts.tag(to)}, SIM id ${chosen ?: "default"}, delivery report ${if (report) "asked" else "not asked"}")
        } catch (e: RuntimeException) {
            EventLog.add("send failed: ${e.javaClass.simpleName}")
        }
    }

    private fun render() {
        status.text = "Default SMS app: ${SmsFacts.defaultSmsApp(this)}\n${SmsFacts.permissionSummary(this)}\n"
        log.text = EventLog.snapshot().joinToString("\n")
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    }
}
