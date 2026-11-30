package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mby.selfpush.core.database.RoomInboxStore
import mby.selfpush.core.database.SelfpushDatabase

/**
 * Keeps the state as serialized bytes so every write goes through [LocalStateSerializer].
 * The file-backed DataStore can't be used here: its Android build renames with
 * File.renameTo, which fails on Windows hosts once the target file exists.
 */
internal class InMemoryStore : DataStore<LocalState> {
    private val mutex = Mutex()
    private val bytes = MutableStateFlow(encode(LocalStateSerializer.defaultValue))

    override val data: Flow<LocalState> = bytes.map(::decode)

    fun raw() = bytes.value.decodeToString()

    override suspend fun updateData(transform: suspend (t: LocalState) -> LocalState): LocalState =
        mutex.withLock {
            val updated = transform(decode(bytes.value))
            bytes.value = encode(updated)
            updated
        }

    private fun decode(value: ByteArray) =
        runBlocking { LocalStateSerializer.readFrom(ByteArrayInputStream(value)) }

    private fun encode(value: LocalState) = ByteArrayOutputStream()
        .also { runBlocking { LocalStateSerializer.writeTo(value, it) } }
        .toByteArray()
}

internal class FakeCipher : TokenCipher {
    var broken = false
    var forgotten = false

    override fun seal(token: String) = "sealed:" + token.reversed()

    override fun open(sealed: String) =
        if (broken) null else sealed.removePrefix("sealed:").reversed()

    override fun forget() {
        forgotten = true
    }
}

/** A real Room inbox in memory; needs Robolectric for the framework SQLite. */
internal fun inMemoryInbox(): Pair<SelfpushDatabase, RoomInboxStore> {
    val database = SelfpushDatabase.build(ApplicationProvider.getApplicationContext(), null)
    return database to RoomInboxStore(database.inboxDao())
}
