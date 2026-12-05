package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mby.selfpush.core.model.AccountDevice
import mby.selfpush.core.model.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareTargetColorsTest {
    private val session = Session("https://server.example", "phone", "Phone", "user")
    private val stored = StoredSession(session.server, session.deviceId, session.deviceName, session.username, "old")

    @Test
    fun colorsPersistIndependentlyForEachDevice() = runTest {
        val store = InMemoryStore()
        store.updateData { it.copy(session = stored) }
        val colors = ShareTargetColors(store)
        assertTrue(colors.set(session, "tablet", "blue"))
        assertTrue(colors.set(session, "laptop", "red"))
        assertTrue(colors.set(session, "tablet", "purple"))

        assertEquals(mapOf("tablet" to "purple", "laptop" to "red"), ShareTargetColors(store).colors.first())
    }

    @Test
    fun rejectsWritesAfterEnrollmentChanges() = runTest {
        val store = InMemoryStore()
        store.updateData { it.copy(session = stored) }
        val changedDuringWrite = object : DataStore<LocalState> {
            override val data: Flow<LocalState> = store.data
            override suspend fun updateData(transform: suspend (LocalState) -> LocalState): LocalState {
                store.updateData { it.copy(session = stored.copy(sealedToken = "new")) }
                return store.updateData(transform)
            }
        }

        assertFalse(ShareTargetColors(changedDuringWrite).set(session, "tablet", "blue"))
        assertTrue(store.data.first().shareTargetColors.isEmpty())
    }

    @Test
    fun rejectsDisabledAccountsAndOtherEnrollments() = runTest {
        val store = InMemoryStore()
        store.updateData { it.copy(session = stored, accountDisabled = true) }
        val colors = ShareTargetColors(store)
        assertFalse(colors.set(session, "tablet", "blue"))
        store.updateData { it.copy(session = stored.copy(deviceId = "other"), accountDisabled = false) }
        assertFalse(colors.set(session, "tablet", "blue"))
        assertTrue(colors.colors.first().isEmpty())
    }

    @Test
    fun theServersColorsWinOverOnesAlreadySent() = runTest {
        val store = InMemoryStore()
        store.updateData { it.copy(session = stored, shareTargetColors = mapOf("tablet" to "blue")) }
        val colors = ShareTargetColors(store)

        val toSend = colors.merge(session, listOf(AccountDevice("tablet", "Tablet", "red"), AccountDevice("laptop", "Laptop", "gold")))

        assertEquals(emptyMap<String, String>(), toSend)
        assertEquals(mapOf("tablet" to "red", "laptop" to "gold"), colors.colors.first())
    }

    @Test
    fun aColorChosenHereIsSentAndKeptUntilTheServerHasIt() = runTest {
        val store = InMemoryStore()
        store.updateData { it.copy(session = stored) }
        val colors = ShareTargetColors(store)
        assertTrue(colors.set(session, "tablet", "purple"))

        // The server still lists the old color: the choice made here stays and is sent.
        val tablet = AccountDevice("tablet", "Tablet", "red")
        assertEquals(mapOf("tablet" to "purple"), colors.merge(session, listOf(tablet)))
        assertEquals("purple", colors.colors.first()["tablet"])

        colors.sent(session, "tablet", "purple")
        assertEquals(emptyMap<String, String>(), colors.merge(session, listOf(tablet.copy(color = "purple"))))
        // From now on another device's choice wins.
        colors.merge(session, listOf(tablet.copy(color = "teal")))
        assertEquals("teal", colors.colors.first()["tablet"])
    }

    @Test
    fun aColorFromBeforeSharingIsSentWhenTheServerHasNone() = runTest {
        val store = InMemoryStore()
        store.updateData { it.copy(session = stored, shareTargetColors = mapOf("tablet" to "pink", "gone" to "red")) }
        val colors = ShareTargetColors(store)

        assertEquals(mapOf("tablet" to "pink"), colors.merge(session, listOf(AccountDevice("tablet", "Tablet"))))
    }

    @Test
    fun anOlderSendDoesNotClearANewerChoice() = runTest {
        val store = InMemoryStore()
        store.updateData { it.copy(session = stored) }
        val colors = ShareTargetColors(store)
        colors.set(session, "tablet", "blue")
        colors.set(session, "tablet", "gold")

        colors.sent(session, "tablet", "blue")

        assertEquals(mapOf("tablet" to "gold"), colors.merge(session, listOf(AccountDevice("tablet", "Tablet", "blue"))))
    }
}
