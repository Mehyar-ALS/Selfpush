package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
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
}
