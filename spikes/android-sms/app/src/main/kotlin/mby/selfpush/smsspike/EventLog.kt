package mby.selfpush.smsspike

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** The last events, in memory and in logcat under the tag SmsSpike. */
object EventLog {
    private const val TAG = "SmsSpike"
    private const val LIMIT = 200
    private val format = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val lines = ArrayDeque<String>()
    private val main = Handler(Looper.getMainLooper())

    /** Called on the main thread after every new line. */
    @Volatile
    var onChange: (() -> Unit)? = null

    fun add(line: String) {
        Log.i(TAG, line)
        synchronized(lines) {
            lines.addFirst(LocalTime.now().format(format) + " " + line)
            while (lines.size > LIMIT) lines.removeLast()
        }
        main.post { onChange?.invoke() }
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }
}
