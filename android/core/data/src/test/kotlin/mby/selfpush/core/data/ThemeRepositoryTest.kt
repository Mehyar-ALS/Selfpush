package mby.selfpush.core.data

import java.io.ByteArrayInputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeRepositoryTest {
    @Test
    fun defaultsToSystemForExistingState() = runTest {
        val oldState = LocalStateSerializer.readFrom(ByteArrayInputStream("{}".encodeToByteArray()))

        assertEquals(ThemeMode.SYSTEM, oldState.theme)
        assertEquals(ThemeMode.SYSTEM, ThemeRepository(InMemoryStore()).theme.first())
    }

    @Test
    fun storesEachThemeChoice() = runTest {
        val store = InMemoryStore()
        val themes = ThemeRepository(store)

        for (mode in listOf(ThemeMode.LIGHT, ThemeMode.DARK, ThemeMode.BLACK, ThemeMode.SYSTEM)) {
            themes.setTheme(mode)

            val restored = LocalStateSerializer.readFrom(ByteArrayInputStream(store.raw().encodeToByteArray()))
            assertEquals(mode, restored.theme)
            assertEquals(mode, ThemeRepository(store).theme.first())
        }
    }
}
