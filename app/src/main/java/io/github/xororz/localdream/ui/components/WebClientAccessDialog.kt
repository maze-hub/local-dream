package io.github.xororz.localdream.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import io.github.xororz.localdream.R
import io.github.xororz.localdream.service.WebAccessService

@Composable
fun WebClientAccessDialog() {
    val pending by WebAccessService.pendingClient.collectAsState()
    val client = pending ?: return
    AlertDialog(
        onDismissRequest = { WebAccessService.resolveClient(client.ip, allow = false) },
        title = { Text(stringResource(R.string.web_client_request_title)) },
        text = {
            Text(
                text = stringResource(
                    R.string.web_client_request_message,
                    client.ip,
                    client.userAgent.ifBlank { "Unknown device" },
                ),
                style = MaterialTheme.typography.bodyLarge,
            )
        },
        confirmButton = {
            TextButton(onClick = { WebAccessService.resolveClient(client.ip, allow = true) }) {
                Text(stringResource(R.string.network_access_allow))
            }
        },
        dismissButton = {
            TextButton(onClick = { WebAccessService.resolveClient(client.ip, allow = false) }) {
                Text(stringResource(R.string.network_access_deny))
            }
        },
    )
}
