package mby.selfpush.push

import android.annotation.SuppressLint
import android.content.Intent
import android.provider.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import mby.selfpush.R

/**
 * The push section while Selfpush's own connection delivers: what it does,
 * a button to let it run while the phone is idle, and the way to a
 * UnifiedPush distributor ([choose] when one is installed, else [showDistributors]).
 */
@Composable
fun BuiltInConnectionContent(choose: (() -> Unit)? = null, showDistributors: (() -> Unit)? = null) {
    val context = LocalContext.current
    var unrestricted by remember { mutableStateOf(ConnectionService.unrestricted(context)) }
    LifecycleResumeEffect(Unit) {
        unrestricted = ConnectionService.unrestricted(context)
        onPauseOrDispose { }
    }
    Text(stringResource(R.string.home_push_builtin))
    if (unrestricted) {
        Text(
            stringResource(R.string.home_push_builtin_unrestricted),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        Text(stringResource(R.string.home_push_builtin_idle))
        Button(onClick = {
            // Distributed outside Google Play, so asking directly is allowed.
            @SuppressLint("BatteryLife")
            val ask = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())
            context.startActivity(ask)
        }) { Text(stringResource(R.string.home_push_builtin_idle_action)) }
    }
    if (choose != null) {
        Text(stringResource(R.string.home_push_choose))
        OutlinedButton(onClick = choose) { Text(stringResource(R.string.home_push_choose_action)) }
    } else if (showDistributors != null) {
        TextButton(onClick = showDistributors) { Text(stringResource(R.string.home_push_none_action)) }
    }
}
