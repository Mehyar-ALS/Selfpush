package mby.selfpush.mirroring

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.text.Collator
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mby.selfpush.core.data.MirrorRepository

@Immutable
class InstalledApp(val packageName: String, val label: String, val icon: ImageBitmap)

@Immutable
data class AppRow(val app: InstalledApp, val chosen: Boolean)

data class MirroringAppsUiState(
    val loaded: Boolean = false,
    val recent: List<AppRow> = emptyList(),
    val others: List<AppRow> = emptyList(),
)

@HiltViewModel
class MirroringAppsViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val mirror: MirrorRepository,
) : ViewModel() {
    private val apps = MutableStateFlow<List<InstalledApp>?>(null)
    val query = MutableStateFlow("")

    init {
        viewModelScope.launch { apps.value = withContext(Dispatchers.IO) { loadApps() } }
    }

    val ui: StateFlow<MirroringAppsUiState> = combine(apps, mirror.settings, query) { installed, settings, q ->
        if (installed == null) return@combine MirroringAppsUiState()
        val weekAgo = System.currentTimeMillis() - RECENT_MILLIS
        val matching = installed.filter { q.isBlank() || it.label.contains(q.trim(), ignoreCase = true) }
        val rows = matching.map { AppRow(it, it.packageName in settings.allowedPackages) }
        val recent = rows
            .filter { (settings.recentPackages[it.app.packageName] ?: 0) >= weekAgo }
            .sortedByDescending { settings.recentPackages[it.app.packageName] }
        MirroringAppsUiState(true, recent, rows - recent.toSet())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MirroringAppsUiState())

    fun setChosen(packageName: String, chosen: Boolean) = viewModelScope.launch { mirror.setAllowed(packageName, chosen) }

    /** Apps with a launcher entry; the manifest's <queries> makes them visible. */
    private fun loadApps(): List<InstalledApp> {
        val pm = context.packageManager
        val size = (40 * context.resources.displayMetrics.density).toInt()
        val collator = Collator.getInstance()
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != context.packageName }
            .map { info ->
                InstalledApp(info.packageName, pm.getApplicationLabel(info).toString(), pm.getApplicationIcon(info).toBitmap(size, size).asImageBitmap())
            }
            .sortedWith(compareBy(collator) { it.label })
    }

    private companion object {
        const val RECENT_MILLIS = 7L * 24 * 60 * 60 * 1000
    }
}
