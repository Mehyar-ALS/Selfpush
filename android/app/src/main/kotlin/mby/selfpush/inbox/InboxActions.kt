package mby.selfpush.inbox

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.drop
import mby.selfpush.R

/** The swipe labels, read once for the whole list rather than in every row. */
internal class SwipeLabels(val here: String, val everywhere: String, val removeHere: String, val deleteEverywhere: String)

@Composable
internal fun rememberSwipeLabels() = SwipeLabels(
    here = stringResource(R.string.inbox_swipe_here),
    everywhere = stringResource(R.string.inbox_swipe_everywhere),
    removeHere = stringResource(R.string.inbox_action_remove_here),
    deleteEverywhere = stringResource(R.string.inbox_action_delete_everywhere),
)

/**
 * A push that can be swiped away: right removes it from this phone, left
 * deletes it from every device. Screen readers get both as actions, since a
 * swipe is not something they can do.
 */
@Composable
internal fun SwipeablePush(
    labels: SwipeLabels,
    onRemoveHere: () -> Unit,
    onDeleteEverywhere: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val state = rememberSwipeToDismissBoxState()
    // A tick as the swipe passes the point where letting go removes the push.
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(state) {
        snapshotFlow { state.targetValue }
            .drop(1)
            .collect { if (it != SwipeToDismissBoxValue.Settled) haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) }
    }
    SwipeToDismissBox(
        state = state,
        backgroundContent = { SwipeBackground(state.dismissDirection, labels) },
        modifier = modifier
            .clip(MaterialTheme.shapes.large)
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction(labels.removeHere) { onRemoveHere(); true },
                    CustomAccessibilityAction(labels.deleteEverywhere) { onDeleteEverywhere(); true },
                )
            },
        onDismiss = { value ->
            when (value) {
                SwipeToDismissBoxValue.StartToEnd -> onRemoveHere()
                SwipeToDismissBoxValue.EndToStart -> onDeleteEverywhere()
                SwipeToDismissBoxValue.Settled -> Unit
            }
        },
    ) { content() }
}

/** What the swipe uncovers: where the push is going, in a calm color for this phone and the error color for everywhere. */
@Composable
private fun SwipeBackground(direction: SwipeToDismissBoxValue, labels: SwipeLabels) {
    val colors = MaterialTheme.colorScheme
    val (background, content) = when (direction) {
        SwipeToDismissBoxValue.StartToEnd -> colors.secondaryContainer to colors.onSecondaryContainer
        SwipeToDismissBoxValue.EndToStart -> colors.errorContainer to colors.onErrorContainer
        SwipeToDismissBoxValue.Settled -> Color.Transparent to Color.Transparent
    }
    val toEnd = direction == SwipeToDismissBoxValue.StartToEnd
    Row(
        Modifier
            .fillMaxSize()
            .background(background)
            .padding(horizontal = 24.dp),
        horizontalArrangement = if (toEnd) Arrangement.Start else Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (direction == SwipeToDismissBoxValue.Settled) return@Row
        val icon = if (toEnd) R.drawable.ic_smartphone else R.drawable.ic_delete
        val label = if (toEnd) labels.here else labels.everywhere
        if (toEnd) {
            Icon(painterResource(icon), contentDescription = null, tint = content, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(12.dp))
            Text(label, color = content, style = MaterialTheme.typography.labelLarge)
        } else {
            Text(label, color = content, style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(12.dp))
            Icon(painterResource(icon), contentDescription = null, tint = content, modifier = Modifier.size(24.dp))
        }
    }
}

private enum class ClearChoice { HERE, EVERYWHERE }

/** The inbox's overflow menu: clear the whole inbox from this phone, or from every device. */
@Composable
internal fun InboxMenu(onClearHere: () -> Unit, onClearEverywhere: () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf<ClearChoice?>(null) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(painterResource(R.drawable.ic_more_vert), contentDescription = stringResource(R.string.inbox_more))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.inbox_clear_here)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_smartphone), contentDescription = null) },
                onClick = { open = false; confirm = ClearChoice.HERE },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.inbox_clear_everywhere), color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                onClick = { open = false; confirm = ClearChoice.EVERYWHERE },
            )
        }
    }
    val choice = confirm ?: return
    val everywhere = choice == ClearChoice.EVERYWHERE
    AlertDialog(
        onDismissRequest = { confirm = null },
        icon = { Icon(painterResource(if (everywhere) R.drawable.ic_delete else R.drawable.ic_smartphone), contentDescription = null) },
        title = { Text(stringResource(if (everywhere) R.string.inbox_clear_everywhere_title else R.string.inbox_clear_here_title)) },
        text = { Text(stringResource(if (everywhere) R.string.inbox_clear_everywhere_text else R.string.inbox_clear_here_text)) },
        confirmButton = {
            TextButton(onClick = {
                confirm = null
                if (everywhere) onClearEverywhere() else onClearHere()
            }) {
                Text(
                    stringResource(if (everywhere) R.string.inbox_clear_everywhere_confirm else R.string.inbox_clear_here_confirm),
                    color = if (everywhere) MaterialTheme.colorScheme.error else Color.Unspecified,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.inbox_clear_cancel)) }
        },
    )
}
