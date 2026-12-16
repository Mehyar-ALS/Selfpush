package mby.selfpush.widget

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.action.Action
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.components.CircleIconButton
import androidx.glance.appwidget.components.Scaffold
import androidx.glance.appwidget.components.TitleBar
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.material3.ColorProviders
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.net.URI
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import mby.selfpush.BuildConfig
import mby.selfpush.MainActivity
import mby.selfpush.R
import mby.selfpush.core.data.InboxRepository
import mby.selfpush.core.data.SessionRepository
import mby.selfpush.core.model.InboxItem
import mby.selfpush.core.model.InboxPush
import mby.selfpush.core.model.PushType
import mby.selfpush.core.model.Sender
import mby.selfpush.core.model.SessionState
import mby.selfpush.inbox.SystemIncomingNotifier
import mby.selfpush.inbox.displayTitle
import mby.selfpush.inbox.originLabel
import mby.selfpush.inbox.preview
import mby.selfpush.inbox.relativeTime
import mby.selfpush.ui.theme.DarkColors
import mby.selfpush.ui.theme.LightColors

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WidgetEntryPoint {
    fun inbox(): InboxRepository

    fun sessions(): SessionRepository
}

/** What the widget shows: nothing while signed out, otherwise the newest pushes. */
private sealed interface WidgetState {
    data object SignedOut : WidgetState

    data class Pushes(val items: List<InboxItem>) : WidgetState
}

/** The home-screen widget: the newest pushes, each opening in the app, and a button to write one. */
class RecentPushesWidget : GlanceAppWidget() {
    // Exact, as the canonical list layout recommends: one layout for the size the user chose.
    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val state = states(context)
        val initial = state.first()
        provideContent {
            val current by state.collectAsState(initial)
            GlanceTheme(colors = ColorProviders(light = LightColors, dark = DarkColors)) {
                Content(current)
            }
        }
    }

    /** The widget picker's preview (Android 15 and newer): the widget with two sample pushes. */
    override suspend fun providePreview(context: Context, widgetCategory: Int) {
        provideContent {
            GlanceTheme(colors = ColorProviders(light = LightColors, dark = DarkColors)) {
                Content(WidgetState.Pushes(samples(context)))
            }
        }
    }

    companion object {
        /** The widget shows this many pushes at most; it is a glance, not the inbox. */
        const val LIMIT = 20

        private const val PREFS = "widget"
        private const val PREVIEW_VERSION = "preview_version"

        /**
         * Gives the widget picker the generated preview, once per app version:
         * Android limits how often an app may set it.
         */
        suspend fun publishPreview(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val version = BuildConfig.VERSION_CODE
            if (prefs.getInt(PREVIEW_VERSION, 0) == version) return
            val result = GlanceAppWidgetManager(context).setWidgetPreviews(RecentPushesWidgetReceiver::class)
            if (result == GlanceAppWidgetManager.SET_WIDGET_PREVIEWS_RESULT_SUCCESS) {
                prefs.edit().putInt(PREVIEW_VERSION, version).apply()
            }
        }

        private fun samples(context: Context): List<InboxItem> {
            val now = Instant.now()
            val web = Sender(Sender.Kind.WEB, deviceId = null, deviceName = null)
            fun item(id: String, type: PushType, title: Int, body: String, url: String?, minutes: Long) = InboxItem(
                InboxPush(id, type, context.getString(title), body, url, now.minusSeconds(minutes * 60), web, emptyList()),
                receivedByMe = true,
                sentByMe = false,
            )
            return listOf(
                item("sample-note", PushType.NOTE, R.string.widget_sample_note_title, context.getString(R.string.widget_sample_note_body), null, 2),
                item("sample-link", PushType.LINK, R.string.widget_sample_link_title, "", "https://developer.android.com/", 15),
            )
        }

        private fun states(context: Context): Flow<WidgetState> {
            val deps = EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java)
            return combine(deps.sessions().state, deps.inbox().items) { session, items ->
                if (session is SessionState.SignedIn) WidgetState.Pushes(items.take(LIMIT)) else WidgetState.SignedOut
            }.distinctUntilChanged()
        }

        /**
         * Redraws placed widgets whenever what they show changes, while the
         * app's process runs, starting with what changed while it did not run.
         */
        suspend fun follow(context: Context) {
            states(context).collect {
                if (GlanceAppWidgetManager(context).getGlanceIds(RecentPushesWidget::class.java).isNotEmpty()) {
                    RecentPushesWidget().updateAll(context)
                }
            }
        }
    }
}

class RecentPushesWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = RecentPushesWidget()
}

@Composable
private fun Content(state: WidgetState) {
    val context = LocalContext.current
    Scaffold(
        backgroundColor = GlanceTheme.colors.widgetBackground,
        modifier = GlanceModifier.padding(bottom = 12.dp),
        titleBar = {
            TitleBar(
                startIcon = ImageProvider(R.drawable.ic_notification),
                title = context.getString(R.string.app_name),
                iconColor = GlanceTheme.colors.primary,
                textColor = GlanceTheme.colors.onSurface,
                actions = {
                    if (state is WidgetState.Pushes) {
                        CircleIconButton(
                            imageProvider = ImageProvider(R.drawable.ic_edit),
                            contentDescription = context.getString(R.string.inbox_send),
                            contentColor = GlanceTheme.colors.primary,
                            backgroundColor = null,
                            onClick = actionStartActivity(newPushIntent(context)),
                        )
                    }
                },
            )
        },
    ) {
        when {
            state is WidgetState.SignedOut -> Message(context.getString(R.string.widget_signed_out), openApp(context))
            state is WidgetState.Pushes && state.items.isEmpty() -> Message(context.getString(R.string.widget_empty), openApp(context))
            state is WidgetState.Pushes -> PushList(state.items)
        }
    }
}

@Composable
private fun PushList(items: List<InboxItem>) {
    val context = LocalContext.current
    val now = Instant.now()
    // Rounded, so rows scroll under the widget's corners rather than across them.
    Box(GlanceModifier.fillMaxSize().cornerRadius(16.dp)) {
        LazyColumn {
            items(items, itemId = { it.push.id.hashCode().toLong() }) { item ->
                Column(GlanceModifier.fillMaxWidth()) {
                    PushRow(item, now, context)
                    Spacer(GlanceModifier.height(4.dp))
                }
            }
        }
    }
}

@Composable
private fun PushRow(item: InboxItem, now: Instant, context: Context) {
    val push = item.push
    val time = context.resources.relativeTime(push.createdAt, now)
    Column(
        GlanceModifier
            .fillMaxWidth()
            .cornerRadius(16.dp)
            .background(GlanceTheme.colors.secondaryContainer)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .clickable(actionStartActivity(openPushIntent(context, push.id))),
    ) {
        val title = push.displayTitle()
        Text(
            title,
            maxLines = 1,
            style = TextStyle(color = GlanceTheme.colors.onSecondaryContainer, fontWeight = FontWeight.Medium),
        )
        // A link shows its site, not the whole address.
        val preview = when {
            push.type == PushType.LINK && push.body.isBlank() -> push.url?.let { runCatching { URI(it).host }.getOrNull() }.orEmpty()
            else -> push.preview().replace(Regex("\\s*\\n\\s*"), " ").trim()
        }
        if (preview.isNotEmpty() && preview != title) {
            Text(preview, maxLines = 2, style = TextStyle(color = GlanceTheme.colors.onSecondaryContainer))
        }
        Text(
            context.getString(R.string.widget_meta, context.resources.originLabel(item), time),
            maxLines = 1,
            style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant),
        )
    }
}

@Composable
private fun Message(text: String, onClick: Action) {
    Box(GlanceModifier.fillMaxSize().clickable(onClick), contentAlignment = Alignment.Center) {
        Text(
            text,
            modifier = GlanceModifier.padding(16.dp),
            style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, textAlign = TextAlign.Center),
        )
    }
}

private fun openApp(context: Context): Action = actionStartActivity(Intent(context, MainActivity::class.java))

private fun openPushIntent(context: Context, id: String): Intent =
    Intent(context, MainActivity::class.java)
        .setAction(SystemIncomingNotifier.ACTION_OPEN_PUSH)
        .setIdentifier(id)
        .putExtra(SystemIncomingNotifier.EXTRA_PUSH_ID, id)

private fun newPushIntent(context: Context): Intent =
    Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_NEW_PUSH)
