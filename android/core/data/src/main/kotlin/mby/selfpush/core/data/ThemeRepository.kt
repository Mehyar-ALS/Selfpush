package mby.selfpush.core.data

import androidx.datastore.core.DataStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable

/** The appearance chosen for this app. */
@Serializable
enum class ThemeMode { SYSTEM, LIGHT, DARK, BLACK }

/** Keeps the theme choice on this device across enrollments. */
@Singleton
class ThemeRepository @Inject internal constructor(private val store: DataStore<LocalState>) {
    val theme: Flow<ThemeMode> = store.data.map { it.theme }.distinctUntilChanged()

    suspend fun setTheme(mode: ThemeMode) {
        store.updateData { it.copy(theme = mode) }
    }
}
