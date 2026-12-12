package mby.selfpush.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Keep reading and form columns centered in wide windows and split panes. */
internal fun Modifier.readableWidth(): Modifier =
    fillMaxWidth().wrapContentWidth().widthIn(max = 640.dp).fillMaxWidth()
