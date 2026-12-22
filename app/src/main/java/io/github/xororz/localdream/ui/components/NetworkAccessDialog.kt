package io.github.xororz.localdream.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.xororz.localdream.R
import io.github.xororz.localdream.network.NetworkAccessController

@Composable
fun NetworkAccessDialog() {
    val pending by NetworkAccessController.shared.pendingRequest.collectAsState()
    val request = pending ?: return
    var duration by remember(request.origin) { mutableLongStateOf(15 * 60 * 1000L) }
    val options = listOf(
        15 * 60 * 1000L to R.string.network_access_15m,
        60 * 60 * 1000L to R.string.network_access_1h,
        24 * 60 * 60 * 1000L to R.string.network_access_24h,
        NetworkAccessController.FOREVER to R.string.network_access_forever,
    )

    AlertDialog(
        onDismissRequest = { NetworkAccessController.shared.deny(request.origin) },
        title = { Text(stringResource(R.string.network_access_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.network_access_message, request.origin),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = request.displayUrl,
                    modifier = Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.network_access_duration),
                    modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
                )
                options.forEach { (value, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = duration == value,
                                onClick = { duration = value },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = duration == value,
                            onClick = { duration = value },
                        )
                        Text(stringResource(label))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                NetworkAccessController.shared.allow(request.origin, duration)
            }) {
                Text(stringResource(R.string.network_access_allow))
            }
        },
        dismissButton = {
            TextButton(onClick = { NetworkAccessController.shared.deny(request.origin) }) {
                Text(stringResource(R.string.network_access_deny))
            }
        },
    )
}
